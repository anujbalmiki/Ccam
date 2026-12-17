package dev.ccam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Focus peaking, zebras and a luma histogram over the preview. A small copy of the preview window
 * (PixelCopy, as for the MORE blur) is analysed on a worker a few times a second, so it works the same
 * whether the camera or Gl draws the preview, adds no camera stream (the HAL is picky about sessions)
 * and never touches the encoder: the clip and its frame rate are unaffected.
 * shortcut: about 10 updates a second at half the screen's resolution; a GL shader pass would be live
 * and sharper, but only when Gl draws the preview.
 */
public class Scopes extends View {
    static final String[] NAMES = {"PEAKING", "ZEBRAS", "HISTOGRAM"};
    static final String[] KEYS = {"peaking", "zebras", "histogram"}; // preference keys
    static final int[] ICONS = {R.drawable.ic_peaking, R.drawable.ic_zebra, R.drawable.ic_histogram};
    static final int PEAK = 0, ZEBRA = 1, HIST = 2;
    private static final long PERIOD_MS = 100;
    private static final int LONG = 960; // the copy's long side
    private static final int ZEBRA_LUMA = 242; // about 95%
    private static final int PEAK_MIN = 40, PEAK_TOP_PERMILLE = 50; // edge strength floor; else the strongest 5%
    private static final int BINS = 64;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    final boolean[] on = new boolean[3];
    private boolean active, pending;
    private SurfaceView src;
    private Bitmap copy, front, back;
    private int[] px, lum, grad, mask;
    private final int[] hist = new int[BINS], shown = new int[BINS];
    private final float dp;
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint box = new Paint(), bars = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Runnable tick = this::tick;

    public Scopes(Context c, AttributeSet a) {
        super(c, a);
        dp = getResources().getDisplayMetrics().density;
        box.setColor(0x80000000);
        bars.setColor(0xE6FFFFFF);
    }

    /** The preview to analyse. */
    void watch(SurfaceView v) {
        src = v;
        restart();
    }

    /** Whether the current mode shows scopes (video and Pro); call after changing `on` too. */
    void setActive(boolean a) {
        active = a;
        restart();
    }

    private boolean running() {
        return active && src != null && (on[PEAK] || on[ZEBRA] || on[HIST]) && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE;
    }

    private void restart() {
        removeCallbacks(tick);
        if (running() && !pending) post(tick);
        invalidate();
    }

    @Override
    protected void onWindowVisibilityChanged(int v) {
        super.onWindowVisibilityChanged(v);
        restart();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        restart();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    private void tick() {
        if (!running() || pending) return;
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0 || !src.getHolder().getSurface().isValid()) {
            postDelayed(tick, PERIOD_MS);
            return;
        }
        float s = Math.min(1f, LONG / (float) Math.max(w, h));
        int cw = Math.max(3, Math.round(w * s)), ch = Math.max(3, Math.round(h * s));
        if (copy == null || copy.getWidth() != cw || copy.getHeight() != ch) {
            copy = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
            front = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
            back = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
            px = new int[cw * ch];
            lum = new int[cw * ch];
            grad = new int[cw * ch];
            mask = new int[cw * ch];
        }
        long t0 = SystemClock.uptimeMillis();
        boolean peak = on[PEAK], zebra = on[ZEBRA];
        pending = true;
        try {
            PixelCopy.request(src, copy, r -> {
                if (r != PixelCopy.SUCCESS) {
                    next(t0);
                    return;
                }
                Bitmap out = back;
                WORKER.execute(() -> {
                    analyse(cw, ch, out, peak, zebra);
                    post(() -> {
                        if (out == back) { // not reallocated meanwhile
                            back = front;
                            front = out;
                            System.arraycopy(hist, 0, shown, 0, BINS);
                        }
                        invalidate();
                        next(t0);
                    });
                });
            }, getHandler());
        } catch (IllegalArgumentException e) { // no buffer yet
            next(t0);
        }
    }

    private void next(long t0) {
        pending = false;
        if (running()) postDelayed(tick, Math.max(0, PERIOD_MS - (SystemClock.uptimeMillis() - t0)));
    }

    /** Worker: luma histogram of the copy, and the peaking / zebra overlay into out. */
    private void analyse(int w, int h, Bitmap out, boolean peak, boolean zebra) {
        int n = w * h;
        copy.getPixels(px, 0, w, 0, 0, w, h);
        java.util.Arrays.fill(hist, 0);
        for (int i = 0; i < n; i++) {
            int c = px[i];
            int y = (77 * (c >> 16 & 255) + 150 * (c >> 8 & 255) + 29 * (c & 255)) >> 8;
            lum[i] = y;
            hist[y * BINS >> 8]++;
        }
        java.util.Arrays.fill(mask, 0);
        if (zebra) { // dark diagonal stripes over clipped highlights
            for (int y = 0; y < h; y++) {
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    if (lum[i] >= ZEBRA_LUMA && (x + y & 7) < 3) mask[i] = 0xC0000000;
                }
            }
        }
        if (peak) {
            // Central-difference edge strength; marks edges above the floor and among the frame's strongest,
            // so a soft frame shows little and a sharp one shows its in-focus edges.
            int[] gh = new int[511];
            for (int y = 1; y < h - 1; y++) {
                for (int x = 1, i = y * w + 1; x < w - 1; x++, i++) {
                    int g = Math.abs(lum[i + 1] - lum[i - 1]) + Math.abs(lum[i + w] - lum[i - w]);
                    grad[i] = g;
                    gh[g]++;
                }
            }
            int top = (w - 2) * (h - 2) * PEAK_TOP_PERMILLE / 1000, t = 510;
            for (int sum = 0; t > PEAK_MIN && sum + gh[t] < top; t--) sum += gh[t];
            for (int y = 1; y < h - 1; y++) {
                for (int x = 1, i = y * w + 1; x < w - 1; x++, i++) {
                    if (grad[i] > t) mask[i] = 0xFFFF2A2A;
                }
            }
        }
        out.setPixels(mask, 0, w, 0, 0, w, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (!running() || front == null) return;
        if (on[PEAK] || on[ZEBRA]) c.drawBitmap(front, null, new RectF(0, 0, getWidth(), getHeight()), bmpPaint);
        if (on[HIST]) {
            float m = 12 * dp, bw = 112 * dp, bh = 56 * dp;
            c.drawRect(m, m, m + bw, m + bh, box);
            int max = 1;
            for (int i = 1; i < BINS - 1; i++) max = Math.max(max, shown[i]); // the clipped end bins would flatten the rest
            path.rewind();
            path.moveTo(m, m + bh);
            for (int i = 0; i < BINS; i++) {
                float x = m + bw * i / BINS, y = m + bh - bh * Math.min(1f, shown[i] / (float) max);
                path.lineTo(x, y);
                path.lineTo(x + bw / BINS, y);
            }
            path.lineTo(m + bw, m + bh);
            path.close();
            c.drawPath(path, bars);
        }
    }
}
