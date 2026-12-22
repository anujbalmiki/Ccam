package dev.ccam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;

/**
 * Stock-style zoom dial: a half disc at the bottom of the preview with log-scaled ticks (DEG_PER_DOUBLING
 * per doubling) and the zoom under a pointer at the top. MainActivity turns it while a pill is dragged
 * sideways or the preview is pinched; it fades out a moment after release.
 */
public final class ZoomDial extends View {
    static final float DEG_PER_DOUBLING = 25f;
    private static final float RADIUS = 0.56f; // of the width: the disc's chord at the bottom edge spans the whole width
    private static final float[] MAJOR = {0.5f, 1, 2, 3, 5, 10, 20, 30, 40, 50};
    private static final int ACCENT = 0xFFA8C7FA;
    private static final float[] TICKS; // even steps per range, built in hundredths so no step drifts off a major value

    static {
        java.util.ArrayList<Float> t = new java.util.ArrayList<>();
        for (int v = 50; v <= 5000; v += v < 100 ? 5 : v < 200 ? 10 : v < 500 ? 20 : v < 1000 ? 50 : v < 2000 ? 100 : 200) t.add(v / 100f);
        TICKS = new float[t.size()];
        for (int i = 0; i < TICKS.length; i++) TICKS[i] = t.get(i);
    }

    private float zoom = 1f, min = 0.5f, max = 10f;
    private final float dp = getResources().getDisplayMetrics().density;
    private final Paint disc = paint(0xD92A2A2D), band = paint(0x22FFFFFF), tick = paint(0xFFFFFFFF),
            minor = paint(0x99FFFFFF), text = paint(0xFFFFFFFF), value = paint(ACCENT), pointer = paint(ACCENT);
    private final Path tri = new Path();
    private View anchor; // the pill bar: the dial's flat edge sits just above it (in Video the preview runs behind the controls)
    private final int[] at = new int[2], anchorAt = new int[2];
    private boolean shown; // fading in or up: show() must not restart the fade on every touch move, or it never gets past 0
    private final Runnable hide = () -> {
        shown = false;
        animate().alpha(0f).setDuration(250).withEndAction(() -> setVisibility(INVISIBLE)).start();
    };

    public ZoomDial(Context c, AttributeSet a) {
        super(c, a);
        tick.setStrokeWidth(1.6f * dp);
        minor.setStrokeWidth(1f * dp);
        pointer.setStrokeWidth(2.4f * dp);
        text.setTextSize(15 * dp);
        text.setTextAlign(Paint.Align.CENTER);
        value.setTextSize(22 * dp);
        value.setTextAlign(Paint.Align.CENTER);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        setVisibility(INVISIBLE); // laid out from the start, so radius() is known at the first drag
    }

    private static Paint paint(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        return p;
    }

    void setAnchor(View v) {
        anchor = v;
    }

    /** Disc radius in pixels: a drag of R pixels along the rim turns the dial one radian. */
    float radius() {
        return RADIUS * (getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels);
    }

    /** Shows (or keeps showing) the dial at z, ticks limited to the camera's range. */
    void show(float z, float[] range) {
        zoom = z;
        min = range[0];
        max = range[1];
        removeCallbacks(hide);
        if (!shown) { // appearing, or caught mid fade-out: back up from where it is
            shown = true;
            animate().cancel();
            if (getVisibility() != VISIBLE) {
                setAlpha(0f);
                setVisibility(VISIBLE);
            }
            animate().alpha(1f).setDuration(150).withEndAction(null).start();
        }
        invalidate();
    }

    void release() {
        removeCallbacks(hide);
        postDelayed(hide, 1200);
    }

    /** Angle in degrees from the pointer (top) to value v; positive to the right. */
    private float angle(float v) {
        return (float) (Math.log(v / zoom) / Math.log(2)) * DEG_PER_DOUBLING;
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (anchor != null && anchor.isShown()) { // the chord at the pill bar's top, when that is above the preview's bottom
            getLocationOnScreen(at);
            anchor.getLocationOnScreen(anchorAt);
            h = Math.min(h, anchorAt[1] - at[1] - Math.round(6 * dp));
        }
        c.save();
        c.clipRect(0, 0, w, h);
        float r = radius(), cx = w / 2f, cy = h + (float) Math.sqrt(r * r - cx * cx); // chord at the bottom spans the width
        float ring = 0.075f * w;
        c.drawCircle(cx, cy, r, disc);
        band.setStyle(Paint.Style.STROKE);
        band.setStrokeWidth(ring);
        c.drawCircle(cx, cy, r - ring / 2, band);
        // Minor ticks at even steps for each range, majors (labelled) at round values.
        for (float v : TICKS) {
            if (v < min - 1e-3f || v > max + 1e-3f) continue;
            float a = angle(v);
            if (Math.abs(a) > 80) continue;
            boolean major = false;
            for (float m : MAJOR) major |= Math.abs(m - v) < 1e-3f;
            float len = (major ? 0.045f : 0.025f) * w;
            line(c, cx, cy, a, r - 0.012f * w, r - 0.012f * w - len, major ? tick : minor);
            if (major && Math.abs(a) > 9) { // the value text sits at the top
                c.save();
                c.rotate(a, cx, cy);
                c.drawText(fmt(v), cx, cy - r + 0.16f * w, text);
                c.restore();
            }
        }
        line(c, cx, cy, 0, r - 0.008f * w, r - 0.07f * w, pointer); // the reading line
        float top = cy - r, s = 5 * dp; // a small triangle on the rim, pointing in
        tri.reset();
        tri.moveTo(cx - s, top - s * 0.6f);
        tri.lineTo(cx + s, top - s * 0.6f);
        tri.lineTo(cx, top + s);
        tri.close();
        c.drawPath(tri, pointer);
        c.drawText(fmt(zoom) + "x", cx, top + 0.17f * w, value);
        c.restore();
    }

    private static void line(Canvas c, float cx, float cy, float deg, float r1, float r2, Paint p) {
        double t = Math.toRadians(deg);
        float sx = (float) Math.sin(t), sy = (float) -Math.cos(t);
        c.drawLine(cx + sx * r1, cy + sy * r1, cx + sx * r2, cy + sy * r2, p);
    }

    static String fmt(float v) {
        float r = Math.round(v * 10) / 10f;
        return r == (int) r ? String.valueOf((int) r) : String.valueOf(r);
    }
}
