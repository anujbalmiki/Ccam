package dev.ccam;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Insets;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.util.SizeF;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Panorama mode: opens the main back camera itself (in-process Camera2), grabs a frame every
 * STEP of yaw from the rotation vector sensor while the user pans, then stitches and saves.
 * shortcut: portrait pans only (the activity is locked to portrait), like the stock app.
 */
public class PanoramaActivity extends Activity implements SurfaceHolder.Callback, SensorEventListener {
    private static final double STEP = Math.toRadians(18), SWEEP = Math.toRadians(180);
    private static final double TILT_WARN = Math.toRadians(7), SPEED_WARN = Math.toRadians(45); // rad/s
    private static final int FRAMES = (int) Math.round(SWEEP / STEP) + 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private HandlerThread thread;
    private Handler bg;

    // Camera, touched on bg only (sizes and ids are set once in onCreate).
    private CameraManager cm;
    private String camId;
    private Size previewSize, frameSize;
    private int sensorDeg;
    private double focalPx;
    private volatile Surface surface;
    private CameraDevice device;
    private volatile CameraCaptureSession session; // read on main by start()
    private ImageReader reader;

    private SensorManager sm;
    private Sensor rotation;
    private final float[] rm = new float[9];

    private AspectFrame frame;
    private PanoGuide guide;
    private TextView hint;
    private ImageView shutter, thumb;
    private View busy;

