package dev.ccam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.View;

/** Grid lines, level guide, tap-to-focus ring and exposure value over the preview. */
public class Overlay extends View implements SensorEventListener {
    private static final long FOCUS_SHOW_MS = 2500;
    private static final int ACCENT = 0xFFA8C7FA; // MainActivity's accent

    boolean grid = true;
    boolean level; // horizon line from gravity; the UI stays portrait, so the line follows any hold
    private final float[] g = new float[3]; // low-passed gravity, device axes (x right, y up, z out of the screen)
    private boolean sensing, isLevel;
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

    /** Gravity listener on while the camera is up and the level shown; off in pause and idle to save power. */
    void sense(boolean on) {
        on &= level;
        if (on == sensing) return;
        SensorManager sm = getContext().getSystemService(SensorManager.class);
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (s == null) s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (s == null) return;
        sensing = on;
        if (on) {
            g[0] = g[1] = g[2] = 0;
            sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI);
        } else sm.unregisterListener(this);
        invalidate();
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        boolean first = g[0] == 0 && g[1] == 0 && g[2] == 0;
        for (int i = 0; i < 3; i++) g[i] = first ? e.values[i] : g[i] + 0.15f * (e.values[i] - g[i]); // steadies hand shake
        float[] t = tilt();
        boolean now = t[1] < (isLevel ? 1.5f : 1f); // a little hysteresis so the tick doesn't chatter at the edge
        if (now && !isLevel) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        isLevel = now;
        invalidate();
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {
    }

    /** {roll in degrees as drawn on screen, error from level in degrees, 1 when flat (pointing down or up)}. */
    private float[] tilt() {
        double side = Math.hypot(g[0], g[1]);
        if (Math.toDegrees(Math.atan2(side, Math.abs(g[2]))) < 25) { // flat: roll is noise, show how far from flat instead
            return new float[]{0, (float) Math.toDegrees(Math.atan2(side, Math.abs(g[2]))), 1};
        }
        float roll = (float) Math.toDegrees(Math.atan2(g[0], g[1]));
        return new float[]{roll, Math.abs(roll - Math.round(roll / 90) * 90), 0};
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
        if (sensing && (g[0] != 0 || g[1] != 0 || g[2] != 0)) drawLevel(c, w / 2f, h / 2f);
        if (locked) { // stays up until the next tap
            String t = "AE/AF LOCK";
            c.drawText(t, (w - text.measureText(t)) / 2, 28 * dp, text);
        }
        if (focusVisible()) {
            c.drawCircle(fx, fy, 36 * dp, ring);
            if (evText != null) c.drawText(evText, fx + 46 * dp, fy + 5 * dp, text);
        }
    }

    private void drawLevel(Canvas c, float cx, float cy) {
        float[] t = tilt();
        line.setColor(isLevel ? ACCENT : 0xCCFFFFFF);
        line.setStrokeWidth(2 * dp);
        if (t[2] == 1) { // top-down: a bubble that centres in the ring when the phone is flat
            float k = 6 * dp; // px per m/s^2: about 60 dp at 6 degrees
            line.setStyle(Paint.Style.STROKE);
            c.drawCircle(cx, cy, 14 * dp, line);
            line.setStyle(Paint.Style.FILL);
            float bx = Math.max(-60 * dp, Math.min(60 * dp, g[0] * k)), by = Math.max(-60 * dp, Math.min(60 * dp, -g[1] * k));
            c.drawCircle(cx + bx, cy + by, 6 * dp, line);
        } else {
            float ref = Math.round(t[0] / 90) * 90, r = 90 * dp, gap = 24 * dp;
            c.save();
            c.rotate(ref, cx, cy); // fixed stubs mark level for the current hold
            c.drawLine(cx - r - gap, cy, cx - r, cy, line);
            c.drawLine(cx + r, cy, cx + r + gap, cy, line);
            c.rotate(t[0] - ref, cx, cy); // the horizon as the phone sees it
            c.drawLine(cx - r + gap, cy, cx + r - gap, cy, line);
            c.restore();
        }
        line.setStyle(Paint.Style.FILL);
        line.setStrokeWidth(dp);
        line.setColor(0x66FFFFFF);
    }
}
