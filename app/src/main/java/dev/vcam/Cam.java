package dev.vcam;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Surface;

import java.io.File;
import java.io.FileDescriptor;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * App-side engine: settings, recording, photos and storage. All camera-device work goes through
 * {@link ICameraCore}, either the in-process one or the Shizuku one (which adds the hidden lenses).
 * Everything here runs on one background thread; settings fields are read by the UI.
 *
 * Video keeps one session with the preview and a persistent encoder surface, so starting a
 * recording never rebuilds the session: stabilization and exposure are already settled, which
 * avoids jitter at the start of clips. The frame rate is locked (min = max).
 */
final class Cam {
    interface Listener {
        void onPreviewSize(Size size);
        void onRecording(boolean on);
        void onSaved(Uri uri, String mime);
        void onMessage(String text);
        void onSettingsChanged();
    }

    static final int ULTRA = 0, MAIN = 1, TELE = 2;
    static final float[] LENS_FACTOR = {0.5f, 1f, 3f};
    // shortcut: hidden camera ids on the edge 60 pro (2 = ultrawide, 3 = telephoto, 4 = all back lenses as one
    // camera that hands off by zoom, 30 fps only); probe them per device before reuse.
    private static final String[] HIDDEN_IDS = {"2", null, "3"};
    private static final String COMBINED_ID = "4";

    // Settings: written on the camera thread, read anywhere.
    volatile boolean video = true, front, uhd = true, stab = true, torch, audio;
    volatile int fps = 60, ev, lens = MAIN;
    volatile float zoom = 1f;
    private volatile float zoomTarget = 1f;
    private final java.util.concurrent.atomic.AtomicBoolean zoomQueued = new java.util.concurrent.atomic.AtomicBoolean();
    volatile boolean recording, extraLenses;
    volatile int deviceDeg;
    private volatile Bundle info;
    // Effects (EffectModes): timelapse speed in video (0 = normal), tilt-shift or long exposure in photo.
    volatile int timelapse, longExp; // longExp: 0 = off, LongExposure.AVERAGE or LIGHTEN
    volatile boolean tilt;
    volatile float tiltPos = 0.5f; // tilt-shift band centre, fraction of the preview height (TiltBand)
    private LongExposure lx; // replaces the JPEG reader while long exposure is on
    private boolean exposing;

    private final Context ctx;
    private final ContentResolver cr;
    private final Listener ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler bg;

    private final String backId, frontId;
    private CameraCore local;
    private volatile ICameraCore remote;
    private ICameraCore core;
    private String openId;
    private boolean sessionReady;
    private int sensorDeg;
    private volatile Surface preview;
    private volatile Size surfaceSize;
    private Size previewSize;
    private Surface recorderSurface;
    private MediaRecorder recorder;
    private Uri recUri;
    private ParcelFileDescriptor recPfd;
    private ImageReader jpeg;
    private int[] region;

    private final ICameraCallback.Stub coreCallback = new ICameraCallback.Stub() {
        @Override
        public void onError(String message) {
            msg(message);
        }
    };

