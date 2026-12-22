package dev.ccam;

import android.os.Bundle;
import android.util.Size;

/** ULTRA-RES ("50M"): the full-sensor 4:3 JPEG size of a camera, from its info Bundle. */
final class UltraRes {
    private UltraRes() {
    }

    /** True if {@link #size} comes from the maximum-resolution map and needs SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION. */
    static boolean needsMaxRes(Bundle info) {
        return largest43(info.getIntArray("jpegSizesMaxRes")) != null;
    }

    /** True if {@link #size} comes from the vendor's own list (Motorola) and needs the sensor's remosaic mode. */
    static boolean needsRemosaic(Bundle info) {
        return !needsMaxRes(info) && largest43(info.getIntArray("jpegSizesRemosaic")) != null;
    }

    /** Full-res size, or null when the camera has nothing above the binned 12.5 MP mode. */
    static Size size(Bundle info) {
        Size s = largest43(info.getIntArray("jpegSizesMaxRes"));
        if (s != null) return s;
        s = largest43(info.getIntArray("jpegSizesRemosaic"));
        if (s != null) return s;
        // Some HALs list the full size in the default map instead (remosaic without the capability).
        s = largest43(info.getIntArray("jpegSizes"));
        return s != null && s.getWidth() > 4096 ? s : null;
    }

    static Size largest43(int[] s) {
        if (s == null) return null;
        Size best = null;
        for (int k = 0; k + 1 < s.length; k += 2) {
            int w = s[k], h = s[k + 1];
            if (Math.abs((double) w / h - 4 / 3.0) > 0.01) continue;
            if (best == null || w * h > best.getWidth() * best.getHeight()) best = new Size(w, h);
        }
        return best;
    }
}
