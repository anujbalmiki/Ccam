package dev.ccam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/** Tilt-shift band over the preview: sharp between the lines, shaded where the photo blurs. Drag to move. */
public class TiltBand extends View {
    Cam cam;
    private float pos = 0.5f;
    private boolean dragging;
    private final float dp;
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shade = new Paint();

    public TiltBand(Context c, AttributeSet a) {
        super(c, a);
        dp = getResources().getDisplayMetrics().density;
        line.setColor(0xCCFFFFFF);
        line.setStrokeWidth(1.5f * dp);
        shade.setColor(0x40000000);
        setContentDescription("Tilt-shift band, drag to move");
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        float top = (pos - TiltShift.BAND) * h, bottom = (pos + TiltShift.BAND) * h;
        c.drawRect(0, 0, w, top, shade);
        c.drawRect(0, bottom, w, h, shade);
        c.drawLine(0, top, w, top, line);
        c.drawLine(0, bottom, w, bottom, line);
    }

    /** Takes only touches near the band; taps and pinches elsewhere reach the preview's gestures. */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int h = getHeight();
        if (h == 0) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            dragging = Math.abs(e.getY() - pos * h) < TiltShift.BAND * h + 24 * dp;
        }
        if (!dragging) return false;
        pos = Math.max(0.15f, Math.min(0.85f, e.getY() / h));
        if (cam != null) cam.tiltPos = pos;
        invalidate();
        return true;
    }
}
