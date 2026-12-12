package dev.vcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/** Panorama overlay: level guide line, an arrow that shows aim and pan direction, and a progress bar. */
public class PanoGuide extends View {
    private static final int ACCENT = 0xFFA8C7FA, WARN = 0xFFE5322D;

    float progress; // 0..1 of the sweep
    int dir;        // 0 unknown, 1 right, -1 left
    float tilt;     // -1..1, positive: camera aims too high
    boolean active, warn;

    private final float dp = getResources().getDisplayMetrics().density;
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();

    public PanoGuide(Context c, AttributeSet a) {
        super(c, a);
        line.setStrokeWidth(2 * dp);
        line.setColor(0x99FFFFFF);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), cy = h / 2, left = w * 0.1f, right = w * 0.9f, span = right - left;
        c.drawLine(left, cy, right, cy, line);

        // Progress bar near the bottom, filling from the side the pan started on.
        float by = h - 36 * dp, bh = 6 * dp;
        fill.setColor(0x55FFFFFF);
        c.drawRoundRect(left, by, right, by + bh, bh / 2, bh / 2, fill);
        if (active && progress > 0) {
            fill.setColor(ACCENT);
            float len = span * Math.min(1, progress);
            if (dir >= 0) c.drawRoundRect(left, by, left + len, by + bh, bh / 2, bh / 2, fill);
            else c.drawRoundRect(right - len, by, right, by + bh, bh / 2, bh / 2, fill);
        }

        // Arrow on the line: moves along with progress, leaves the line when the phone tilts.
        float y = cy - Math.max(-1, Math.min(1, tilt)) * h * 0.2f;
        fill.setColor(warn ? WARN : active ? ACCENT : 0xFFFFFFFF);
        if (!active || dir == 0) {
            drawArrow(c, w / 2 + 14 * dp, y, 1);
            drawArrow(c, w / 2 - 14 * dp, y, -1);
        } else {
            float x = dir > 0 ? left + progress * span : right - progress * span;
            drawArrow(c, x, y, dir);
        }
    }

    private void drawArrow(Canvas c, float x, float y, int d) {
        float s = 12 * dp;
        arrow.reset();
        arrow.moveTo(x + d * s, y);
        arrow.lineTo(x - d * s * 0.6f, y - s * 0.8f);
        arrow.lineTo(x - d * s * 0.6f, y + s * 0.8f);
        arrow.close();
        c.drawPath(arrow, fill);
    }
}
