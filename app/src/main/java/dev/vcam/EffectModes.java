package dev.vcam;

import android.view.View;
import android.widget.TextView;

/** TIMELAPSE, TILT-SHIFT and LONG EXPOSURE in the modes bar, their chip (speed or trails/water) and the tilt band. */
final class EffectModes {
    private static final int[] SPEEDS = {5, 10, 30, 120};

    private final Cam cam;
    private final TextView video, photo, lapse, tilt, longExp, chip;
    private final TiltBand band;
    private int speed = 10;
    private boolean trails = true;

    EffectModes(MainActivity a, Cam cam) {
        this.cam = cam;
        video = a.findViewById(R.id.modeVideo);
        photo = a.findViewById(R.id.modePhoto);
        lapse = a.findViewById(R.id.modeLapse);
        tilt = a.findViewById(R.id.modeTilt);
        longExp = a.findViewById(R.id.modeLong);
        chip = a.findViewById(R.id.fxChip);
        band = a.findViewById(R.id.tiltBand);
        band.cam = cam;
        lapse.setOnClickListener(v -> a.setMode(true, speed, false, 0));
        tilt.setOnClickListener(v -> a.setMode(false, 0, true, 0));
        longExp.setOnClickListener(v -> a.setMode(false, 0, false, longMode()));
        chip.setOnClickListener(v -> {
            if (cam.video) {
                int i = 0;
                while (SPEEDS[i] != speed) i++;
                speed = SPEEDS[(i + 1) % SPEEDS.length];
                cam.setEffects(true, speed, false, 0);
            } else {
                trails = !trails;
                cam.setEffects(false, 0, false, longMode());
            }
        });
    }

    private int longMode() {
        return trails ? LongExposure.LIGHTEN : LongExposure.AVERAGE;
    }

    /** Runs after MainActivity.refresh(): an effect mode takes the highlight from VIDEO or PHOTO. */
    void refresh() {
        boolean lapseOn = cam.video && cam.timelapse > 0;
        boolean tiltOn = !cam.video && cam.tilt;
        boolean longOn = !cam.video && cam.longExp != 0;
        if (lapseOn) MainActivity.styleMode(video, false);
        if (tiltOn || longOn) MainActivity.styleMode(photo, false);
        MainActivity.styleMode(lapse, lapseOn);
        MainActivity.styleMode(tilt, tiltOn);
        MainActivity.styleMode(longExp, longOn);
        chip.setVisibility((lapseOn || longOn) && !cam.recording ? View.VISIBLE : View.GONE);
        chip.setText(lapseOn ? cam.timelapse + "x" : cam.longExp == LongExposure.LIGHTEN ? "TRAILS" : "WATER");
        band.setVisibility(tiltOn ? View.VISIBLE : View.GONE);
    }
}
