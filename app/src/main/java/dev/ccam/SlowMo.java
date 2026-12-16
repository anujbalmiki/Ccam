package dev.ccam;

import android.media.MediaRecorder;
import android.os.Bundle;
import android.util.Log;

/**
 * SLOW MOTION on the main camera, the way the stock Motorola app does it on this MediaTek phone.
 * No camera lists CONSTRAINED_HIGH_SPEED_VIDEO; instead the HAL's "SMVR" feature runs in a regular
 * session: the session parameters and every request carry smvrMode = {fps, batch} (from the
 * camera's availableSmvrModes entry), hfpsMode = 0 and a fixed fps range, with EIS off. The
 * recorder takes every frame (capture rate = fps) into a 30 fps file without audio, so the clip
 * plays fps/30 times slower (the platform re-times the frames, as for time-lapse).
 */
final class SlowMo {
    static final String TAG = "CcamSlowMo";
    static final String UNAVAILABLE = "Slow motion isn't available";
    static final String MAIN_ONLY = "Slow motion uses the main camera only";
    /** Characteristic: {width, height, fps, batch} per mode, e.g. 1280 720 240 8, 1920 1080 120 4. */
    static final String MODES_KEY = "com.mediatek.smvrfeature.availableSmvrModes";
    private static final String SMVR_KEY = "com.mediatek.smvrfeature.smvrMode"; // {fps, batch}
    private static final String HFPS_KEY = "com.mediatek.streamingfeature.hfpsMode"; // 1 only for 60 fps normal video
    private static final int FILE_FPS = 30;
    // shortcut: encoder budget of about 80 Mbps in real time (each file second holds fps/30 seconds
    // of capture); raise it if slow-motion clips look blocky.
    private static final int REALTIME_BITRATE = 80_000_000;

    /** Capture rate: 120 (1080p) or 240 (720p), if the camera lists it. */
    volatile int fps = 120;

    /** The largest {width, height, fps, batch} entry for fps in availableSmvrModes, or null. */
    static int[] pick(int[] modes, int fps) {
        int[] best = null;
        if (modes != null) {
            for (int k = 0; k + 3 < modes.length; k += 4) {
                if (modes[k + 2] != fps || modes[k + 3] < 1) continue;
                if (best == null || modes[k] * modes[k + 1] > best[0] * best[1]) best = new int[]{modes[k], modes[k + 1], fps, modes[k + 3]};
            }
        }
        return best;
    }

    /** Camera params for mode m (from pick): fixed fps, EIS off, the vendor keys (CameraCore sets them by name). */
    static void apply(Bundle p, int[] m) {
        p.putInt("fps", m[2]);
        p.putBoolean("stab", false); // the stock app turns EIS off in slow motion
        Bundle v = new Bundle();
        v.putIntArray(SMVR_KEY, new int[]{m[2], m[3]});
        v.putIntArray(HFPS_KEY, new int[]{0});
        p.putBundle("vendor", v);
    }

    /** After the usual recorder setup: a 30 fps file that keeps every captured frame. */
    static void recorder(MediaRecorder r, int[] m) {
        int bitrate = REALTIME_BITRATE / (m[2] / FILE_FPS);
        r.setVideoFrameRate(FILE_FPS);
        r.setCaptureRate(m[2]);
        r.setVideoEncodingBitRate(bitrate);
        Log.i(TAG, "recorder " + m[0] + "x" + m[1] + " capture " + m[2] + " fps, file " + FILE_FPS + " fps, " + bitrate / 1_000_000 + " Mbps, no audio");
    }

    static void logSession(int[] m, String err) {
        Log.i(TAG, "session " + m[0] + "x" + m[1] + "@" + m[2] + " batch " + m[3] + ": " + (err == null ? "ok" : err));
    }
}
