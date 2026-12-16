package dev.ccam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/** Grid lines, tap-to-focus ring and exposure value over the preview. */
public class Overlay extends View {
    private static final long FOCUS_SHOW_MS = 2500;

    boolean grid = true;
    private float fx, fy;
    private long focusTime = -FOCUS_SHOW_MS;
    private String evText;
    private boolean locked;
    private final float dp;
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    public Overlay(Context c, AttributeSet a) {
        super(c, a);
        dp = getResources().getDisplayMetrics().density;
        line.setColor(0x66FFFFFF);
        line.setStrokeWidth(dp);
        ring.setColor(0xFFFFFFFF);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(1.5f * dp);
        text.setColor(0xFFFFFFFF);
        text.setTextSize(14 * dp);
        text.setShadowLayer(2 * dp, 0, 0, 0xAA000000);
    }

    void showFocus(float x, float y) {
        fx = x;
        fy = y;
        evText = null;
        touch();
    }

    void showEv(String ev) {
        evText = ev;
        touch();
    }

    void setLocked(boolean on) {
        locked = on;
        invalidate();
    }

    /** True while the focus ring is on screen, so vertical drags adjust exposure. */
    boolean focusVisible() {
        return SystemClock.uptimeMillis() - focusTime < FOCUS_SHOW_MS;
    }

    private void touch() {
        focusTime = SystemClock.uptimeMillis();
        invalidate();
        postInvalidateDelayed(FOCUS_SHOW_MS + 50);
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (grid) {
            for (int i = 1; i < 3; i++) {
                c.drawLine(w * i / 3f, 0, w * i / 3f, h, line);
                c.drawLine(0, h * i / 3f, w, h * i / 3f, line);
            }
        }
        if (locked) { // stays up until the next tap
            String t = "AE/AF LOCK";
            c.drawText(t, (w - text.measureText(t)) / 2, 28 * dp, text);
        }
        if (focusVisible()) {
            c.drawCircle(fx, fy, 36 * dp, ring);
            if (evText != null) c.drawText(evText, fx + 46 * dp, fy + 5 * dp, text);
        }
    }
}
