package dev.ccam;

import android.content.res.ColorStateList;
import android.hardware.camera2.CaptureRequest;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * PRO mode panel, Moto style: a row of controls (ISO, shutter, white balance, focus, EV) and one
 * slider for the selected control. Index 0 of every list is AUTO, except EV where 0 is the middle.
 * Ranges come from the open camera's info Bundle; switching camera or format resets to auto.
 */
final class ProPanel {
    private static final int ACCENT = 0xFFA8C7FA;
    private static final int ISO = 0, S = 1, WB = 2, F = 3, EV = 4;
    private static final String[] NAMES = {"ISO", "S", "WB", "F", "EV"};
    private static final int[] ISOS = {50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
            1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800};
    private static final double[] SHUTTERS = {1 / 8000.0, 1 / 4000.0, 1 / 2000.0, 1 / 1000.0, 1 / 500.0, 1 / 250.0,
            1 / 125.0, 1 / 60.0, 1 / 30.0, 1 / 15.0, 1 / 8.0, 1 / 4.0, 1 / 2.0, 1, 2, 4, 8, 15, 30};
    private static final int[] WB_MODES = {CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT, CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_SHADE, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT, CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT};
    private static final String[] WB_NAMES = {"SUN", "CLOUD", "SHADE", "BULB", "FLUOR"};
    // shortcut: labels assume LENS_INFO_FOCUS_DISTANCE_CALIBRATION is not UNCALIBRATED; check it if distances look off.
    private static final double[] FOCUS_M = {10, 5, 3, 2, 1.5, 1, 0.7, 0.5, 0.3, 0.2, 0.15, 0.1, 0.07, 0.05};

    private final View root;
    private final Cam cam;
    private final TextView[] chips = new TextView[NAMES.length];
    private final SeekBar bar;
    private final List<List<String>> labels = new ArrayList<>();
    private final List<List<Double>> values = new ArrayList<>(); // NaN = auto
    private final int[] idx = new int[NAMES.length];
    private int sel;
    private Bundle info;
    private boolean video;
    private int fps;

    ProPanel(LinearLayout root, Cam cam) {
        this.root = root;
        this.cam = cam;
        LinearLayout row = new LinearLayout(root.getContext());
        for (int c = 0; c < NAMES.length; c++) {
            TextView t = new TextView(root.getContext());
            t.setGravity(Gravity.CENTER);
            t.setTextSize(12);
            t.setTypeface(null, android.graphics.Typeface.BOLD);
            t.setPadding(0, 12, 0, 12);
            int k = c;
            t.setOnClickListener(v -> select(k));
            row.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            chips[c] = t;
            labels.add(new ArrayList<>());
            values.add(new ArrayList<>());
        }
        root.addView(row);
        bar = new SeekBar(root.getContext());
        bar.setThumbTintList(ColorStateList.valueOf(ACCENT));
        bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int k, boolean fromUser) {
                if (!fromUser || k == idx[sel]) return;
                idx[sel] = k;
                apply(sel, values.get(sel).get(k));
                label(sel);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        root.addView(bar);
    }

    /** Call from the activity's refresh: shows or hides the panel and reloads ranges when the camera changed. */
    void sync() {
        root.setVisibility(cam.pro.on && cam.mode != Cam.NIGHT ? View.VISIBLE : View.GONE);
        Bundle i = cam.info();
        if (i == null || (i == info && cam.video == video && cam.fps == fps)) return;
        info = i;
        video = cam.video;
        fps = cam.fps;
        cam.pro.reset(); // old values may not fit this camera
        cam.updatePro();
        for (int c = 0; c < NAMES.length; c++) {
            labels.get(c).clear();
            values.get(c).clear();
            if (c != EV) add(c, "AUTO", Double.NaN);
        }
        int[] isoRange = i.getIntArray("isoRange");
        long[] expRange = i.getLongArray("exposureRange");
        if (isoRange != null) {
            for (int v : ISOS) if (v >= isoRange[0] && v <= isoRange[1]) add(ISO, String.valueOf(v), v);
        }
        if (expRange != null) {
            double maxNs = video ? 1e9 / fps : expRange[1]; // video can't expose longer than a frame
            for (double sec : SHUTTERS) {
                double ns = sec * 1e9;
                if (ns < expRange[0] || ns > Math.min(maxNs, expRange[1])) continue;
                add(S, sec >= 1 ? (int) sec + "s" : "1/" + Math.round(1 / sec), ns);
            }
        }
        int[] awb = i.getIntArray("awbModes");
        for (int k = 0; k < WB_MODES.length; k++) {
            if (has(awb, WB_MODES[k])) add(WB, WB_NAMES[k], WB_MODES[k]);
        }
        if (i.getBoolean("kelvin")) {
            for (int k = 2500; k <= 7500; k += 500) add(WB, k + "K", k);
        }
        float minFocus = i.getFloat("minFocus");
        if (minFocus > 0) {
            add(F, "∞", 0);
            for (double m : FOCUS_M) {
                if (1 / m <= minFocus) add(F, (m >= 1 ? String.valueOf((int) m) : String.format(Locale.US, "%.2f", m)) + "m", 1 / m);
            }
        }
        int[] ev = cam.evRange();
        float step = cam.evStep();
        for (int k = ev[0]; k <= ev[1]; k++) add(EV, k == 0 ? "0" : String.format(Locale.US, "%+.1f", k * step), k);
        for (int c = 0; c < NAMES.length; c++) {
            idx[c] = c == EV ? Math.max(0, values.get(EV).indexOf((double) cam.ev)) : 0;
            chips[c].setVisibility(values.get(c).size() > 1 ? View.VISIBLE : View.GONE);
            label(c);
        }
        if (values.get(sel).size() < 2) sel = EV; // the control that is always there when any is
        select(sel);
    }

    private void add(int c, String label, double v) {
        labels.get(c).add(label);
        values.get(c).add(v);
    }

    private void select(int c) {
        sel = c;
        for (int k = 0; k < chips.length; k++) chips[k].setTextColor(k == c ? ACCENT : 0xFFFFFFFF);
        bar.setMax(Math.max(0, values.get(c).size() - 1));
        bar.setProgress(idx[c]);
        bar.setContentDescription(NAMES[c]);
        bar.setStateDescription(labels.get(c).isEmpty() ? null : labels.get(c).get(idx[c]));
    }

    private void label(int c) {
        List<String> l = labels.get(c);
        String v = l.isEmpty() ? "" : l.get(idx[c]);
        chips[c].setText(NAMES[c] + "\n" + v);
        if (c == sel) bar.setStateDescription(v);
    }

    private void apply(int c, double v) {
        Pro p = cam.pro;
        boolean auto = Double.isNaN(v);
        switch (c) {
            case ISO -> p.iso = auto ? 0 : (int) v;
            case S -> p.exposureNs = auto ? 0 : (long) v;
            case WB -> { // presets are small AWB mode numbers, Kelvin values are >= 2500
                p.kelvin = !auto && v >= 1000 ? (int) v : 0;
                p.awb = !auto && v < 1000 ? (int) v : 0;
            }
            case F -> p.focusDist = auto ? -1 : (float) v;
            case EV -> {
                cam.setEv((int) v);
                return;
            }
        }
        cam.updatePro();
    }

    private static boolean has(int[] values, int v) {
        if (values == null) return false;
        for (int x : values) if (x == v) return true;
        return false;
    }
}
