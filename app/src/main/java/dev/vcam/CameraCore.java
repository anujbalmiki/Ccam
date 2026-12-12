package dev.vcam;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Owns the CameraDevice and its session. One class, two homes:
 * - {@link #local(Context)}: inside VCam, sees the cameras Android gives normal apps (main, selfie).
 * - no-arg constructor: Shizuku runs it as the shell user, which holds SYSTEM_CAMERA and can open
 *   the hidden ultrawide and telephoto.
 * Surfaces come from VCam (preview, encoder, JPEG reader); only camera control lives here.
 */
public class CameraCore extends ICameraCore.Stub {
    private static final int SHELL_UID = 2000;
    private static final long WAIT_S = 5;

    private final CameraManager cm;
    private final HandlerThread thread = new HandlerThread("core");
    private final Handler h;

    private volatile CameraDevice device;
    private volatile String deviceId;
    private volatile CameraCaptureSession session;
    private Surface[] outputs;
    private volatile ICameraCallback callback;

    /** Shizuku user service entry point: runs as shell. */
    public CameraCore() {
        this(shellCameraManager());
    }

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
            b.putBoolean("kelvin", contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING));
            b.putIntArray("awbModes", c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES));
            // ULTRA-RES: JPEG sizes that need SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION.
            StreamConfigurationMap maxMap = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
            if (maxMap != null && contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)) {
                Size[] s = maxMap.getOutputSizes(ImageFormat.JPEG);
                if (s != null) b.putIntArray("jpegSizesMaxRes", flatten(s));
            }
            return b;
        } catch (Exception e) {
            return null; // hidden from this process, or no such camera
        }
    }

    @Override
    public synchronized String open(String id, Surface[] outs, Bundle params, ICameraCallback cb) {
        callback = cb;
        closeSession();
        if (device == null || !id.equals(deviceId)) {
            closeDevice();
            String err = openDevice(id);
            if (err != null) return err;
        }
        outputs = outs;
        try {
            List<OutputConfiguration> configs = new ArrayList<>();
            for (Surface s : outs) configs.add(new OutputConfiguration(s));
            int[] maxRes = params.getIntArray("maxResOutputs"); // ULTRA-RES JPEG reader
            if (maxRes != null) for (int k : maxRes) configs.get(k).addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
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
            });
            // Session parameters (fps range above all) let the HAL pick the right sensor mode up front.
            sc.setSessionParameters(request(params, new int[]{0}).build());
            device.createCaptureSession(sc);
            if (!ready.await(WAIT_S, TimeUnit.SECONDS) || result[0] == null) return "session failed";
            session = result[0];
            return null;
        } catch (Exception e) {
            return "session error: " + e.getMessage();
        }
    }

    @Override
    public synchronized String repeat(Bundle params, int[] targets) {
        CameraCaptureSession s = session;
        if (s == null) return "no session";
        try {
            s.setRepeatingRequest(request(params, targets).build(), null, h);
            return null;
        } catch (Exception e) {
            return "request failed: " + e.getMessage();
        }
    }

    @Override
    public synchronized String capture(Bundle params, int[] targets) {
        CameraCaptureSession s = session;
        if (s == null) return "no session";
        try {
            s.capture(request(params, targets).build(), null, h);
            return null;
        } catch (Exception e) {
            return "capture failed: " + e.getMessage();
        }
    }

    @Override
    public synchronized void closeSession() {
        if (session != null) {
            session.close();
            session = null;
        }
        outputs = null;
    }

    @Override
    public synchronized void close() {
        closeSession();
        closeDevice();
    }

    private void closeDevice() {
        if (device != null) {
            device.close();
            device = null;
            deviceId = null;
        }
    }

    @SuppressWarnings("MissingPermission") // caller holds CAMERA (VCam) or is shell (SYSTEM_CAMERA)
    private String openDevice(String id) {
        CountDownLatch opened = new CountDownLatch(1);
        String[] error = new String[1];
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    device = d;
                    deviceId = id;
                    opened.countDown();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (device == d) device = null;
                    error[0] = "camera disconnected";
                    opened.countDown();
                    notifyError("Camera was taken by another app");
                }

                @Override
                public void onError(CameraDevice d, int code) {
                    d.close();
                    if (device == d) device = null;
                    error[0] = "camera error " + code;
                    opened.countDown();
                    notifyError("Camera error " + code);
                }
            }, h);
            if (!opened.await(WAIT_S, TimeUnit.SECONDS)) return "camera open timed out";
            return device != null ? null : error[0];
        } catch (Exception e) {
            return "can't open camera " + id + ": " + e.getMessage();
        }
    }

    private void notifyError(String msg) {
        ICameraCallback cb = callback;
        if (cb == null) return;
        try {
            cb.onError(msg);
        } catch (Exception ignored) {
        }
    }

    private CaptureRequest.Builder request(Bundle p, int[] targets) throws Exception {
        CaptureRequest.Builder b = device.createCaptureRequest(p.getInt("template"));
        for (int t : targets) b.addTarget(outputs[t]);
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        if (p.containsKey("af")) b.set(CaptureRequest.CONTROL_AF_MODE, p.getInt("af"));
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
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, Pro.kelvinGains(p.getInt("kelvin")));
        } else if (p.containsKey("awb")) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, p.getInt("awb"));
        }
        if (p.containsKey("focusDist")) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, p.getFloat("focusDist"));
        }
        return b;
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

    /**
     * A CameraManager that identifies as com.android.shell, for use inside the shell process
     * Shizuku starts. Same approach as scrcpy's camera mirroring.
     */
    private static CameraManager shellCameraManager() {
        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Constructor<?> ctor = atClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object at = ctor.newInstance();
            Field cur = atClass.getDeclaredField("sCurrentActivityThread");
            cur.setAccessible(true);
            cur.set(null, at);
            Context system = (Context) atClass.getDeclaredMethod("getSystemContext").invoke(at);

            Context shell = new ContextWrapper(system) {
                @Override
                public String getPackageName() {
                    return "com.android.shell";
                }

                @Override
                public String getOpPackageName() {
                    return "com.android.shell";
                }

                @Override
                public AttributionSource getAttributionSource() {
                    return new AttributionSource.Builder(SHELL_UID).setPackageName("com.android.shell").build();
                }

                @Override
                public int getDeviceId() {
                    return 0;
                }

                @Override
                public Context getApplicationContext() {
                    return this;
                }
            };

            // CameraManager asks ActivityThread for the current app, so give it one.
            Class<?> bindClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> bindCtor = bindClass.getDeclaredConstructor();
            bindCtor.setAccessible(true);
            Object bind = bindCtor.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = "com.android.shell";
            ai.uid = SHELL_UID;
            Field appInfo = bindClass.getDeclaredField("appInfo");
            appInfo.setAccessible(true);
            appInfo.set(bind, ai);
            Field bound = atClass.getDeclaredField("mBoundApplication");
            bound.setAccessible(true);
            bound.set(at, bind);
            Field initial = atClass.getDeclaredField("mInitialApplication");
            initial.setAccessible(true);
            initial.set(at, android.app.Instrumentation.newApplication(android.app.Application.class, shell));

            Constructor<CameraManager> cmCtor = CameraManager.class.getDeclaredConstructor(Context.class);
            cmCtor.setAccessible(true);
            return cmCtor.newInstance(shell);
        } catch (Exception e) {
            throw new IllegalStateException("shell camera setup failed", e);
        }
    }
}