    // Capture state, main thread. want is the request to the bg frame grabber.
    private boolean capturing, stitching, pending;
    private volatile boolean want;
    private volatile double yawNow;
    private double yaw, lastRaw = Double.NaN, pitch, pitch0, startYaw, speed;
    private long lastTs;
    private int dir;
    private final List<int[]> frames = new ArrayList<>();
    private final List<Double> yaws = new ArrayList<>();
    private Uri lastUri;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.panorama);
        getWindow().getInsetsController().hide(WindowInsets.Type.statusBars());
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, in) -> {
            Insets nav = in.getInsets(WindowInsets.Type.navigationBars());
            Insets cut = in.getInsets(WindowInsets.Type.displayCutout());
            v.setPadding(0, cut.top, 0, nav.bottom);
            return in;
        });

        frame = findViewById(R.id.previewFrame);
        guide = findViewById(R.id.guide);
        hint = findViewById(R.id.hint);
        shutter = findViewById(R.id.shutter);
        thumb = findViewById(R.id.thumb);
        busy = findViewById(R.id.busy);
        thumb.setClipToOutline(true);
        SurfaceView preview = findViewById(R.id.preview);

        shutter.setOnClickListener(v -> pressShutter());
        frame.setOnClickListener(v -> pressShutter());
        findViewById(R.id.modePhoto).setOnClickListener(v -> finish());
        thumb.setOnClickListener(v -> openLast());

        sm = getSystemService(SensorManager.class);
        // Game rotation vector: gyro + accelerometer, no magnetometer jumps.
        rotation = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (rotation == null) rotation = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);

        thread = new HandlerThread("pano");
        thread.start();
        bg = new Handler(thread.getLooper());

        if (!pickCamera()) {
            Toast.makeText(this, "No back camera", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        frame.setRatio((float) previewSize.getWidth() / previewSize.getHeight());
        preview.getHolder().setFixedSize(previewSize.getWidth(), previewSize.getHeight());
        preview.getHolder().addCallback(this);
        setHint("Tap the shutter, then pan slowly left or right");
    }

    @Override
    protected void onDestroy() {
        if (thread != null) thread.quitSafely();
        io.shutdown(); // a running stitch still finishes and saves
        super.onDestroy();
    }

    /** First back camera, as Cam does, with 4:3 preview and frame sizes. */
    private boolean pickCamera() {
        try {
            cm = getSystemService(CameraManager.class);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                camId = id;
                previewSize = pick43(map.getOutputSizes(SurfaceHolder.class));
                // shortcut: frames capped at 1440x1080 so ~11 of them fit the default Java heap; keep
                // them in native Bitmaps or tiles before going higher.
                frameSize = pick43(map.getOutputSizes(ImageFormat.YUV_420_888));
                Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                sensorDeg = so == null ? 90 : so;
                float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                SizeF phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                // shortcut: assumes the 4:3 stream covers the whole sensor width (true for 4:3 sensors).
                focalPx = fl != null && fl.length > 0 && phys != null && phys.getWidth() > 0
                        ? fl[0] / phys.getWidth() * frameSize.getWidth()
                        : frameSize.getWidth() / (2 * Math.tan(Math.toRadians(36)));
                return previewSize != null && frameSize != null;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static Size pick43(Size[] sizes) {
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() * 3 != s.getHeight() * 4 || s.getWidth() > 1440) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        return best;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (rotation != null) sm.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        } else {
            bg.post(this::openCamera);
        }
    }

    @Override
    protected void onPause() {
        sm.unregisterListener(this);
        if (capturing) cancel("Panorama stopped");
        bg.post(this::closeCamera);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            bg.post(this::openCamera);
        } else {
            Toast.makeText(this, "Ccam needs camera access", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_CAMERA) {
            if (e.getRepeatCount() == 0) pressShutter();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    // ---- surface ---------------------------------------------------------------------

    @Override
    public void surfaceCreated(SurfaceHolder h) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int fmt, int w, int ht) {
        surface = h.getSurface();
        bg.post(this::openCamera);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        surface = null;
        bg.post(this::closeCamera);
    }

    // ---- camera (bg thread) ----------------------------------------------------------

    private void openCamera() {
        if (device != null || surface == null || isFinishing()
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            cm.openCamera(camId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    device = d;
                    createSession();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (device == d) device = null;
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    if (device == d) device = null;
                    toast("Camera error " + error);
                }
            }, bg);
        } catch (Exception e) {
            toast("Can't open camera: " + e.getMessage());
        }
    }

    private void createSession() {
        Surface s = surface;
        if (device == null || s == null) return;
        reader = ImageReader.newInstance(frameSize.getWidth(), frameSize.getHeight(), ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(this::onFrame, bg);
        List<OutputConfiguration> outs = List.of(new OutputConfiguration(s), new OutputConfiguration(reader.getSurface()));
        try {
            device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, bg::post,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession cs) {
                            session = cs;
                            repeat(false);
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession cs) {
                            toast("Camera setup failed");
                        }
                    }));
        } catch (Exception e) {
            toast("Camera setup failed: " + e.getMessage());
        }
    }

    /** Preview plus frame stream; lock AE and AWB while capturing so frames match in brightness and color. */
    private void repeat(boolean lock) {
        if (session == null || device == null || surface == null) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(surface);
            b.addTarget(reader.getSurface());
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            b.set(CaptureRequest.CONTROL_AE_LOCK, lock);
            b.set(CaptureRequest.CONTROL_AWB_LOCK, lock);
            session.setRepeatingRequest(b.build(), null, bg);
        } catch (Exception e) {
            toast("Camera error: " + e.getMessage());
        }
    }

    private void closeCamera() {
        if (session != null) session.close();
        if (device != null) device.close();
        if (reader != null) reader.close();
        session = null;
        device = null;
        reader = null;
    }

    private void onFrame(ImageReader r) {
        try (Image img = r.acquireLatestImage()) {
            if (img == null || !want) return;
            // shortcut: uses the newest sensor yaw, not the one at the frame's timestamp; align() searches
            // +-96 px around it, enough for a few degrees of lag at a normal pan speed.
            double y = yawNow;
            int[] px = toArgb(img, sensorDeg);
            want = false;
            main.post(() -> addFrame(px, y));
        }
    }

    /** YUV_420_888 to upright ARGB (BT.601 full range), rotated by the sensor orientation. */
    static int[] toArgb(Image img, int deg) {
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane[] p = img.getPlanes();
        byte[] ys = bytes(p[0]), us = bytes(p[1]), vs = bytes(p[2]);
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int cRow = p[1].getRowStride(), cPix = p[1].getPixelStride(); // U and V share strides
        int[] out = new int[w * h];
        for (int r = 0; r < h; r++) {
            for (int c = 0; c < w; c++) {
                int y = ys[r * yRow + c * yPix] & 255;
                int ci = (r >> 1) * cRow + (c >> 1) * cPix;
                int u = (us[ci] & 255) - 128, v = (vs[ci] & 255) - 128;
                int R = clamp(y + ((359 * v) >> 8)), G = clamp(y - ((88 * u + 183 * v) >> 8)), B = clamp(y + ((454 * u) >> 8));
                // shortcut: handles sensor orientation 90 and 270 only, which covers phone back cameras.
                int o = deg == 270 ? (w - 1 - c) * h + r : c * h + (h - 1 - r);
                out[o] = 0xFF000000 | R << 16 | G << 8 | B;
            }
        }
        return out;
    }

    private static byte[] bytes(Image.Plane p) {
        ByteBuffer b = p.getBuffer();
        byte[] a = new byte[b.remaining()];
        b.get(a);
        return a;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    // ---- sensor and capture (main thread) --------------------------------------------

    @Override
    public void onSensorChanged(SensorEvent e) {
        SensorManager.getRotationMatrixFromVector(rm, e.values);
        // Camera looks along device -Z; its direction in world coordinates (Z up).
        double fx = -rm[2], fy = -rm[5], fz = -rm[8];
        double raw = Math.atan2(fx, fy);
        pitch = Math.asin(Math.max(-1, Math.min(1, fz)));
        if (!Double.isNaN(lastRaw)) {
            double d = raw - lastRaw;
            if (d > Math.PI) d -= 2 * Math.PI;
            else if (d < -Math.PI) d += 2 * Math.PI;
            yaw += d; // unwrapped, so a 180 degree sweep never crosses a wrap
            double dt = (e.timestamp - lastTs) * 1e-9;
            if (dt > 0) speed = 0.8 * speed + 0.2 * Math.abs(d) / dt;
        }
        lastRaw = raw;
        lastTs = e.timestamp;
        yawNow = yaw;
        track();
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {
    }

    private void track() {
        double tiltDev = pitch - pitch0;
        boolean tilted = Math.abs(tiltDev) > TILT_WARN, fast = capturing && speed > SPEED_WARN;
        guide.tilt = (float) (tiltDev / (3 * TILT_WARN));
        guide.warn = tilted || fast;
        if (capturing) {
            double d = yaw - startYaw;
            if (dir == 0 && Math.abs(d) > Math.toRadians(4)) dir = d > 0 ? 1 : -1;
            double swept = dir == 0 ? 0 : Math.max(0, dir * d);
            guide.dir = dir;
            guide.progress = (float) (swept / SWEEP);
            int next = frames.size();
            // Grab the next frame once its angle is reached, but not while tilted.
            if (!pending && !tilted && (next == 0 || (dir != 0 && swept >= next * STEP))) {
                pending = true;
                want = true;
            }
            setHint(tilted ? "Hold the phone level" : fast ? "Too fast, slow down"
                    : dir == 0 ? "Pan slowly left or right" : "Keep the arrow on the line");
        }
        guide.invalidate();
    }

    private void addFrame(int[] px, double y) {
        pending = false;
        if (!capturing) return;
        frames.add(px);
        yaws.add(y - startYaw);
        if (frames.size() >= FRAMES) finishCapture();
    }

    private void pressShutter() {
        if (stitching) return;
        if (!capturing) start();
        else if (frames.size() >= 2) finishCapture();
        else cancel("Pan further before stopping");
    }

    private void start() {
        if (session == null) return;
        capturing = true;
        pending = false; // a grab cancelled mid-flight never reported back
        dir = 0;
        startYaw = yaw;
        pitch0 = pitch;
        frames.clear();
        yaws.clear();
        guide.active = true;
        guide.progress = 0;
        shutter.setImageResource(R.drawable.shutter_stop);
        bg.post(() -> repeat(true));
        track();
    }

    private void stopCapture() {
        capturing = false;
        want = false;
        pitch0 = 0;
        guide.active = false;
        guide.invalidate();
        shutter.setImageResource(R.drawable.shutter_photo);
        bg.post(() -> repeat(false));
    }

    private void cancel(String why) {
        stopCapture();
        frames.clear();
        yaws.clear();
        setHint(why);
    }

    private void finishCapture() {
        stopCapture();
        stitching = true;
        busy.setVisibility(View.VISIBLE);
        shutter.setAlpha(0.35f);
        setHint("Stitching panorama");
        int[][] fr = frames.toArray(new int[0][]);
        double[] ya = new double[fr.length];
        for (int i = 0; i < ya.length; i++) ya[i] = yaws.get(i);
        frames.clear();
        yaws.clear();
        int w = frameSize.getHeight(), h = frameSize.getWidth(); // portrait
        double f = focalPx;
        io.execute(() -> {
            Uri uri = null;
            String err = null;
            try {
                uri = save(Stitch.stitch(fr, w, h, ya, f));
            } catch (Throwable t) { // includes OutOfMemoryError: report it, keep the app alive
                err = t.toString();
            }
            Uri saved = uri;
            String error = err;
            main.post(() -> stitched(saved, error));
        });
    }

    private void stitched(Uri uri, String err) {
        stitching = false;
        if (isDestroyed()) return;
        busy.setVisibility(View.GONE);
        shutter.setAlpha(1f);
        if (uri == null) {
            setHint("Panorama failed: " + err);
            return;
        }
        lastUri = uri;
        setHint("Saved to DCIM/Camera");
        io.execute(() -> {
            try {
                Bitmap b = getContentResolver().loadThumbnail(uri, new Size(192, 192), null);
                main.post(() -> thumb.setImageBitmap(b));
            } catch (Exception ignored) {
            }
        });
    }

    private Uri save(Stitch.Pano p) throws Exception {
        Bitmap b = Bitmap.createBitmap(p.px, p.w, p.h, Bitmap.Config.ARGB_8888);
        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                "PANO_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg");
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (uri == null) throw new IllegalStateException("MediaStore insert failed");
        try {
            try (OutputStream os = cr.openOutputStream(uri)) {
                if (!b.compress(Bitmap.CompressFormat.JPEG, 92, os)) throw new IllegalStateException("JPEG encode failed");
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, v, null, null);
            return uri;
        } catch (Exception e) {
            cr.delete(uri, null, null);
            throw e;
        } finally {
            b.recycle();
        }
    }

    private void openLast() {
        if (lastUri == null) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(lastUri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (Exception e) {
            toast("No app to open it");
        }
    }

    private void setHint(String s) {
        if (!s.contentEquals(hint.getText())) hint.setText(s);
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }
}
