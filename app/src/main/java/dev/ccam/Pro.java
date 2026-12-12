package dev.ccam;

import android.hardware.camera2.params.RggbChannelVector;
import android.os.Bundle;

/** PRO mode manual values, set by {@link ProPanel}, sent to the core as request keys. 0 / -1 mean auto. */
final class Pro {
    volatile boolean on;
    volatile int iso;            // 0 = auto
    volatile long exposureNs;    // 0 = auto
    volatile int awb;            // CONTROL_AWB_MODE_* preset, 0 = auto
    volatile int kelvin;         // manual white balance, 0 = off
    volatile float focusDist = -1; // diopters (0 = infinity), -1 = auto

    void apply(Bundle p) {
        if (!on) return;
        if (iso > 0) p.putInt("iso", iso);
        if (exposureNs > 0) p.putLong("exposureNs", exposureNs);
        if (kelvin > 0) p.putInt("kelvin", kelvin);
        else if (awb > 0) p.putInt("awb", awb);
        if (focusDist >= 0) p.putFloat("focusDist", focusDist);
    }

    void reset() {
        iso = 0;
        exposureNs = 0;
        awb = 0;
        kelvin = 0;
        focusDist = -1;
    }

    /**
     * White balance gains for a light of this colour temperature: the inverse of its RGB (Tanner
     * Helland's blackbody fit), times 2 for the typical sensor red/blue base gain.
     * shortcut: approximate, not calibrated to this sensor; upgrade to COLOR_CORRECTION_MODE_CCT (API 36)
     * if the HAL lists it, or to the sensor's calibration matrices.
     */
    static RggbChannelVector kelvinGains(int k) {
        double t = k / 100.0;
        double r = t <= 66 ? 255 : 329.698727446 * Math.pow(t - 60, -0.1332047592);
        double g = t <= 66 ? 99.4708025861 * Math.log(t) - 161.1195681661 : 288.1221695283 * Math.pow(t - 60, -0.0755148492);
        double b = t >= 66 ? 255 : t <= 19 ? 1 : 138.5177312231 * Math.log(t - 10) - 305.0447927307;
        r = clamp(r);
        g = clamp(g);
        b = clamp(b);
        float rg = (float) Math.min(8, 2 * g / r), bg = (float) Math.min(8, 2 * g / b);
        return new RggbChannelVector(rg, 1, 1, bg);
    }

    private static double clamp(double v) {
        return Math.max(1, Math.min(255, v));
    }
}
