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
     * White balance gains {red, blue} (green 1) for a light of k kelvin, the DNG way: its blackbody
     * white through the sensor's XYZ-to-camera matrix, interpolated by 1/T between the two calibration
     * illuminants (cm1 at t1, cm2 at t2, row-major 3x3).
     * shortcut: ignores SENSOR_CALIBRATION_TRANSFORM (identity on this phone); multiply it in if a phone has one.
     */
    static float[] kelvinGains(int k, float[] cm1, int t1, float[] cm2, int t2) {
        double t = Math.max(1667, Math.min(25000, k));
        // Planckian locus xy (Kim et al. cubic fit).
        double x = t <= 4000 ? -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
                : -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390;
        double y = t <= 2222 ? -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
                : t <= 4000 ? -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
                : 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483;
        double[] xyz = {x / y, 1, (1 - x - y) / y};
        double w = t1 == t2 ? 1 : Math.max(0, Math.min(1, (1 / t - 1.0 / t2) / (1.0 / t1 - 1.0 / t2)));
        double[] n = new double[3];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) n[r] += (w * cm1[r * 3 + c] + (1 - w) * cm2[r * 3 + c]) * xyz[c];
        }
        return new float[]{(float) Math.min(8, n[1] / n[0]), (float) Math.min(8, n[1] / n[2])};
    }

    /** Colour temperature of a CameraCharacteristics SENSOR_REFERENCE_ILLUMINANT value, 0 if unknown. */
    static int illuminantKelvin(int i) {
        return switch (i) {
            case 17, 12, 3 -> 2856; // standard A, tungsten
            case 18 -> 4874; // standard B
            case 19, 20 -> 5503; // standard C (6774 K, near D55 here), D55
            case 21, 1 -> 6504; // D65, daylight
            case 22 -> 7504; // D75
            case 23 -> 5003; // D50
            case 24 -> 3200; // ISO studio tungsten
            case 14, 2 -> 4150; // cool white fluorescent, fluorescent
            default -> 0;
        };
    }

    /**
     * Fallback when the camera has no calibration: the inverse of the light's RGB (Tanner Helland's
     * blackbody fit), times 2 for a typical sensor red/blue base gain. Not calibrated: on this phone
     * it came out bluer than auto at every setting.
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
