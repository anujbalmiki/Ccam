package dev.ccam;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.RggbChannelVector;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.camera2.params.TonemapCurve;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Owns up to two CameraDevices (slots) and their sessions. {@link #local(Context)} runs it inside
 * Ccam; the app's allowlisted package name lets this in-process CameraManager open the hidden
 * ultrawide, telephoto and combined lenses alongside the main and selfie cameras.
 * Surfaces come from Ccam (preview, encoder, JPEG reader); only camera control lives here.
 */
public class CameraCore extends ICameraCore.Stub {
    private static final long WAIT_S = 5;

    private final CameraManager cm;
    private final HandlerThread thread = new HandlerThread("core");
    private final Handler h;

    private static final int SLOTS = 2;
    // Written on the camera handler thread during open, read by the synchronized binder calls.
    private final CameraDevice[] devices = new CameraDevice[SLOTS];
    private final String[] ids = new String[SLOTS];
    private final CameraCaptureSession[] sessions = new CameraCaptureSession[SLOTS];
    private final Surface[][] outputs = new Surface[SLOTS][];
    private final ImageReader[] raws = new ImageReader[SLOTS]; // RAW_SENSOR stream of a slot, owned here: DngCreator needs the capture result
    private volatile ICameraCallback callback;
    // endSession: the session being ended and its idle and closed signals (one at a time, under the lock).
    private static final long END_WAIT_MS = 500;
    private volatile CameraCaptureSession ending;
    private volatile CountDownLatch endIdle, endClosed;
    private CameraCaptureSession logged; // repeat: the session whose frames frameLog already watches

    static CameraCore local(Context ctx) {
        return new CameraCore(ctx.getSystemService(CameraManager.class));
    }

    private CameraCore(CameraManager cm) {
        this.cm = cm;
        thread.start();
        h = new Handler(thread.getLooper());
    }

    @Override
    public void destroy() {
        close();
        System.exit(0);
    }

    @Override
    public Bundle info(String id) {
        try {
            CameraCharacteristics c = cm.getCameraCharacteristics(id);
            Bundle b = new Bundle();
            b.putInt("facing", c.get(CameraCharacteristics.LENS_FACING));
            b.putInt("sensorDeg", c.get(CameraCharacteristics.SENSOR_ORIENTATION));
            Rect a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            b.putIntArray("activeArray", new int[]{a.width(), a.height()});
            // Lens pair handoff: focal length and principal point in active-array pixels. shortcut: the
            // poses (LENS_POSE_*) are left out, so lens tilt and parallax come only from Gl's runtime
            // measurement; use them if handoffs still jump where the measurement fails (flat scenes).
            float[] k = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
            Rect pre = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
            if (k != null && k.length >= 4 && k[0] > 0 && pre != null) { // k is relative to the pre-correction array
                b.putFloatArray("calib", new float[]{k[0], k[2] + pre.left - a.left, k[3] + pre.top - a.top});
            }
            Range<Float> z = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            b.putFloatArray("zoomRange", z == null ? new float[]{1, 1} : new float[]{z.getLower(), z.getUpper()});
            Range<Integer> ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            b.putIntArray("evRange", ev == null ? new int[]{0, 0} : new int[]{ev.getLower(), ev.getUpper()});
            Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            b.putFloat("evStep", step == null ? 1 / 3f : step.floatValue());
            b.putIntArray("afModes", c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
            int[] ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            b.putBoolean("ois", ois != null && contains(ois, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON));
            b.putBoolean("flash", Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)));
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            b.putIntArray("previewSizes", flatten(map.getOutputSizes(SurfaceHolder.class)));
            b.putIntArray("jpegSizes", flatten(map.getOutputSizes(ImageFormat.JPEG)));
            // PRO mode ranges, only when the HAL honours manual values.
            int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            Range<Integer> iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            if (contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) && iso != null && exp != null) {
                b.putIntArray("isoRange", new int[]{iso.getLower(), iso.getUpper()});
                b.putLongArray("exposureRange", new long[]{exp.getLower(), exp.getUpper()});
                Float mf = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                b.putFloat("minFocus", mf == null ? 0 : mf); // diopters; 0 = fixed focus
            }
            Float near = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            b.putFloat("nearFocus", near == null ? 0 : near); // auto macro: closest focus in diopters, any camera
            int fm = 0; // face detection for tracking: SIMPLE if listed, else FULL, else none
            int[] faceModes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
            for (int m : faceModes == null ? new int[0] : faceModes) {
                if (m == CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE || m == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL && fm == 0) fm = m;
            }
            b.putInt("faceMode", fm);
            b.putBoolean("kelvin", contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING));
            b.putIntArray("awbModes", c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES));
            // ULTRA-RES: JPEG sizes that need SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION.
            StreamConfigurationMap maxMap = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
            if (maxMap != null && contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)) {
                Size[] s = maxMap.getOutputSizes(ImageFormat.JPEG);
                if (s != null) b.putIntArray("jpegSizesMaxRes", flatten(s));
            }
            try { // Motorola: full-sensor sizes left out of the standard maps, remosaiced by the sensor
                int[] full = c.get(new CameraCharacteristics.Key<>("com.lenovo.moto.quadra_cfa.high_resolution_sizes", int[].class));
                if (full != null) b.putIntArray("jpegSizesRemosaic", full);
            } catch (Exception ignored) {
            }
            b.putIntArray("yuvSizes", flatten(map.getOutputSizes(ImageFormat.YUV_420_888))); // long exposure
            DynamicRangeProfiles dr = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
            b.putBoolean("raw", contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)); // PRO DNG
            b.putBoolean("hlg", dr != null && dr.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10)); // HDR video
            try { // MediaTek slow motion modes; other HALs don't know the tag
                int[] smvr = c.get(new CameraCharacteristics.Key<>(SlowMo.MODES_KEY, int[].class));
                if (smvr != null) b.putIntArray("smvrModes", smvr);
            } catch (Exception ignored) {
            }
            return b;
        } catch (Exception e) {
            return null; // hidden from this process, or no such camera
        }
    }

    @Override
    public synchronized String openDevices(String[] want, ICameraCallback cb) {
        callback = cb;
        if (want.length > SLOTS) return "at most " + SLOTS + " cameras";
        boolean allOpen = true;
        for (String id : want) if (slotOf(id) < 0) allOpen = false;
        if (allOpen) { // keep what is open (and streaming): drop extras, reorder into the wanted slots
            CameraDevice[] d = new CameraDevice[SLOTS];
            String[] n = new String[SLOTS];
            CameraCaptureSession[] se = new CameraCaptureSession[SLOTS];
            Surface[][] o = new Surface[SLOTS][];
            for (int i = 0; i < want.length; i++) {
                int k = slotOf(want[i]);
                d[i] = devices[k];
                n[i] = ids[k];
                se[i] = sessions[k];
                o[i] = outputs[k];
                devices[k] = null;
                ids[k] = null;
                sessions[k] = null;
            }
            close();
            System.arraycopy(d, 0, devices, 0, SLOTS);
            System.arraycopy(n, 0, ids, 0, SLOTS);
            System.arraycopy(se, 0, sessions, 0, SLOTS);
            System.arraycopy(o, 0, outputs, 0, SLOTS);
            return null;
        }
        close();
        // The MediaTek HAL refuses a second camera ("Too many users") once one streams, so open all
        // of them back to back before any session is configured.
        CountDownLatch opened = new CountDownLatch(want.length);
        String[] errors = new String[want.length];
        for (int i = 0; i < want.length; i++) {
            int k = i;
            try {
                cm.openCamera(want[k], new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice d) {
                        devices[k] = d;
                        ids[k] = want[k];
                        opened.countDown();
                    }

                    @Override
                    public void onDisconnected(CameraDevice d) {
                        lost(k, d, "Camera was taken by another app");
                        errors[k] = "camera " + want[k] + " disconnected";
                        opened.countDown();
                    }

                    @Override
                    public void onError(CameraDevice d, int code) {
                        lost(k, d, "Camera error " + code);
                        errors[k] = "camera " + want[k] + " error " + code;
                        opened.countDown();
                    }
                }, h);
            } catch (Exception e) {
                errors[k] = "can't open camera " + want[k] + ": " + e.getMessage();
                opened.countDown();
            }
        }
        try {
            if (!opened.await(WAIT_S, TimeUnit.SECONDS)) errors[0] = "camera open timed out";
        } catch (InterruptedException e) {
            errors[0] = "interrupted";
        }
        for (int i = 0; i < want.length; i++) {
            String err = errors[i] != null ? errors[i] : devices[i] == null ? "camera " + want[i] + " didn't open" : null;
            if (err != null) {
                close();
                return err;
            }
        }
        return null;
    }

    @Override
    public synchronized String configure(int slot, Surface[] outs, Bundle params) {
        CameraDevice device = devices[slot];
        if (device == null) return "no camera in slot " + slot;
        endSession(slot);
        dropRaw(slot);
        outputs[slot] = outs;
        try {
            List<OutputConfiguration> configs = new ArrayList<>();
            for (Surface s : outs) configs.add(new OutputConfiguration(s));
            if (params.getBoolean("raw")) {
                Size r = largest(cm.getCameraCharacteristics(ids[slot]).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.RAW_SENSOR));
                raws[slot] = ImageReader.newInstance(r.getWidth(), r.getHeight(), ImageFormat.RAW_SENSOR, 2);
                configs.add(new OutputConfiguration(raws[slot].getSurface()));
            }
            int[] maxRes = params.getIntArray("maxResOutputs"); // ULTRA-RES JPEG reader
            if (maxRes != null) for (int k : maxRes) configs.get(k).addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
            if (params.getBoolean("hlg10")) {
                for (OutputConfiguration c : configs) c.setDynamicRangeProfile(DynamicRangeProfiles.HLG10);
                android.util.Log.i("Ccam", "camera " + ids[slot] + " slot " + slot + ": HLG10 on " + configs.size() + " outputs");
            }
            CountDownLatch ready = new CountDownLatch(1);
            CameraCaptureSession[] result = new CameraCaptureSession[1];
            SessionConfiguration sc = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs,
                    h::post, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    result[0] = s;
                    ready.countDown();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    ready.countDown();
                }

                @Override
                public void onReady(CameraCaptureSession s) {
                    if (s == ending) endIdle.countDown();
                }

                @Override
                public void onClosed(CameraCaptureSession s) {
                    if (s == ending) endClosed.countDown();
                }
            });
            // Session parameters (fps range above all) let the HAL pick the right sensor mode up front.
            sc.setSessionParameters(request(slot, params, new int[]{0}).build());
            device.createCaptureSession(sc);
            if (!ready.await(WAIT_S, TimeUnit.SECONDS) || result[0] == null) return "session failed";
            sessions[slot] = result[0];
            return null;
        } catch (Exception e) {
            return "session error: " + e.getMessage();
        }
    }

    @Override
    public synchronized String repeat(int slot, Bundle params, int[] targets) {
        CameraCaptureSession s = sessions[slot];
        if (s == null) return "no session";
        try {
            // Vendor keys (slow motion): log the first second of each session for debugging from logcat.
            CameraCaptureSession.CaptureCallback log = params.containsKey("vendor") && s != logged ? frameLog() : null;
            if (log != null) logged = s;
            else if (params.getBoolean("watch")) log = watcher(slot);
            s.setRepeatingRequest(request(slot, params, targets).build(), log, h);
            return null;
        } catch (Exception e) {
            return "request failed: " + e.getMessage();
        }
    }

    @Override
    public synchronized String capture(int slot, Bundle params, int[] targets) {
        CameraCaptureSession s = sessions[slot];
        if (s == null) return "no session";
        try {
            s.capture(request(slot, params, targets).build(), params.getInt("template") == CameraDevice.TEMPLATE_STILL_CAPTURE ? shotLog(params.getLong("pressNs")) : null, h);
            return null;
        } catch (Exception e) {
            return "capture failed: " + e.getMessage();
        }
    }

    @Override
    public synchronized String captureRaw(int slot, Bundle params, int[] targets, ParcelFileDescriptor dng) {
        CameraCaptureSession s = sessions[slot];
        ImageReader reader = raws[slot];
        if (s == null || reader == null) {
            closeQuietly(dng);
            return s == null ? "no session" : "no RAW stream";
        }
        try {
            CameraCharacteristics chars = cm.getCameraCharacteristics(ids[slot]);
            int deg = params.getInt("jpegOrientation");
            // shortcut: one RAW shot in flight at a time (the first image and result pair up); key them by timestamp for faster shooting.
            TotalCaptureResult[] res = new TotalCaptureResult[1];
            Image[] img = new Image[1];
            Runnable write = () -> {
                if (res[0] == null || img[0] == null) return;
                String err = null;
                try (Image i = img[0]; java.io.FileOutputStream os = new java.io.FileOutputStream(dng.getFileDescriptor())) {
                    new DngCreator(chars, res[0]).setOrientation(deg == 90 ? ExifInterface.ORIENTATION_ROTATE_90
                            : deg == 180 ? ExifInterface.ORIENTATION_ROTATE_180 : deg == 270 ? ExifInterface.ORIENTATION_ROTATE_270
                            : ExifInterface.ORIENTATION_NORMAL).writeImage(os, i);
                } catch (Exception e) {
                    err = "RAW not saved: " + e.getMessage();
                }
                reader.setOnImageAvailableListener(null, null);
                closeQuietly(dng);
                ICameraCallback cb = callback;
                try {
                    if (cb != null) cb.onRaw(err);
                } catch (Exception ignored) {
                }
            };
            reader.setOnImageAvailableListener(r -> {
                if (img[0] != null) return;
                img[0] = r.acquireNextImage();
                write.run();
            }, h);
            CaptureRequest.Builder b = request(slot, params, targets);
            b.addTarget(reader.getSurface());
            s.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request, TotalCaptureResult result) {
                    res[0] = result;
                    write.run();
                }

                @Override
                public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request, CaptureFailure failure) {
                    reader.setOnImageAvailableListener(null, null);
                    closeQuietly(dng);
                    ICameraCallback cb = callback;
                    try {
                        if (cb != null) cb.onRaw("RAW capture failed: " + failure.getReason());
                    } catch (Exception ignored) {
                    }
                }
            }, h);
            return null;
        } catch (Exception e) {
            closeQuietly(dng);
            return "capture failed: " + e.getMessage();
        }
    }

    private void dropRaw(int slot) {
        if (raws[slot] != null) raws[slot].close();
        raws[slot] = null;
    }

    private static void closeQuietly(ParcelFileDescriptor f) {
        try {
            f.close();
        } catch (Exception ignored) {
        }
    }

    private static Size largest(Size[] sizes) {
        Size best = sizes[0];
        for (Size s : sizes) if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        return best;
    }

    @Override
    public synchronized void close() {
        for (int i = 0; i < SLOTS; i++) endSession(i); // all sessions drained before any device goes
        for (int i = 0; i < SLOTS; i++) dropRaw(i);
        for (int i = 0; i < SLOTS; i++) {
            if (devices[i] != null) devices[i].close();
            devices[i] = null;
            ids[i] = null;
            outputs[i] = null;
        }
    }

    /**
     * Stops a slot's session and waits until its in-flight frames are done (onReady) and it is closed
     * (onClosed), so the camera lets go of its outputs (the persistent encoder surface above all)
     * before a device closes or another session takes them. Closing the device with encoder frames
     * in flight crashed the MediaTek HAL (TPINode, libfeature_vrp) mid-recording.
     */
    private void endSession(int slot) {
        CameraCaptureSession s = sessions[slot];
        sessions[slot] = null;
        if (s == null) return;
        endIdle = new CountDownLatch(1);
        endClosed = new CountDownLatch(1);
        ending = s;
        try {
            s.stopRepeating();
            endIdle.await(END_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) { // already closed or its device is gone
        }
        s.close();
        try {
            endClosed.await(END_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        ending = null;
    }

    private int slotOf(String id) {
        for (int i = 0; i < SLOTS; i++) if (id.equals(ids[i]) && devices[i] != null) return i;
        return -1;
    }

    private void lost(int slot, CameraDevice d, String message) {
        d.close();
        if (devices[slot] == d) {
            devices[slot] = null;
            sessions[slot] = null;
            ids[slot] = null;
        }
        notifyError(message);
    }

    /** Manual white balance from the slot camera's colour calibration, or the generic fit without one. */
    // Flat video profile: black lifted to 0.08 and white held at 0.92 on a straight line, so the clip keeps
    // shadow and highlight detail for grading. A log curve (mid grey to 0.54) came out washed out here: the
    // curve's input mid sits near 0.37 on this ISP, not 0.18. shortcut: saturation stays as the ISP sets it.
    private static final TonemapCurve FLAT;

    static {
        float[] c = new float[2 * 33];
        for (int k = 0; k <= 32; k++) {
            float x = k / 32f;
            c[2 * k] = x;
            c[2 * k + 1] = 0.08f + 0.84f * x;
        }
        FLAT = new TonemapCurve(c, c, c);
    }

    private RggbChannelVector kelvinGains(int slot, int k) throws Exception {
        CameraCharacteristics c = cm.getCameraCharacteristics(ids[slot]);
        ColorSpaceTransform m1 = c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1), m2 = c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2);
        Integer i1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1);
        Byte i2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2);
        int t1 = i1 == null ? 0 : Pro.illuminantKelvin(i1), t2 = i2 == null ? t1 : Pro.illuminantKelvin(i2);
        if (m1 == null || t1 == 0) return Pro.kelvinGains(k);
        if (m2 == null || t2 == 0) {
            m2 = m1;
            t2 = t1;
        }
        float[] g = Pro.kelvinGains(k, floats(m1), t1, floats(m2), t2);
        return new RggbChannelVector(g[0], 1, 1, g[1]);
    }

    private static float[] floats(ColorSpaceTransform t) {
        Rational[] r = new Rational[9];
        t.copyElements(r, 0);
        float[] f = new float[9];
        for (int i = 0; i < 9; i++) f[i] = r[i].floatValue();
        return f;
    }

    private void notifyError(String msg) {
        ICameraCallback cb = callback;
        if (cb == null) return;
        try {
            cb.onError(msg);
        } catch (Exception ignored) {
        }
    }

    private CaptureRequest.Builder request(int slot, Bundle p, int[] targets) throws Exception {
        CaptureRequest.Builder b = devices[slot].createCaptureRequest(p.getInt("template"));
        for (int t : targets) b.addTarget(outputs[slot][t]);
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        if (p.containsKey("af")) b.set(CaptureRequest.CONTROL_AF_MODE, p.getInt("af"));
        if (p.getBoolean("afHold")) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (p.getBoolean("afTrigger")) b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
        int fps = p.getInt("fps");
        if (fps > 0) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
        if (p.containsKey("stab")) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, p.getBoolean("stab")
                    ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        if (p.getBoolean("ois")) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, p.getFloat("zoom", 1f));
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, p.getInt("ev"));
        b.set(CaptureRequest.FLASH_MODE, p.getBoolean("torch") ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        int flash = p.getInt("flashMode");
        if (flash != 0 && !p.getBoolean("torch")) {
            b.set(CaptureRequest.CONTROL_AE_MODE, flash == 1 ? CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                    : CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        }
        if (p.getBoolean("precapture")) {
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
        }
        int fm = p.getInt("faces");
        if (fm != 0) b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, fm);
        int[] crop = p.getIntArray("crop"); // tracking: a pan and extra zoom inside the zoomed view
        if (crop != null) b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(crop[0], crop[1], crop[2], crop[3]));
        int[] r = p.getIntArray("region"); // left, top, right, bottom in active-array pixels
        if (r != null) {
            MeteringRectangle[] m = {new MeteringRectangle(new Rect(r[0], r[1], r[2], r[3]), MeteringRectangle.METERING_WEIGHT_MAX - 1)};
            b.set(CaptureRequest.CONTROL_AF_REGIONS, m);
            b.set(CaptureRequest.CONTROL_AE_REGIONS, m);
        }
        if (p.containsKey("jpegOrientation")) {
            b.set(CaptureRequest.JPEG_ORIENTATION, p.getInt("jpegOrientation"));
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
        }
        if (p.getBoolean("maxRes")) b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
        // PRO mode. Absent key = auto.
        int iso = p.getInt("iso");
        long exposure = p.getLong("exposureNs");
        if (iso > 0 || exposure > 0) {
            // shortcut: AE off needs both values, so a missing one gets a fixed default; upgrade to
            // CONTROL_AE_PRIORITY_MODE (API 36) if the HAL ever lists it.
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso > 0 ? iso : 400);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure > 0 ? exposure : fps > 0 ? 1_000_000_000L / fps : 20_000_000L);
            if (fps > 0) b.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / fps); // AE off ignores the fps range
        }
        if (p.containsKey("kelvin")) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinGains(slot, p.getInt("kelvin")));
        } else if (p.containsKey("awb")) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, p.getInt("awb"));
        }
        if (p.containsKey("focusDist")) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, p.getFloat("focusDist"));
        }
        if (p.getBoolean("lock")) {
            b.set(CaptureRequest.CONTROL_AE_LOCK, true);
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
            // AUTO without a trigger leaves the lens where continuous AF put it.
            if (!p.containsKey("focusDist")) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        }
        if (p.getBoolean("flat")) {
            b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE);
            b.set(CaptureRequest.TONEMAP_CURVE, FLAT);
        }
        if (p.getBoolean("remosaic")) {
            try { // Motorola: read the full quad-Bayer sensor instead of the binned one
                b.set(new CaptureRequest.Key<>("com.lenovo.moto.quadra_cfa.do_remosaic", byte[].class), new byte[]{1});
            } catch (Exception e) {
                Log.i("Ccam", "remosaic keys: " + e);
            }
        }
        if (p.getBoolean("zsl")) {
            try { // MediaTek's ZSL buffer; other HALs don't know the tag
                b.set(new CaptureRequest.Key<>("com.mediatek.control.capture.zsl.mode", byte[].class), new byte[]{1});
            } catch (Exception ignored) {
            }
        }
        if (p.getInt("template") == CameraDevice.TEMPLATE_STILL_CAPTURE) {
            b.set(CaptureRequest.CONTROL_ENABLE_ZSL, p.getBoolean("zslShot"));
            if (p.getBoolean("zslShot") && p.getLong("pressNs") > 0) {
                try { // without it the MediaTek buffer hands back a frame about 300 ms before the press
                    b.set(new CaptureRequest.Key<>("com.mediatek.control.capture.zsl.timestamp", long[].class), new long[]{p.getLong("pressNs")});
                } catch (Exception ignored) {
                }
            }
        }
        Bundle v = p.getBundle("vendor"); // vendor tags by name, int32 values; an unknown name throws
        if (v != null) for (String k : v.keySet()) b.set(new CaptureRequest.Key<>(k, int[].class), v.getIntArray(k));
        return b;
    }

    /** Logs how far a still's frame is from the shutter press (timestamps are REALTIME here): negative means before it. */
    private static CameraCaptureSession.CaptureCallback shotLog(long press) {
        long asked = press > 0 ? press : android.os.SystemClock.elapsedRealtimeNanos();
        return new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                Long ts = t.get(CaptureResult.SENSOR_TIMESTAMP);
                if (ts != null) Log.i("Ccam", "still frame " + (ts - asked) / 1_000_000 + " ms from the press, zsl " + t.get(CaptureResult.CONTROL_ENABLE_ZSL)
                        + ", result after " + (android.os.SystemClock.elapsedRealtimeNanos() - asked) / 1_000_000 + " ms");
            }
        };
    }

    private static final long WATCH_MS = 66;
    private final long[] watched = new long[SLOTS]; // per slot, when the last result went out (repeat makes a new watcher each time)

    /** Sends a slot's focus distance, AF state, active lens and faces to Ccam, at most every WATCH_MS. */
    private CameraCaptureSession.CaptureCallback watcher(int slot) {
        return new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                long now = android.os.SystemClock.uptimeMillis();
                ICameraCallback cb = callback;
                if (cb == null || now - watched[slot] < WATCH_MS) return;
                watched[slot] = now;
                Bundle b = new Bundle();
                Float d = t.get(CaptureResult.LENS_FOCUS_DISTANCE);
                if (d != null) b.putFloat("focusDist", d);
                Integer af = t.get(CaptureResult.CONTROL_AF_STATE);
                if (af != null) b.putInt("af", af);
                Integer ae = t.get(CaptureResult.CONTROL_AE_STATE);
                if (ae != null) b.putInt("ae", ae);
                Integer iso = t.get(CaptureResult.SENSOR_SENSITIVITY), boost = t.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
                Long exp = t.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                if (iso != null && exp != null) {
                    b.putInt("iso", boost == null ? iso : iso * boost / 100);
                    b.putLong("exposureNs", exp);
                }
                String lens = t.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                if (lens != null) b.putString("lens", lens);
                android.hardware.camera2.params.Face[] f = t.get(CaptureResult.STATISTICS_FACES);
                if (f != null) {
                    int[] out = new int[f.length * 4];
                    for (int i = 0; i < f.length; i++) {
                        Rect q = f[i].getBounds();
                        out[4 * i] = q.left;
                        out[4 * i + 1] = q.top;
                        out[4 * i + 2] = q.right;
                        out[4 * i + 3] = q.bottom;
                    }
                    b.putIntArray("faces", out);
                }
                try {
                    cb.onResult(slot, b);
                } catch (Exception ignored) {
                }
            }
        };
    }

    /** Logs the first frame of a session and how many frames came in its first second. */
    private static CameraCaptureSession.CaptureCallback frameLog() {
        return new CameraCaptureSession.CaptureCallback() {
            private long first;
            private int frames;

            @Override
            public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                if (frames < 0) return;
                long now = android.os.SystemClock.elapsedRealtime();
                if (frames++ == 0) {
                    first = now;
                    Log.i(SlowMo.TAG, "first frame, fps range " + t.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
                            + ", frame duration " + t.get(CaptureResult.SENSOR_FRAME_DURATION) + " ns");
                } else if (now - first >= 1000) {
                    Log.i(SlowMo.TAG, frames + " frames in " + (now - first) + " ms");
                    frames = -1;
                }
            }

            @Override
            public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
                if (frames >= 0) Log.w(SlowMo.TAG, "capture failed, reason " + f.getReason());
            }
        };
    }

    private static boolean contains(int[] values, int v) {
        if (values == null) return false;
        for (int x : values) if (x == v) return true;
        return false;
    }

    private static int[] flatten(Size[] sizes) {
        int[] out = new int[sizes.length * 2];
        for (int i = 0; i < sizes.length; i++) {
            out[2 * i] = sizes[i].getWidth();
            out[2 * i + 1] = sizes[i].getHeight();
        }
        return out;
    }
}
