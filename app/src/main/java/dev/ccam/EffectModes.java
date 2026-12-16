package dev.ccam;

import android.view.View;
import android.widget.TextView;

/** TIMELAPSE, SLOW MOTION, TILT-SHIFT and LONG EXPOSURE: their chip (speed, capture rate, or trails/water) and the tilt band. */
final class EffectModes {
    private static final int[] SPEEDS = {5, 10, 30, 120};

    private final Cam cam;
    private final TextView chip;
    private final TiltBand band;

    EffectModes(MainActivity a, Cam cam) {
        this.cam = cam;
        chip = a.findViewById(R.id.fxChip);
        band = a.findViewById(R.id.tiltBand);
        band.cam = cam;
        chip.setOnClickListener(v -> {
            if (cam.mode == Cam.TIMELAPSE) {
                int i = 0;
                while (i < SPEEDS.length - 1 && SPEEDS[i] != cam.timelapse) i++;
                cam.setTimelapse(SPEEDS[(i + 1) % SPEEDS.length]);
            } else if (cam.mode == Cam.SLOWMO) {
                cam.setSlowFps(cam.slowMo.fps == 120 ? 240 : 120);
            } else {
                cam.setLongStyle(cam.longStyle == LongExposure.LIGHTEN ? LongExposure.AVERAGE : LongExposure.LIGHTEN);
            }
        });
    }

    void refresh() {
        boolean lapse = cam.mode == Cam.TIMELAPSE, longExp = cam.mode == Cam.LONG_EXP, slow = cam.mode == Cam.SLOWMO;
        chip.setVisibility((lapse || longExp || slow) && !cam.recording ? View.VISIBLE : View.GONE);
        chip.setText(lapse ? cam.timelapse + "x" : slow ? (cam.slowMo.fps == 240 ? "720p 240" : "1080p 120")
                : cam.longStyle == LongExposure.LIGHTEN ? "TRAILS" : "WATER");
        band.setVisibility(cam.mode == Cam.TILT ? View.VISIBLE : View.GONE);
    }
}
