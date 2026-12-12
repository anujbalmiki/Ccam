package dev.ccam;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Long exposure from a few seconds of YUV frames: AVERAGE gives silky water, LIGHTEN (per-pixel
 * brightest, with that frame's colour) gives light trails. Frames are merged on this class's own
 * thread as they arrive, in YUV, and turned into a JPEG at the end.
 */
// shortcut: AE and AWB keep running during the exposure; lock them for the capture if brightness pumps show up.
final class LongExposure {
    static final int AVERAGE = 1, LIGHTEN = 2;
    static final long MILLIS = 3000;

    private final HandlerThread thread = new HandlerThread("longexp");
    private final Handler handler;
    private final ImageReader reader;
    private final int w, h;
    private final int[] y, u, v; // running sum (AVERAGE) or brightest so far (LIGHTEN)
    private byte[] by, bu, bv; // plane copies, reused across frames
    private boolean active, lighten;
    private int frames;

    LongExposure(Size s) {
        if (BuildConfig.DEBUG) selfCheck();
        w = s.getWidth();
        h = s.getHeight();
        y = new int[w * h];
        u = new int[(w / 2) * (h / 2)];
        v = new int[u.length];
        thread.start();
        handler = new Handler(thread.getLooper());
        reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(this::onFrame, handler);
    }

    /** Largest 4:3 YUV size at most 2048 wide: enough detail, and merging keeps up with the frame rate. */
    static Size pickSize(int[] s) {
        Size best = null;
        for (int k = 0; k + 1 < s.length; k += 2) {
            int w = s[k], h = s[k + 1];
            if (w > 2048 || Math.abs((double) w / h - 4 / 3.0) > 0.01) continue;
            if (best == null || w * h > best.getWidth() * best.getHeight()) best = new Size(w, h);
        }
        return best != null ? best : new Size(s[0], s[1]);
    }

    Surface surface() {
        return reader.getSurface();
    }

    synchronized void start(boolean lighten) {
        this.lighten = lighten;
        frames = 0;
        Arrays.fill(y, 0);
        Arrays.fill(u, 0);
        Arrays.fill(v, 0);
        active = true;
    }

    /** Stops merging and returns the result as an upright JPEG, or null if no frame arrived. */
    synchronized byte[] finish(int rotation) {
        active = false;
        if (frames == 0) return null;
        int n = lighten ? 1 : frames, cw = w / 2;
        int[] px = new int[w * h];
        for (int row = 0; row < h; row++) {
            for (int x = 0; x < w; x++) {
                int i = row * w + x, c = (row / 2) * cw + x / 2;
                px[i] = rgb((y[i] + n / 2) / n, (u[c] + n / 2) / n, (v[c] + n / 2) / n);
            }
        }
        Bitmap b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        if (rotation != 0) {
            Matrix m = new Matrix();
            m.setRotate(rotation);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, w, h, m, true);
            b.recycle();
            b = r;
        }
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 95, os);
        b.recycle();
        return os.toByteArray();
    }

    /** Closes on the reader's own thread so a frame being merged never sees a closed reader. */
    void close() {
        handler.post(reader::close);
        thread.quitSafely();
    }

    private void onFrame(ImageReader r) {
        try (Image img = r.acquireLatestImage()) {
            if (img == null) return;
            synchronized (this) {
                if (!active) return;
                Image.Plane[] p = img.getPlanes();
                by = copy(p[0], by);
                bu = copy(p[1], bu);
                bv = copy(p[2], bv);
                merge(y, u, v, w, h, lighten, by, p[0].getRowStride(), bu, bv, p[1].getRowStride(), p[1].getPixelStride());
                frames++;
            }
        }
    }

    private static byte[] copy(Image.Plane p, byte[] into) {
        ByteBuffer b = p.getBuffer();
        int n = b.remaining();
        if (into == null || into.length < n) into = new byte[n];
        b.get(into, 0, n);
        return into;
    }

    /**
     * Merges one frame into the running planes. AVERAGE adds; LIGHTEN keeps the brightest Y per
     * pixel, and each chroma sample follows the frame that won its top-left pixel, so light keeps
     * its own colour. U and V share strides (YUV_420_888 guarantees it).
     */
    static void merge(int[] y, int[] u, int[] v, int w, int h, boolean lighten,
                      byte[] fy, int yRow, byte[] fu, byte[] fv, int cRow, int cPix) {
        int cw = w / 2;
        for (int cy = 0; cy < h / 2; cy++) {
            for (int cx = 0; cx < cw; cx++) {
                int c = cy * cw + cx, s = cy * cRow + cx * cPix;
                if (!lighten) {
                    u[c] += fu[s] & 0xFF;
                    v[c] += fv[s] & 0xFF;
                } else if ((fy[2 * cy * yRow + 2 * cx] & 0xFF) >= y[2 * cy * w + 2 * cx]) { // before Y is updated below
                    u[c] = fu[s] & 0xFF;
                    v[c] = fv[s] & 0xFF;
                }
            }
        }
        for (int row = 0; row < h; row++) {
            for (int x = 0, i = row * w, s = row * yRow; x < w; x++, i++, s++) {
                int val = fy[s] & 0xFF;
                y[i] = lighten ? Math.max(y[i], val) : y[i] + val;
            }
        }
    }

    /** Full-range BT.601 YUV (what camera YUV_420_888 uses) to opaque ARGB. */
    static int rgb(int y, int u, int v) {
        u -= 128;
        v -= 128;
        int r = y + ((91881 * v) >> 16);
        int g = y - ((22554 * u + 46802 * v) >> 16);
        int b = y + ((116130 * u) >> 16);
        return 0xFF000000 | clamp(r) << 16 | clamp(g) << 8 | clamp(b);
    }

    private static int clamp(int x) {
        return x < 0 ? 0 : Math.min(x, 255);
    }

    /** Two 2x2 frames merged both ways, plus a grey pixel through rgb(); throws if the math is off. */
    static void selfCheck() {
        byte[] a = {10, 10, 10, 10}, b = {(byte) 200, 0, 0, 0};
        for (boolean lighten : new boolean[]{false, true}) {
            int[] y = new int[4], u = new int[1], v = new int[1];
            merge(y, u, v, 2, 2, lighten, a, 2, new byte[]{100}, new byte[]{50}, 1, 1);
            merge(y, u, v, 2, 2, lighten, b, 2, new byte[]{(byte) 200}, new byte[]{20}, 1, 1);
            int[] got = {y[0], y[1], y[2], y[3], u[0], v[0]};
            int[] want = lighten ? new int[]{200, 10, 10, 10, 200, 20} : new int[]{210, 10, 10, 10, 300, 70};
            if (!Arrays.equals(got, want)) throw new IllegalStateException("LongExposure merge: " + Arrays.toString(got));
        }
        if (rgb(128, 128, 128) != 0xFF808080) throw new IllegalStateException("LongExposure rgb");
    }
}