    Cam(Context ctx, Listener ui) {
        this.ctx = ctx;
        this.ui = ui;
        this.cr = ctx.getContentResolver();
        String b = "0", f = "1";
        try {
            CameraManager cm = ctx.getSystemService(CameraManager.class);
            for (String id : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing == null) continue;
                if (facing == CameraCharacteristics.LENS_FACING_BACK && b.equals("0")) b = id;
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) f = id;
            }
        } catch (Exception ignored) {
        }
        backId = b;
        frontId = f;
    }

    // ---- lifecycle -------------------------------------------------------------------

    void start() {
        if (thread != null) return;
        thread = new HandlerThread("cam");
        thread.start();
        bg = new Handler(thread.getLooper());
        bg.post(() -> {
            useCore(remote);
            open();
        });
    }

    /** Blocks until the camera is closed and any recording is finalized. */
    void stop() {
        if (thread == null) return;
        bg.post(() -> {
            if (recording) stopRecording();
            closeCamera();
        });
        thread.quitSafely();
        try {
            thread.join();
        } catch (InterruptedException ignored) {
        }
        thread = null;
        bg = null;
    }

    /** Shizuku service connected (or gone, with null): switch cores and reopen. */
    void setRemote(ICameraCore r) {
        remote = r;
        if (r != null) {
            try {
                r.asBinder().linkToDeath(() -> setRemote(null), 0);
            } catch (Exception e) {
                remote = null;
            }
        }
        post(() -> {
            if (recording) stopRecording();
            closeCamera();
            useCore(remote);
            open();
            changed();
        });
    }

    private void useCore(ICameraCore r) {
        if (r != null) {
            core = r;
            extraLenses = info(r, HIDDEN_IDS[ULTRA]) != null && info(r, HIDDEN_IDS[TELE]) != null
                    && info(r, COMBINED_ID) != null;
        } else {
            if (local == null) local = CameraCore.local(ctx);
            core = local;
            extraLenses = false;
        }
        if (!extraLenses) lens = MAIN;
    }

    private static Bundle info(ICameraCore c, String id) {
        try {
            return c.info(id);
        } catch (Exception e) {
            return null;
        }
    }

    void setSurface(Surface s, int w, int h) {
        preview = s;
        surfaceSize = new Size(w, h);
        post(this::maybeCreateSession);
    }

    void clearSurface() {
        preview = null;
        surfaceSize = null;
        post(this::closeSession);
    }

    // ---- settings --------------------------------------------------------------------

    void setVideo(boolean v) {
        setEffects(v, 0, false, 0);
    }

    /** Mode and effect in one step; rebuilds the session only when its outputs change. */
    void setEffects(boolean v, int timelapse, boolean tilt, int longExp) {
        post(() -> {
            if (recording || exposing) return;
            boolean rebuild = video != v || !v && (this.longExp != 0) != (longExp != 0);
            if (video != v) {
                torch = false;
                region = null;
            }
            video = v;
            this.timelapse = timelapse;
            this.tilt = tilt;
            this.longExp = longExp;
            if (rebuild) configure();
            changed();
        });
    }

    void switchCamera() {
        post(() -> {
            if (recording) return;
            front = !front;
            lens = MAIN;
            zoom = 1f;
            torch = false;
            region = null;
            closeCamera();
            open();
            changed();
        });
    }

    /** Switch between ultrawide, main and telephoto at 60 fps (needs Shizuku). Not while recording. */
    void setLens(int l) {
        post(() -> {
            if (recording || front || smooth() || lens == l || (l != MAIN && !extraLenses)) return;
            lens = l;
            zoom = 1f;
            region = null;
            closeCamera();
            open();
            changed();
        });
    }

    void setFormat(boolean uhd, int fps) {
        post(() -> {
            if (recording) return;
            this.uhd = uhd;
            this.fps = fps;
            if (cameraId().equals(openId)) {
                configure();
            } else { // 30 <-> 60 moves between the combined camera and single lenses
                lens = MAIN;
                zoom = 1f;
                region = null;
                closeCamera();
                open();
            }
            changed();
        });
    }

    void setStab(boolean on) {
        post(() -> {
            if (recording) return;
            stab = on;
            repeat();
            changed();
        });
    }

    void setTorch(boolean on) {
        post(() -> {
            Bundle i = info;
            if (i == null || !i.getBoolean("flash")) return;
            torch = on;
            repeat();
            changed();
        });
    }

    /** Coalesced: pinch and pill animations send many values; only the latest reaches the camera. */
    void setZoom(float z) {
        zoomTarget = z;
        if (zoomQueued.getAndSet(true)) return;
        post(() -> {
            zoomQueued.set(false);
            float[] r = zoomRange();
            zoom = Math.max(r[0], Math.min(r[1], zoomTarget));
            repeat();
        });
    }

    void setEv(int e) {
        post(() -> {
            int[] r = evRange();
            ev = Math.max(r[0], Math.min(r[1], e));
            repeat();
        });
    }

    /** nx, ny: tap position as a fraction of the preview view (portrait). */
    void focusAt(float nx, float ny) {
        post(() -> {
            Bundle i = info;
            if (i == null || !sessionReady) return;
            // Portrait preview to sensor coordinates. shortcut: assumes sensor orientation 90 (back)
            // and 270 mirrored (front), true on this phone; generalise before supporting other devices.
            float sx = front ? 1 - ny : ny;
            float sy = 1 - nx;
            // With CONTROL_ZOOM_RATIO the full active array maps to the zoomed field of view.
            int[] a = i.getIntArray("activeArray");
            int half = Math.min(a[0], a[1]) / 12;
            int cx = (int) (sx * a[0]), cy = (int) (sy * a[1]);
            region = new int[]{Math.max(0, cx - half), Math.max(0, cy - half),
                    Math.min(a[0] - 1, cx + half), Math.min(a[1] - 1, cy + half)};
            repeat();
        });
    }

    void shutter() {
        post(() -> {
            if (!video && lx != null) longExposure();
            else if (!video) takePhoto();
            else if (recording) stopRecording();
            else startRecording();
        });
    }

    /** At 30 fps the back camera is the combined one: smooth zoom 0.5x to 50x across all lenses. */
    boolean smooth() {
        return extraLenses && !front && fps <= 30; // the combined camera crashes the HAL at 60 fps (ArcSoft SAT abort)
    }

    /** Multiply the current zoom ratio by this to get zoom relative to the main lens. */
    float zoomFactor() {
        return front || smooth() ? 1f : LENS_FACTOR[lens];
    }

    float[] zoomRange() {
        Bundle i = info;
        float[] r = i == null ? null : i.getFloatArray("zoomRange");
        return r != null ? r : new float[]{1, 1};
    }

    int[] evRange() {
        Bundle i = info;
        int[] r = i == null ? null : i.getIntArray("evRange");
        return r != null ? r : new int[]{0, 0};
    }

    float evStep() {
        Bundle i = info;
        return i == null ? 1 / 3f : i.getFloat("evStep", 1 / 3f);
    }

    // ---- camera thread ---------------------------------------------------------------

    private void post(Runnable r) {
        Handler h = bg;
        if (h != null) h.post(r);
    }

    private void changed() {
        main.post(ui::onSettingsChanged);
    }

    private void msg(String text) {
        main.post(() -> ui.onMessage(text));
    }

    private String cameraId() {
        if (front) return frontId;
        if (smooth()) return COMBINED_ID;
        return lens == MAIN ? backId : HIDDEN_IDS[lens];
    }

    private void open() {
        String id = cameraId();
        Bundle i = info(core, id);
        if (i == null) {
            msg("Camera " + id + " isn't available");
            return;
        }
        info = i;
        openId = id;
        sensorDeg = i.getInt("sensorDeg");
        configure();
        changed();
    }

    private void closeCamera() {
        closeSession();
        try {
            if (core != null) core.close();
        } catch (Exception ignored) {
        }
        openId = null;
    }

    private void closeSession() {
        sessionReady = false;
        try {
            if (core != null) core.closeSession();
        } catch (Exception ignored) {
        }
        if (jpeg != null) {
            jpeg.close();
            jpeg = null;
        }
        if (lx != null) {
            lx.close();
            lx = null;
        }
        exposing = false;
        if (recorderSurface != null) {
            recorderSurface.release();
            recorderSurface = null;
        }
    }

    /** Rebuild the session for the current settings; waits for the preview surface size if needed. */
    private void configure() {
        if (openId == null) return;
        closeSession();
        previewSize = pickPreviewSize();
        Size ps = previewSize;
        main.post(() -> ui.onPreviewSize(ps));
        maybeCreateSession();
    }

    private void maybeCreateSession() {
        if (openId == null || sessionReady || preview == null || previewSize == null) return;
        if (!previewSize.equals(surfaceSize)) return; // UI is still resizing the SurfaceView
        createSession();
    }

    private void createSession() {
        String err;
        try {
            Surface[] outs;
            if (video) {
                recorderSurface = MediaCodec.createPersistentInputSurface();
                // A throwaway recorder gives the persistent surface its size and format before the camera sees it.
                File dummy = new File(ctx.getCacheDir(), "init.mp4");
                newRecorder(false, null, dummy).release();
                dummy.delete();
                outs = new Surface[]{preview, recorderSurface};
            } else if (longExp != 0) {
                lx = new LongExposure(LongExposure.pickSize(info.getIntArray("yuvSizes")));
                outs = new Surface[]{preview, lx.surface()};
            } else {
                Size js = pickJpegSize();
                jpeg = ImageReader.newInstance(js.getWidth(), js.getHeight(), ImageFormat.JPEG, 2);
                jpeg.setOnImageAvailableListener(this::savePhoto, bg);
                outs = new Surface[]{preview, jpeg.getSurface()};
            }
            err = core.open(openId, outs, params(), coreCallback);
        } catch (Exception e) {
            err = e.getMessage();
        }
        if (err != null) {
            fallback(err);
            return;
        }
        sessionReady = true;
        repeat();
    }

    /** Step down 60 fps, then 4K until the session works. */
    private void fallback(String err) {
        if (video && fps == 60) {
            fps = 30;
            msg("60 fps isn't available here, using 30");
        } else if (video && uhd) {
            uhd = false;
            msg("4K isn't available here, using 1080p");
        } else {
            msg("Camera setup failed: " + err);
            return;
        }
        changed();
        configure();
    }

    private Bundle params() {
        Bundle i = info;
        Bundle p = new Bundle();
        p.putInt("template", video ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        int af = video ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        if (has(i.getIntArray("afModes"), af)) p.putInt("af", af);
        if (video) {
            p.putInt("fps", fps);
            p.putBoolean("stab", stab);
        }
        p.putBoolean("ois", i.getBoolean("ois"));
        p.putFloat("zoom", zoom);
        p.putInt("ev", ev);
        p.putBoolean("torch", torch);
        if (region != null) p.putIntArray("region", region);
        return p;
    }

    private void repeat() {
        if (!sessionReady) return;
        try {
            String err = core.repeat(params(), recording || exposing ? new int[]{0, 1} : new int[]{0});
            if (err != null) msg("Preview failed: " + err);
        } catch (Exception e) {
            msg("Preview failed: " + e.getMessage());
        }
    }

    private static boolean has(int[] values, int v) {
        if (values == null) return false;
        for (int x : values) if (x == v) return true;
        return false;
    }

    private Size pickPreviewSize() {
        double target = video ? 16 / 9.0 : 4 / 3.0;
        int[] s = info.getIntArray("previewSizes");
        Size best = null;
        for (int k = 0; k + 1 < s.length; k += 2) {
            int w = s[k], h = s[k + 1];
            if (w > 1920 || h > 1440 || Math.abs((double) w / h - target) > 0.01) continue;
            if (best == null || w * h > best.getWidth() * best.getHeight()) best = new Size(w, h);
        }
        return best != null ? best : new Size(s[0], s[1]);
    }

    /** Largest 4:3 JPEG up to 4096 wide: the binned 12.5 MP mode on the main sensor, like the stock app. */
    private Size pickJpegSize() {
        int[] s = info.getIntArray("jpegSizes");
        Size best = null;
        for (int k = 0; k + 1 < s.length; k += 2) {
            int w = s[k], h = s[k + 1];
            if (w > 4096 || Math.abs((double) w / h - 4 / 3.0) > 0.01) continue;
            if (best == null || w * h > best.getWidth() * best.getHeight()) best = new Size(w, h);
        }
        return best != null ? best : new Size(s[0], s[1]);
    }

    private Size videoSize() {
        return uhd ? new Size(3840, 2160) : new Size(1920, 1080);
    }

    private int bitrate() {
        if (uhd) return fps == 60 ? 100_000_000 : 60_000_000;
        return fps == 60 ? 40_000_000 : 24_000_000;
    }

    private int rotation() {
        return front ? (sensorDeg - deviceDeg + 360) % 360 : (sensorDeg + deviceDeg) % 360;
    }

    private MediaRecorder newRecorder(boolean withAudio, FileDescriptor fd, File file) throws Exception {
        MediaRecorder r = new MediaRecorder(ctx);
        if (timelapse > 0) withAudio = false; // time-lapse clips are silent
        try {
            if (withAudio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            if (fd != null) r.setOutputFile(fd);
            else r.setOutputFile(file);
            Size vs = videoSize();
            r.setVideoSize(vs.getWidth(), vs.getHeight());
            r.setVideoFrameRate(timelapse > 0 ? 30 : fps);
            // Keeps one camera frame every timelapse/30 s; the encoder drops the rest and plays them back at 30.
            if (timelapse > 0) r.setCaptureRate(30.0 / timelapse);
            r.setVideoEncodingBitRate(bitrate());
            r.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC);
            if (withAudio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                r.setAudioChannels(2);
                r.setAudioSamplingRate(48000);
                r.setAudioEncodingBitRate(256_000);
            }
            r.setOrientationHint(rotation());
            r.setInputSurface(recorderSurface);
            r.prepare();
            return r;
        } catch (Exception e) {
            r.release();
            throw e;
        }
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private Uri insertPending(String name, String mime, Uri collection) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        return cr.insert(collection, v);
    }

    private void publish(Uri uri) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, v, null, null);
    }

    private void startRecording() {
        if (!sessionReady || recorderSurface == null) return;
        try {
            recUri = insertPending("VID_" + stamp() + ".mp4", "video/mp4",
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            recPfd = cr.openFileDescriptor(recUri, "rw");
            recorder = newRecorder(audio, recPfd.getFileDescriptor(), null);
            recorder.start();
            recording = true;
            repeat(); // same session, one more target: no reconfiguration, no warm-up
            main.post(() -> ui.onRecording(true));
        } catch (Exception e) {
            if (recorder != null) {
                recorder.release();
                recorder = null;
            }
            closePfd();
            if (recUri != null) cr.delete(recUri, null, null);
            recUri = null;
            recording = false;
            msg("Can't record: " + e.getMessage());
        }
    }

    private void stopRecording() {
        recording = false;
        repeat(); // stop feeding the encoder before stopping it
        boolean ok = true;
        try {
            recorder.stop();
        } catch (RuntimeException e) {
            ok = false; // stop() throws when no frames were written
        }
        recorder.release();
        recorder = null;
        closePfd();
        Uri uri = recUri;
        recUri = null;
        if (ok) {
            publish(uri);
            main.post(() -> ui.onSaved(uri, "video/mp4"));
        } else {
            cr.delete(uri, null, null);
            msg("Clip too short, not saved");
        }
        main.post(() -> ui.onRecording(false));
    }

    private void closePfd() {
        if (recPfd == null) return;
        try {
            recPfd.close();
        } catch (Exception ignored) {
        }
        recPfd = null;
    }

    private void takePhoto() {
        if (!sessionReady || jpeg == null) return;
        Bundle p = params();
        p.putInt("template", CameraDevice.TEMPLATE_STILL_CAPTURE);
        p.putInt("jpegOrientation", rotation());
        try {
            String err = core.capture(p, new int[]{0, 1});
            if (err != null) msg("Photo failed: " + err);
        } catch (Exception e) {
            msg("Photo failed: " + e.getMessage());
        }
    }

    private void savePhoto(ImageReader reader) {
        byte[] bytes;
        try (Image img = reader.acquireNextImage()) {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            bytes = new byte[buf.remaining()];
            buf.get(bytes);
        } catch (Exception e) {
            msg("Photo not saved: " + e.getMessage());
            return;
        }
        // shortcut: the effect runs on the camera thread (about a second at 12.5 MP); move it to a worker if the UI stalls.
        if (tilt) {
            try {
                bytes = TiltShift.apply(bytes, tiltPos, deviceDeg);
            } catch (Exception | OutOfMemoryError e) {
                msg("Tilt-shift failed, saved the plain photo");
            }
        }
        saveJpeg(bytes);
    }

    private void saveJpeg(byte[] bytes) {
        Uri uri = null;
        try {
            uri = insertPending("IMG_" + stamp() + ".jpg", "image/jpeg",
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            try (OutputStream os = cr.openOutputStream(uri)) {
                os.write(bytes);
            }
            publish(uri);
            Uri saved = uri;
            main.post(() -> ui.onSaved(saved, "image/jpeg"));
        } catch (Exception e) {
            if (uri != null) cr.delete(uri, null, null);
            msg("Photo not saved: " + e.getMessage());
        }
    }

    /** Merges LongExposure.MILLIS of frames from the YUV reader, then saves the JPEG. */
    private void longExposure() {
        if (!sessionReady || exposing) return;
        LongExposure l = lx;
        int rot = rotation();
        l.start(longExp == LongExposure.LIGHTEN);
        exposing = true;
        repeat(); // now also feeds the YUV reader
        msg("Hold still");
        bg.postDelayed(() -> {
            if (lx != l) return; // session was rebuilt meanwhile
            exposing = false;
            repeat();
            byte[] jpg = l.finish(rot);
            if (jpg != null) saveJpeg(jpg);
            else msg("No frames captured");
        }, LongExposure.MILLIS);
    }
}
