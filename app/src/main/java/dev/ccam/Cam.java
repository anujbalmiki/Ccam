package dev.ccam;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.location.Location;
import android.location.LocationManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.File;
import java.io.FileDescriptor;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * App-side engine: settings, recording, photos and storage. All camera-device work goes through the
 * in-process {@link ICameraCore}; the app's allowlisted package name gives it the hidden lenses.
 * Camera work runs on one background thread; settings fields are read by the UI.
 *
 * Usually the camera writes the preview window itself (as in the old VCam). Video sessions also hold
 * a persistent encoder surface: the back lens writes straight into it (GL into a 4K60 encoder
 * managed only about 45 fps), so starting a recording just adds that target to the repeating
 * request (no warm-up jitter). The surface outlives sessions, so lenses can change mid-clip with a
 * short freeze. {@link Gl} draws the window from 1080p streams for night, the lens pair, the inset
 * and the selfie camera, and draws the encoder input for selfie, inset and 1080p lens pair clips and
 * for the selfie segments of a back clip. Up to two cameras run at once ("slots"): a lens pair for smooth zoom at
 * 60 fps, or a camera plus a selfie inset. The frame rate is locked (min = max).
 *
 * Back camera plan (on a device that exposes the hidden lenses; else the main lens only):
 * - 30 fps video and photos: camera 4, which hands off between lenses by zoom.
 * - 60 fps video: one lens by zoom; a lens change reopens (short freeze). With {@link #lensPair}
 *   (smooth zoom, more power): two lenses at once, (main, tele) or (ultra, main); the preview
 *   crossfades to the lens that fits the zoom. A 1080p clip is drawn by GL like the preview (same
 *   crossfade, one segment; a pair change is a short freeze, as in a selfie clip). A 4K clip is
 *   direct and cuts when the encoder moves to the other lens. Camera 4 crashes the HAL at 60 fps,
 *   so 60 fps opens the physical lenses directly instead.
 */
final class Cam {
    interface Listener {
        void onPreviewSize(Size size, boolean gl); // gl: GL draws the window, else the camera writes into it
        void onRecording(boolean on);
        void onSaved(Uri uri, String mime);
        void onMessage(String text);
        void onSettingsChanged();
        void onHint(String text); // null hides it
        void onStreaming(); // a new session is running: live frames follow within moments
    }

    static final int ULTRA = 0, MAIN = 1, TELE = 2;
    // Capture modes; entering one clears the others' state. PRO is an overlay on PHOTO or VIDEO.
    static final int PHOTO = 0, VIDEO = 1, NIGHT = 2, PORTRAIT = 3, TIMELAPSE = 4, TILT = 5, LONG_EXP = 6, SLOWMO = 7;
    static final float[] LENS_FACTOR = {0.5f, 1f, 3f};
    // shortcut: hidden camera ids on the edge 60 pro (2 = ultrawide, 3 = telephoto, 4 = all back lenses as one
    // camera that hands off by zoom, 30 fps only); probe them per device before reuse.
    private static final String[] HIDDEN_IDS = {"2", null, "3"};
    private static final String COMBINED_ID = "4";
    private static final Size FHD = new Size(1920, 1080), UHD = new Size(3840, 2160);
    private static final long SWAP_DELAY_MS = 1000;
    private static final float NEAR = 0.1f; // lens pair: zoom within 10% of a lens change, Gl measures the other lens

    // Settings: written on the camera thread, read anywhere. zoom is relative to the main lens.
    volatile int mode = PHOTO; // the app opens in Photo
    volatile boolean video; // the mode records video
    volatile boolean front, uhd = true, stab = true, torch, audio, pip, ultraRes;
    volatile int flash; // photo flash: 0 off, 1 auto, 2 on
    volatile int fps = 60, ev;
    volatile float zoom = 1f;
    private volatile float zoomTarget = 1f;
    private final AtomicBoolean zoomQueued = new AtomicBoolean();
    // Lens pair change (both cameras reopen: the HAL won't open one while another streams): reopen at a
    // zoom the main lens frames (it is in both pairs), then glide to glideTo once both new lenses reach
    // GL, so the lined-up fade runs instead of a cut to the new zoom. Camera thread.
    private static final long GLIDE_STEP_MS = 16, GLIDE_WAIT_MS = 1500;
    private static final double GLIDE_RATE = 0.2, GLIDE_MAX = Math.log(2) / 18; // log zoom per step: 2x in about 0.3 s at most
    private volatile float glideTo = Float.NaN;
    private long glideAt; // when the new pair was opened; 0 once both stream
    private final Runnable glide = this::glideStep;
    volatile boolean recording, extraLenses;
    volatile int deviceDeg;
    private volatile Bundle info; // slot 0's camera
    final Pro pro = new Pro();
    final NightCapture nightCap; // null if the main camera has no night extension
    // Effect settings, used while their mode is on.
    volatile int timelapse = 10; // TIMELAPSE speed
    volatile int longStyle = LongExposure.LIGHTEN; // LONG_EXP: LIGHTEN (trails) or AVERAGE (water)
    volatile float fNumber = 2.8f; // PORTRAIT blur strength, applied at save time (Portrait)
    volatile int blurStyle = Portrait.ROUND; // PORTRAIT blur shape (Portrait.STYLES)
    volatile float tiltPos = 0.5f; // TILT band centre, fraction of the preview height (TiltBand)
    final SlowMo slowMo = new SlowMo(); // SLOWMO capture rate
    // 60 fps smooth zoom: two back lenses stream at once (about twice the power). Off: one lens by zoom.
    volatile boolean lensPair;
    // 10-bit HLG video, back camera direct path only (GL draws 8-bit). encHdr: the encoder surface and recorders are Main10 HLG.
    volatile boolean hdr;
    private boolean encHdr, hdrFailed;
    private String hdrNote; // last "recording SDR" reason shown
    private LongExposure lx; // replaces the JPEG reader in LONG_EXP
    private volatile boolean exposing;

    private final Context ctx;
    private final ContentResolver cr;
    private final Listener ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler bg;

    private final String backId, frontId;
    private CameraCore local;
    private ICameraCore core;
    private volatile Gl gl;
    private volatile Surface previewSurface; // kept so a restarted GL stage finds the window
    private volatile int winW, winH; // its buffer size
    private volatile boolean glView = true; // GL owns the window; else the camera session writes camWin
    private Surface camWin;
    private boolean glClip; // the clip in progress started as a 1080p selfie or inset clip: GL draws all of it
    private boolean selfieClip; // the clip in progress is a 4K selfie: the camera writes the encoder itself
    private boolean selfie4kFailed; // the selfie camera refused 4K: 1080p through GL until the format changes
    private final Map<String, Bundle> infos = java.util.Collections.synchronizedMap(new HashMap<>()); // read by the UI too
    // Open slots: camera id, zoom factor relative to the main lens, selfie or not, stream size, streaming.
    private String[] ids = {};
    private float[] factor = {};
    private boolean[] isFront = {};
    private boolean[] ready = {};
    private int pipSlot = -1, big; // big: the back lens that holds the encoder surface
    private boolean opened;
    private int sensorDeg;
    private Surface encoder; // persistent encoder input, kept while recording
    private Size encSize;
    private int encSlot = -1, recDeg; // slot whose session has the encoder as output 1; phone rotation at clip start
    private MediaRecorder recorder;
    private Uri recUri;
    private ParcelFileDescriptor recPfd;
    private final ArrayList<Uri> parts = new ArrayList<>(); // finished segments of the clip in progress
    private boolean encDirect; // the encoder surface was made for a camera producer, else for GL
    private ImageReader jpeg;
    private float[] focus; // last tap, as a fraction of the preview
    private int afTriggered; // bit per slot: its session already focused once on the held tap
    private final Runnable swap = this::moveEncoder;

    private final ICameraCallback.Stub coreCallback = new ICameraCallback.Stub() {
        @Override
        public void onError(String message) {
            msg(message);
            post(() -> { // no more frames are coming: save what the clip has
                if (recording) endClip();
            });
        }

        @Override
        public void onRaw(String error) {
            Uri u = pendingRaw;
            pendingRaw = null;
            if (u == null) return;
            if (error == null) publish(u);
            else {
                cr.delete(u, null, null);
                msg(error);
            }
        }

        @Override
        public void onResult(int slot, Bundle r) {
            post(() -> watched(slot, r));
        }
    };

    // ---- Stage and Moment --------------------------------------------------------------
    // Stage (Photo or Video): the tele, centre-spot metering and STAGE_EV for spotlit subjects.
    // Moment (Photo): focal-length pills and snap focus.
    static final float[] SNAPS = {0, 1.5f, 3f, 6f}; // metres, 0 = autofocus
    private static final float STAGE_EV = -0.7f;
    volatile boolean stage, moment;
    volatile float snap;

    void setStage(boolean on) {
        post(() -> {
            if (recording || stage == on) return;
            stage = on && (mode == PHOTO || mode == VIDEO);
            if (stage) {
                moment = false;
                if (!front && extraLenses) setZoom(LENS_FACTOR[TELE]); // the tele, as the stock Stage modes start
            }
            repeat();
            changed();
        });
    }

    void setMoment(boolean on) {
        post(() -> {
            if (recording || moment == on) return;
            moment = on && mode == PHOTO;
            if (moment) stage = false;
            repeat();
            changed();
        });
    }

    void setSnap(float metres) {
        post(() -> {
            snap = metres;
            repeat();
            changed();
        });
    }

    // ---- auto macro ------------------------------------------------------------------
    // When the main lens sits at its closest focus, the ultrawide (which focuses much nearer) takes over,
    // cropped to the same framing; it hands back once the subject is well beyond the main lens's limit.
    static final int MACRO_AUTO = 0, MACRO_ON = 1, MACRO_OFF = 2;
    private static final long MACRO_HOLD_MS = 700, MACRO_LEAVE_MS = 1000;
    volatile int macroMode;
    private volatile boolean macroNear; // auto: the subject is too close for the main lens
    private long nearSince, farSince;

    /** Back camera in Photo or Video at 1x to 3x, with an ultrawide that focuses nearer than the main lens. */
    boolean macroAllowed() {
        Bundle u = info(HIDDEN_IDS[ULTRA]), m = info(backId);
        return extraLenses && !front && (mode == PHOTO || mode == VIDEO) && !pip && !dualLens && !ultraRes && !pro.on
                && zoom >= LENS_FACTOR[MAIN] - 0.01f && zoom < LENS_FACTOR[TELE] - 0.01f
                && u != null && m != null && u.getFloat("nearFocus") > m.getFloat("nearFocus");
    }

    /** The ultrawide stands in for close focus now. */
    boolean macro() {
        return macroAllowed() && (macroMode == MACRO_ON || macroMode == MACRO_AUTO && macroNear);
    }

    void setMacroMode(int m) {
        post(() -> {
            if (recording) {
                msg("Stop recording to change macro");
                changed();
                return;
            }
            boolean was = macro();
            macroMode = m;
            macroNear = false;
            if (opened && macro() != was) reopen();
            changed();
        });
    }

    /** Camera thread: a frame result from a watched slot. */
    private void watched(int s, Bundle r) {
        if (!opened || s >= ids.length) return;
        if (s == 0) {
            seenIso = r.getInt("iso");
            seenExposure = r.getLong("exposureNs");
        }
        if (metering && s == 0) watchFlash(r);
        watchMacro(s, r);
        watchFaces(s, r);
    }

    private void watchMacro(int s, Bundle r) {
        if (macroMode != MACRO_AUTO || !macroAllowed() || recording || s != 0 || !r.containsKey("focusDist")) {
            nearSince = farSince = 0;
            if (!macroAllowed()) macroNear = false;
            return;
        }
        float d = r.getFloat("focusDist");
        float mainNear = info(backId).getFloat("nearFocus");
        long now = android.os.SystemClock.uptimeMillis();
        boolean flip;
        if (!macroNear) { // camera 4 reports the lens in use; the main lens parked at its limit means "too close"
            String lens = r.getString("lens", ids[0]);
            boolean stuck = backId.equals(lens) && d >= mainNear * 0.97f;
            if (!stuck) nearSince = 0;
            else if (nearSince == 0) nearSince = now;
            flip = nearSince != 0 && now - nearSince >= MACRO_HOLD_MS;
        } else { // on the ultrawide: back once the subject is far enough for the main lens to focus with room
            boolean far = d < mainNear * 0.6f;
            if (!far) farSince = 0;
            else if (farSince == 0) farSince = now;
            flip = farSince != 0 && now - farSince >= MACRO_LEAVE_MS;
        }
        if (!flip) return;
        nearSince = farSince = 0;
        macroNear = !macroNear;
        Log.i("Ccam", "auto macro " + (macroNear ? "on" : "off") + " at " + d + " diopters");
        reopen();
        changed();
    }

    // ---- subject tracking (video) ------------------------------------------------------
    // A crop inside the zoomed view (SCALER_CROP_REGION) that pans to the largest face and zooms in until it
    // fills about TRACK_FILL of the frame height. Face boxes and the crop share the zoomed-view coordinates.
    // TRACK_MIN: always a little zoom while a face is tracked, or the crop has no room to pan.
    private static final float TRACK_FILL = 0.3f, TRACK_MIN = 1.25f, TRACK_MAX = 2.5f, TRACK_DEAD = 0.04f;
    private static final long TRACK_STEP_MS = 33, TRACK_LOST_MS = 2000;
    volatile boolean track;
    private float goalX = 0.5f, goalY = 0.5f, goalZ = 1f, curX = 0.5f, curY = 0.5f, curZ = 1f; // fractions of the view; extra zoom
    private long faceAt;
    private boolean tickPosted;
    private final Runnable trackTick = this::trackStep;

    /** Plain video on one camera that can report faces. */
    private boolean trackAllowed() {
        Bundle i = opened && ids.length == 1 ? info(ids[0]) : null;
        return track && mode == VIDEO && !dualLens && i != null && i.getInt("faceMode") != 0;
    }

    void setTrack(boolean on) {
        post(() -> {
            track = on;
            goalX = goalY = curX = curY = 0.5f;
            goalZ = curZ = 1f;
            if (opened) repeat();
            startTrackTick();
            changed();
        });
    }

    private void startTrackTick() {
        if (track && !tickPosted && bg != null) {
            tickPosted = true;
            bg.postDelayed(trackTick, TRACK_STEP_MS);
        }
    }

    private void watchFaces(int s, Bundle r) {
        if (s != 0 || !trackAllowed()) return;
        int[] f = r.getIntArray("faces");
        int[] a = info(ids[0]).getIntArray("activeArray");
        int best = -1;
        long area = 0;
        for (int k = 0; f != null && k + 3 < f.length; k += 4) {
            long q = (long) (f[k + 2] - f[k]) * (f[k + 3] - f[k + 1]);
            if (q > area) {
                area = q;
                best = k;
            }
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (best < 0) {
            if (now - faceAt > TRACK_LOST_MS) { // lost: ease back to the whole view
                goalX = goalY = 0.5f;
                goalZ = 1f;
            }
            return;
        }
        faceAt = now;
        float x = (f[best] + f[best + 2]) / 2f / a[0], y = (f[best + 1] + f[best + 3]) / 2f / a[1];
        // The 16:9 frame spans the array's width and 9/16 of it. Held upright, the frame's height is that width
        // (sensor x runs top to bottom); held sideways, it's the 9/16. The face's larger side against it.
        float frameH = deviceDeg % 180 == 0 ? a[0] : a[0] * 9 / 16f;
        float size = Math.max(f[best + 2] - f[best], f[best + 3] - f[best + 1]) / frameH;
        float z = Math.max(TRACK_MIN, Math.min(TRACK_MAX, TRACK_FILL / Math.max(size, 0.01f)));
        if (Math.abs(x - goalX) > TRACK_DEAD || Math.abs(y - goalY) > TRACK_DEAD) { // small moves don't pan
            goalX = x;
            goalY = y;
        }
        if (Math.abs(z / goalZ - 1) > 0.12f) goalZ = z;
    }

    /** 30 times a second: ease the crop toward the goal and send it if it moved. */
    private void trackStep() {
        tickPosted = false;
        if (!track) return;
        if (!trackAllowed()) {
            goalX = goalY = curX = curY = 0.5f;
            goalZ = curZ = 1f;
        } else {
            float x = curX + (goalX - curX) * 0.08f, y = curY + (goalY - curY) * 0.08f, z = curZ + (goalZ - curZ) * 0.05f;
            boolean moved = Math.abs(x - curX) > 0.0005f || Math.abs(y - curY) > 0.0005f || Math.abs(z - curZ) > 0.0005f;
            curX = x;
            curY = y;
            curZ = z;
            if (moved) repeat();
        }
        startTrackTick();
    }

    /** The tracking crop in active-array pixels, or null for the whole view. */
    private int[] trackCrop(Bundle i) {
        if (curZ < 1.001f && Math.abs(curX - 0.5f) < 0.001f && Math.abs(curY - 0.5f) < 0.001f) return null;
        int[] a = i.getIntArray("activeArray");
        float w = a[0] / curZ, h = a[1] / curZ;
        float x = Math.max(0, Math.min(a[0] - w, curX * a[0] - w / 2)), y = Math.max(0, Math.min(a[1] - h, curY * a[1] - h / 2));
        return new int[]{Math.round(x), Math.round(y), Math.round(x + w), Math.round(y + h)};
    }

    // ---- ultrawide and tele together ----------------------------------------------------
    // Both lenses record at once, each straight into its own encoder: slot 0 (ultrawide) uses the usual
    // encoder and recorder, slot 1 (tele, the preview's inset) these. No camera or zoom changes mid-clip.
    volatile boolean dualLens;
    private Surface encoder2;
    private Size enc2Size;
    private MediaRecorder recorder2;
    private Uri rec2Uri;
    private ParcelFileDescriptor rec2Pfd;

    void setDualLens(boolean on) {
        post(() -> {
            if (dualLens == on) return;
            if (recording) {
                msg("Stop recording to change wide and tele");
                changed();
                return;
            }
            if (on && (!extraLenses || mode != VIDEO)) {
                msg("Wide and tele together needs the back lenses in Video");
                changed();
                return;
            }
            dualLens = on;
            if (on) {
                pip = false;
                front = false;
            }
            zoom = on ? LENS_FACTOR[ULTRA] : 1f; // each lens at its own 1x
            focus = null;
            reopen();
            changed();
        });
    }

    private void releaseEncoder2() {
        if (encoder2 == null) return;
        encoder2.release();
        encoder2 = null;
    }

    /** The tele's recorder on encoder2; sound if possible, silent if a second microphone user is refused. */
    private void startSecond() {
        try {
            rec2Uri = insertPending("VID_" + stamp() + "_TELE.mp4", "video/mp4",
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            rec2Pfd = cr.openFileDescriptor(rec2Uri, "rw");
            try {
                recorder2 = newRecorder(audio, rec2Pfd.getFileDescriptor(), recDeg, encoder2);
                recorder2.start();
            } catch (Exception e) {
                if (recorder2 != null) recorder2.release();
                Log.i("Ccam", "tele recorder with sound failed, silent: " + e);
                recorder2 = newRecorder(false, rec2Pfd.getFileDescriptor(), recDeg, encoder2);
                recorder2.start();
            }
        } catch (Exception e) {
            if (recorder2 != null) recorder2.release();
            recorder2 = null;
            closePfd2();
            if (rec2Uri != null) cr.delete(rec2Uri, null, null);
            rec2Uri = null;
            msg("Tele clip failed: " + e.getMessage());
        }
    }

    /** Stops and keeps the tele clip (its feed already stopped). */
    private void finishSecond() {
        if (recorder2 == null) return;
        boolean ok = true;
        try {
            recorder2.stop();
        } catch (RuntimeException e) {
            ok = false;
        }
        recorder2.release();
        recorder2 = null;
        closePfd2();
        Uri u = rec2Uri;
        rec2Uri = null;
        if (!ok && !playable(u)) cr.delete(u, null, null);
        else if (windFilter()) {
            Location l = location;
            Portrait.EXEC.execute(() -> saveFiltered(u, l));
        } else publish(u);
    }

    private void closePfd2() {
        if (rec2Pfd == null) return;
        try {
            rec2Pfd.close();
        } catch (Exception ignored) {
        }
        rec2Pfd = null;
    }

    // PRO photo RAW: a DNG next to each JPEG, written by the core into a MediaStore file opened here.
    volatile boolean raw;

    // Video extras. flat: the log-shaped tone curve (not with HDR, which has its own). wind: high-pass the
    // audio when the clip stops (WindFilter). micType: AudioDeviceInfo type to record from, 0 = Android's choice.
    volatile boolean flat, wind;
    volatile int micType;
    private AudioDeviceInfo commDevice; // a Bluetooth mic routed for the clip

    void setFlat(boolean on) {
        post(() -> {
            flat = on;
            if (opened) repeat();
            changed();
        });
    }

    /** Peak input level since the last call, 0..32767; 0 when not recording sound. */
    int audioLevel() {
        MediaRecorder r = recorder;
        try {
            return r == null ? 0 : r.getMaxAmplitude();
        } catch (Exception e) { // between segments or released
            return 0;
        }
    }

    static final int[] MIC_TYPES = {AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET};
    static final String[] MIC_NAMES = {"PHONE", "WIRED", "USB", "USB", "BT", "BT"};

    /** The connected input of a MIC_TYPES type, or null. */
    AudioDeviceInfo micDevice(int type) {
        for (AudioDeviceInfo d : ctx.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (d.getType() == type) return d;
        }
        return null;
    }
    private boolean rawStreaming; // the photo session has the RAW stream
    private volatile Uri pendingRaw; // the DNG being written

    /** RAW on, PRO photo, and a camera that lists RAW; not with 50M (max-res requests take only max-res streams). */
    private boolean rawStream() {
        return raw && rawAvailable() && !ultraMaxRes();
    }

    boolean rawAvailable() {
        Bundle i = info;
        return pro.on && mode == PHOTO && !front && i != null && i.getBoolean("raw");
    }

    void setRaw(boolean on) {
        post(() -> {
            raw = on;
            if (opened && rawStream() != rawStreaming) configure();
            changed();
        });
    }

    // Quiet camera sounds: the system's own sound files through Ccam's SoundPool at a fraction of the
    // system volume, so the shooter hears them and the room doesn't (MediaActionSound plays at full level).
    // shortcut: never released, a tiny SoundPool for the app's lifetime; release it if Cam ever gets a destroy().
    volatile float soundVolume = 0.25f; // Settings: off, low, medium (this) or high
    private final SoundPool sounds = new SoundPool.Builder().setMaxStreams(2).setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
    private final int clickSound = loadSound("camera_click"), startSound = loadSound("VideoRecord"), stopSound = loadSound("VideoStop");

    private int loadSound(String name) {
        for (String dir : new String[]{"/product/media/audio/ui/", "/system/media/audio/ui/"}) {
            if (new java.io.File(dir + name + ".ogg").canRead()) return sounds.load(dir + name + ".ogg", 1);
        }
        return 0; // no sound file on this phone: stay silent
    }

    private void playSound(int id) {
        if (id != 0) sounds.play(id, soundVolume, soundVolume, 1, 0, 1f);
    }

    Cam(Context ctx, Listener ui) {
        this.ctx = ctx;
        this.ui = ui;
        this.cr = ctx.getContentResolver();
        // First back and first front camera. Since the allowlisted package also lists the hidden lenses
        // (2 ultrawide, 3 tele, 4 combined), take the first of each facing, not "any after 0".
        String b = null, f = null;
        try {
            CameraManager cm = ctx.getSystemService(CameraManager.class);
            for (String id : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing == null) continue;
                if (facing == CameraCharacteristics.LENS_FACING_BACK && b == null) b = id;
                if (facing == CameraCharacteristics.LENS_FACING_FRONT && f == null) f = id;
            }
        } catch (Exception ignored) {
        }
        backId = b != null ? b : "0";
        frontId = f != null ? f : "1";
        nightCap = NightCapture.create(ctx, backId, this);
    }

    // ---- lifecycle -------------------------------------------------------------------

    void start() {
        if (thread != null) return;
        gl = new Gl();
        if (previewSurface != null && glView) gl.setPreview(previewSurface);
        thread = new HandlerThread("cam");
        thread.start();
        bg = new Handler(thread.getLooper());
        bg.post(() -> {
            hdrNote = null; // after a pause the toast says again why a clip is SDR
            useCore();
            open();
            startTrackTick();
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
        gl.release();
        gl = null;
    }

    // Location tags: the latest fix, or null when tagging is off or there is no fix yet.
    private volatile Location location;
    private volatile boolean geotag;

    /**
     * Location tags on or off. On (and allowed): the last known fix at once, a fresh one when it lands.
     * shortcut: one fix per resume or wake; listen for updates if shots taken on the move get stale spots.
     */
    void locate(boolean on) {
        location = null;
        geotag = on && ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                == android.content.pm.PackageManager.PERMISSION_GRANTED; // fine access comes with coarse
        if (!geotag) return;
        LocationManager lm = ctx.getSystemService(LocationManager.class);
        try {
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (location == null || l.getTime() > location.getTime())) location = l;
            }
            String p = lm.hasProvider(LocationManager.FUSED_PROVIDER) ? LocationManager.FUSED_PROVIDER : LocationManager.GPS_PROVIDER;
            lm.getCurrentLocation(p, null, ctx.getMainExecutor(), l -> {
                if (l != null && geotag) location = l;
            });
        } catch (Exception e) { // permission revoked meanwhile, or the provider is gone: no tags
            Log.i("Ccam", "No location: " + e);
        }
    }

    /** A capture that must not be cut by the idle pause: long exposure or a night shot. */
    boolean busy() {
        return exposing || bursting || (nightCap != null && nightCap.busy);
    }

    /** One in-process core. The allowlisted package name opens the hidden lenses here; extraLenses is set
     *  only when the device actually exposes ultrawide, tele and the combined camera. */
    private void useCore() {
        infos.clear();
        if (local == null) local = CameraCore.local(ctx);
        core = local;
        extraLenses = info(HIDDEN_IDS[ULTRA]) != null && info(HIDDEN_IDS[TELE]) != null && info(COMBINED_ID) != null;
        info(backId); // the 50M chip asks about the main camera even while photos use the combined one
    }

    private Bundle info(String id) {
        if (id == null) return null;
        if (infos.containsKey(id)) return infos.get(id);
        Bundle b;
        try {
            b = core.info(id);
        } catch (Exception e) {
            b = null;
        }
        infos.put(id, b);
        return b;
    }

    /** The preview window, from surfaceChanged. Never blocks: GL may be waiting on this resizing window (the mode-switch hang). */
    void setSurface(Surface s, int w, int h) {
        winW = w;
        winH = h;
        previewSurface = s;
        post(this::windowReady);
    }

    /** From surfaceDestroyed; blocks until GL lets go of the window. */
    void clearSurface() {
        previewSurface = null;
        post(() -> camWin = null); // the holder reuses its Surface object: a recreated window still needs a new session
        Gl g = gl;
        if (g != null) g.setPreview(null);
    }

    /** Camera thread: hand a new or resized window to its owner. */
    private void windowReady() {
        if (glView) gl.setPreview(previewSurface);
        else if (opened && mode != NIGHT && previewSurface != camWin) configure(); // configure waits for the camera's size
    }

    /**
     * Who draws the window. GL: night, the lens pair, the inset and the selfie camera. Otherwise the camera
     * writes straight into it (the old VCam pipeline): a GL SurfaceTexture preview next to the 4K60
     * encoder crashed the MediaTek HAL (P2G checkBuffer) about a second into each clip.
     */
    private boolean glPreview(Plan p) {
        return mode == NIGHT || p.ids.length == 2 || video && (front ? !selfieDirect() : recording && (glClip || selfieClip));
    }

    /** One owner at a time: a camera must have let go of the window before this gives it to GL. */
    private void setGlView(boolean on) {
        glView = on;
        camWin = null;
        gl.setPreview(on ? previewSurface : null); // blocks until EGL lets go
    }

    // ---- settings --------------------------------------------------------------------

    /** Enter a capture mode; clears the state of the others. Not while recording. */
    void setMode(int m) {
        post(() -> {
            if (recording || exposing || mode == m || (m == NIGHT && nightCap == null)) return;
            mode = m;
            video = m == VIDEO || m == TIMELAPSE || m == SLOWMO;
            if (m != VIDEO) dualLens = false;
            macroNear = false;
            stage = moment = false;
            if (!video || m == SLOWMO) pip = false;
            if (m == NIGHT || m == SLOWMO) front = false;
            if (m != PHOTO && m != VIDEO) pro.on = false; // PRO overlays PHOTO or VIDEO only
            if (m != PHOTO) ultraRes = false;
            torch = false;
            zoom = portraitZoom();
            focus = null;
            locked = false;
            pro.reset();
            reopen();
            changed();
        });
    }

    /**
     * Front/back, also mid-clip (a short freeze). A clip started on the selfie camera or with the inset
     * stays GL-drawn. A back clip changes the encoder's producer (camera or GL), which the codec does
     * not survive mid-stream, so each switch ends a segment and the next one gets a fresh encoder
     * surface and recorder (configure); stopping joins them (Mp4Join).
     */
    void switchCamera() {
        post(() -> {
            if (mode == NIGHT) return;
            if (dualLens) { // the selfie camera leaves wide and tele
                if (recording) {
                    msg("Stop recording to change wide and tele");
                    changed();
                    return;
                }
                dualLens = false;
            }
            if (mode == SLOWMO) { // the selfie camera has no slow motion modes
                msg(SlowMo.MAIN_ONLY);
                changed();
                return;
            }
            if (recording && !glClip) {
                // shortcut: a segment may hold no frame at time-lapse rates; allow once tested.
                // shortcut: an HDR clip refuses the selfie camera (GL records 8-bit SDR, which can't join a
                // Main10 clip); end the HDR clip and go on in SDR if users want to switch mid-clip.
                if (mode == TIMELAPSE || encHdr) {
                    msg(encHdr ? "Stop the HDR clip to switch cameras" : "Stop the time-lapse to switch cameras");
                    changed();
                    return;
                }
                detachEncoder(); // the back camera stops feeding the segment
                gl.setEncoder(null, 0); // or GL, on a selfie segment
                finishSegment();
            }
            front = !front;
            pro.reset();
            zoom = portraitZoom();
            torch = false;
            focus = null;
            locked = false;
            reopen();
            changed();
        });
    }

    /**
     * Reaction video: the other-facing camera as an inset. Video only; while recording only in a clip that started GL-drawn.
     * shortcut: a back clip refuses the inset mid-clip; route it through GL like selfie segments if users ask.
     */
    void setPip(boolean on) {
        post(() -> {
            if (!video || pip == on) return;
            if (recording && !glClip) {
                msg("Stop recording to change dual video");
                changed();
                return;
            }
            pip = on;
            if (on && dualLens) {
                dualLens = false;
                zoom = 1f;
            }
            reopen();
            changed();
        });
    }

    void setFormat(boolean uhd, int fps) {
        post(() -> {
            if (recording) return;
            this.uhd = uhd;
            this.fps = fps;
            hdrFailed = false; // HDR may work at the new format
            selfie4kFailed = false;
            pro.reset();
            reopen();
            changed();
            noteEis();
        });
    }

    void setStab(boolean on) {
        post(() -> {
            if (recording) return;
            stab = on;
            repeat();
            changed();
            noteEis();
        });
    }

    void setTorch(boolean on) {
        post(() -> {
            if (flashSlot() < 0) return;
            torch = on;
            repeat();
            changed();
        });
    }

    /** PORTRAIT frames the back camera at 2x, like the stock app. */
    private float portraitZoom() {
        return mode == PORTRAIT && !front ? 2f : 1f;
    }

    void setTimelapse(int speed) {
        post(() -> {
            if (recording) return;
            timelapse = speed;
            changed();
        });
    }

    /** SLOWMO capture rate, 120 or 240; a rate the camera doesn't list falls back to normal video (open). */
    void setSlowFps(int f) {
        post(() -> {
            if (recording || slowMo.fps == f) return;
            slowMo.fps = f;
            if (mode == SLOWMO) reopen();
            changed();
        });
    }

    /** The main camera's {width, height, fps, batch} slow motion mode at the chosen rate, or null. */
    private int[] slow() {
        Bundle i = info(backId);
        return SlowMo.pick(i == null ? null : i.getIntArray("smvrModes"), slowMo.fps);
    }

    private Size slowSize() {
        int[] m = slow();
        return m == null ? FHD : new Size(m[0], m[1]);
    }

    void setLongStyle(int style) {
        post(() -> {
            if (exposing) return;
            longStyle = style;
            changed();
        });
    }

    void setUltraRes(boolean on) {
        post(() -> {
            if (mode != PHOTO || ultraRes == on) return;
            ultraRes = on;
            reopen();
            changed();
        });
    }

    /** PRO values changed in {@link #pro}. */
    void updatePro() {
        post(() -> {
            if (opened && rawStream() != rawStreaming) configure(); // PRO on or off adds or drops the RAW stream
            else repeat();
        });
    }

    Bundle info() {
        return info;
    }

    /** Smooth lens zoom at 60 fps on or off; reopens only if that changes the open cameras. */
    void setLensPair(boolean on) {
        lensPair = on;
        post(() -> {
            if (opened && mode != NIGHT && !Arrays.equals(plan().ids, ids)) {
                reopen();
                changed();
            }
        });
    }

    /** HDR video on or off; rebuilds the video session. */
    void setHdr(boolean on) {
        hdr = on;
        post(() -> {
            hdrFailed = false;
            hdrNote = null;
            if (opened && video && !recording) {
                reopen();
                changed();
            }
        });
    }

    /** Coalesced: pinch and pill animations send many values; only the latest reaches the camera. */
    void setZoom(float z) {
        zoomTarget = z;
        if (zoomQueued.getAndSet(true)) return;
        post(() -> {
            zoomQueued.set(false);
            if (mode == NIGHT || dualLens) return; // shortcut: the night extension runs at 1x; wide and tele stay at their own 1x
            float[] r = zoomRange();
            float to = Math.max(r[0], Math.min(r[1], zoomTarget));
            if (!Float.isNaN(glideTo)) {
                glideTo = to;
                if (Arrays.equals(plan().ids, ids)) return; // same pair: the glide heads there
                stopGlide(); // another pair again: from where the glide got to
            }
            float was = zoom;
            zoom = to;
            if (opened && !Arrays.equals(plan().ids, ids)) { // another lens pair or lens: short freeze
                if (pairOpen() && plan().ids.length == 2 && plan().pip < 0) {
                    glideTo = to; // plan() picks the pair by the goal
                    zoom = Math.max(LENS_FACTOR[MAIN], Math.min(LENS_FACTOR[TELE] - 0.02f, was));
                }
                reopen();
                changed();
                if (!Float.isNaN(glideTo)) {
                    if (opened) bg.postDelayed(glide, GLIDE_STEP_MS);
                    else {
                        zoom = glideTo;
                        glideTo = Float.NaN;
                    }
                }
                return;
            }
            pickVisible(true);
            repeat();
            scheduleSwap();
        });
    }

    /** The zoom asked for: the glide's goal during a lens pair change, else the zoom. */
    float zoomGoal() {
        float g = glideTo;
        return Float.isNaN(g) ? zoom : g;
    }

    private boolean pairOpen() {
        return opened && ids.length == 2 && pipSlot < 0 && !isFront[0] && !isFront[1];
    }

    private void glideStep() {
        if (Float.isNaN(glideTo)) return;
        if (!pairOpen() || gl == null) {
            zoom = glideTo;
            glideTo = Float.NaN;
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (glideAt != 0) { // the fade and the lined-up handoff need a frame of each new lens
            if (!gl.framed(2) && now - glideAt < GLIDE_WAIT_MS) {
                bg.postDelayed(glide, GLIDE_STEP_MS);
                return;
            }
            glideAt = 0;
        }
        double d = Math.log(glideTo / zoom);
        boolean done = Math.abs(d) < 0.005;
        zoom = done ? glideTo : (float) (zoom * Math.exp(Math.max(-GLIDE_MAX, Math.min(GLIDE_MAX, d * GLIDE_RATE))));
        if (done) glideTo = Float.NaN;
        pickVisible(true);
        repeat();
        scheduleSwap();
        if (!done) bg.postDelayed(glide, GLIDE_STEP_MS);
    }

    private void stopGlide() {
        if (bg != null) bg.removeCallbacks(glide);
        glideTo = Float.NaN;
    }

    void setEv(int e) {
        post(() -> {
            int[] r = evRange();
            ev = Math.max(r[0], Math.min(r[1], e));
            repeat();
        });
    }

    volatile boolean locked; // AE, AWB and focus held (tap, then hold on the preview)

    void setLock(boolean on) {
        post(() -> {
            if (locked == on) return;
            locked = on;
            if (opened) repeat();
        });
    }

        /** nx, ny: tap position as a fraction of the preview view (portrait). */
    void focusAt(float nx, float ny) {
        post(() -> {
            if (!opened) return;
            focus = new float[]{nx, ny};
            afTriggered = 0;
            repeat();
        });
    }

    volatile boolean zsl = true;
    private volatile long pressNs; // the shutter press, REALTIME clock (the camera's timestamps): ZSL asks for that frame

    void shutter() {
        pressNs = android.os.SystemClock.elapsedRealtimeNanos();
        post(() -> {
            if (mode == LONG_EXP) longExposure();
            else if (!video) takePhoto();
            else if (recording) endClip();
            else startRecording();
        });
    }

    private void endClip() {
        stopRecording();
        // A clip that ended on the other camera: back to that camera's window owner and encoder size.
        if (opened && (glPreview(plan()) != glView || !clipSize().equals(encSize))) reopen();
    }

    // ---- storage while recording -------------------------------------------------------
    private static final long SPACE_STOP = 300L << 20, SPACE_WARN = 1500L << 20; // bytes free: end the clip, warn once
    private static final long SPACE_STEP_MS = 2000; // 4K60 writes about 25 MB in this time
    private static final long MUXER_MAX = 4000L << 20; // MediaMuxer output has 32-bit offsets: nothing near 4 GB is rewritten
    private boolean spaceWarned;
    private final Runnable spaceTick = this::spaceStep;

    private static long freeBytes() {
        return new android.os.StatFs(android.os.Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
    }

    private void spaceStep() {
        if (!recording) return;
        long free = freeBytes();
        if (free < SPACE_STOP) {
            msg("Storage full, clip saved");
            endClip();
            return;
        }
        if (free < SPACE_WARN && !spaceWarned) {
            spaceWarned = true;
            long s = (free - SPACE_STOP) * 8 / (bitrate() * (recorder2 != null ? 2L : 1L));
            msg("Storage low: about " + (s < 60 ? s + " s" : s / 60 + " min") + " of recording left");
        }
        bg.postDelayed(spaceTick, SPACE_STEP_MS);
    }

    /** Camera thread: a recorder stopped by itself (error or size limit). Keeps what it wrote. */
    private void recorderStopped(MediaRecorder r, String why) {
        if (!recording || r != recorder && r != recorder2) return;
        msg(why);
        endClip();
    }

    /** A clip whose recorder threw at stop() is kept if it still plays. */
    private boolean playable(Uri u) {
        android.media.MediaExtractor x = new android.media.MediaExtractor();
        try {
            x.setDataSource(ctx, u, null);
            for (int i = 0; i < x.getTrackCount(); i++) {
                String mime = x.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                x.selectTrack(i);
                return x.getSampleSize() > 0;
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            x.release();
        }
    }

    private long size(Uri u) {
        try (ParcelFileDescriptor f = cr.openFileDescriptor(u, "r")) {
            return f.getStatSize();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Zoom range relative to the main lens. */
    float[] zoomRange() {
        if (front || !extraLenses || mode == SLOWMO) return range(front ? frontId : backId);
        if (combined()) return range(COMBINED_ID);
        return new float[]{LENS_FACTOR[ULTRA], LENS_FACTOR[TELE] * range(HIDDEN_IDS[TELE])[1]};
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

    void hint(String text) {
        main.post(() -> ui.onHint(text));
    }

    private String lastMsg;
    private long lastMsgAt;

    void msg(String text) {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (this) { // a dying camera service repeats its error many times a second
            if (text.equals(lastMsg) && now - lastMsgAt < 3000) return;
            lastMsg = text;
            lastMsgAt = now;
        }
        android.util.Log.i("Ccam", text); // the user sees a toast; tests read the log
        main.post(() -> ui.onMessage(text));
    }

    private float[] range(String id) {
        Bundle i = info(id);
        float[] r = i == null ? null : i.getFloatArray("zoomRange");
        return r != null ? r : new float[]{1, 1};
    }

    private String lensId(int l) {
        return l == MAIN ? backId : HIDDEN_IDS[l];
    }

    /** Lens with the largest zoom factor at or below the zoom. */
    private static int lensFor(float z) {
        return z >= LENS_FACTOR[TELE] - 0.01f ? TELE : z >= LENS_FACTOR[MAIN] - 0.01f ? MAIN : ULTRA;
    }

    /** Which cameras the current settings need, slot 0 first. */
    private static final class Plan {
        final String[] ids;
        final float[] factor;
        final boolean[] front;
        final int pip;

        Plan(String[] ids, float[] factor, boolean[] front, int pip) {
            this.ids = ids;
            this.factor = factor;
            this.front = front;
            this.pip = pip;
        }
    }

    /** Camera 4 serves photos and 30 fps video, but not an HDR clip if it lacks HLG (then one lens by zoom). */
    private boolean combined() {
        return !video || fps <= 30 && !(hdr && !hlg(COMBINED_ID));
    }

    private boolean hlg(String id) {
        Bundle i = info(id);
        return i != null && i.getBoolean("hlg");
    }

    private Plan plan() {
        if (mode == SLOWMO) return new Plan(new String[]{backId}, new float[]{1}, new boolean[]{false}, -1); // other lenses: digital zoom
        boolean inset = pip && video;
        if (front) {
            return inset ? new Plan(new String[]{frontId, backId}, new float[]{1, 1}, new boolean[]{true, false}, 1)
                    : new Plan(new String[]{frontId}, new float[]{1}, new boolean[]{true}, -1);
        }
        if (dualLens && extraLenses && video) { // ultrawide full screen, tele as the inset, each its own clip
            return new Plan(new String[]{HIDDEN_IDS[ULTRA], HIDDEN_IDS[TELE]}, new float[]{LENS_FACTOR[ULTRA], LENS_FACTOR[TELE]}, new boolean[2], 1);
        }
        if (macro()) return new Plan(new String[]{HIDDEN_IDS[ULTRA]}, new float[]{LENS_FACTOR[ULTRA]}, new boolean[]{false}, -1);
        String back = backId;
        float f = 1;
        // ULTRA-RES takes the lens's own camera (one lens by zoom, below), not camera 4. At 3x and up that is
        // the tele's native 10 MP: its HAL lists no ULTRA_HIGH_RESOLUTION_SENSOR and no max-res map, and
        // its largest JPEG is 3648x2736 (the full 3648x2736 active array), which pickJpegSize picks. Camera
        // 4's 4096x3072 at 3x is that sensor upscaled or a main crop, so more pixels, no more detail.
        boolean ultra = ultraRes && mode == PHOTO && ultraSize(zoom) != null; // below 3x without a full-res main: camera 4 as usual
        if (extraLenses && combined() && !ultra) {
            back = COMBINED_ID;
        } else if (extraLenses && !inset && lensPair && video) { // the pair is for 60 fps video; an ULTRA-RES photo takes one lens
            // 60 fps lens pair. Changing pair reopens both cameras, so keep the open pair while the
            // zoom stays in its range: (ultra, main) covers 0.5x to 3x, (main, tele) 1x and up.
            boolean ultraPair = ids.length == 2 && HIDDEN_IDS[ULTRA].equals(ids[0]);
            float z = Float.isNaN(glideTo) ? zoom : glideTo; // mid pair change: the pair for the goal
            boolean wantUltra = z < LENS_FACTOR[MAIN] - 0.01f || (ultraPair && z < LENS_FACTOR[TELE] - 0.01f);
            return wantUltra
                    ? new Plan(new String[]{HIDDEN_IDS[ULTRA], backId}, new float[]{LENS_FACTOR[ULTRA], 1}, new boolean[2], -1)
                    : new Plan(new String[]{backId, HIDDEN_IDS[TELE]}, new float[]{1, LENS_FACTOR[TELE]}, new boolean[2], -1);
        } else if (extraLenses) { // 60 fps, one back lens by zoom: lens pair off, or an inset (three cameras are refused)
            int l = lensFor(zoom);
            back = lensId(l);
            f = LENS_FACTOR[l];
        }
        return inset ? new Plan(new String[]{back, frontId}, new float[]{f, 1}, new boolean[]{false, true}, 1)
                : new Plan(new String[]{back}, new float[]{f}, new boolean[]{false}, -1);
    }

    private void reopen() {
        if (bg != null) bg.removeCallbacks(swap);
        open();
    }

    private void open() {
        metering = false;
        detachEncoder();
        if (nightCap != null) nightCap.close();
        if (mode == NIGHT) { // the extension needs camera 0 in Ccam's own process: core closes it first
            closeCamera();
            setGlView(true);
            info = info(backId);
            sensorDeg = info.getInt("sensorDeg");
            Size ps = nightCap.previewSize;
            main.post(() -> ui.onPreviewSize(ps, true));
            gl.setSources(new boolean[]{false}, -1);
            gl.setVisible(0, false);
            nightCap.start(gl.input(0, ps.getWidth(), ps.getHeight()), bg);
            opened = true;
            changed();
            return;
        }
        if (mode == SLOWMO && slow() == null) { // this camera lists no mode at the chosen rate
            Log.i(SlowMo.TAG, "no smvr mode at " + slowMo.fps + " fps");
            msg(SlowMo.UNAVAILABLE);
            mode = VIDEO;
            changed();
        }
        Plan p = plan();
        for (String id : p.ids) {
            if (info(id) == null) {
                msg("Camera " + id + " isn't available");
                return;
            }
        }
        boolean g = glPreview(p);
        if (g != glView) { // the window changes hands: close the cameras first so none holds it
            try {
                core.close();
            } catch (Exception ignored) {
            }
            setGlView(g);
        }
        String err;
        try {
            err = core.openDevices(p.ids, coreCallback);
        } catch (Exception e) {
            err = e.getMessage();
        }
        if (err != null) {
            opened = false;
            ids = new String[0];
            if (pip) { // two cameras refused: carry on with one
                pip = false;
                msg("Picture-in-picture isn't available here");
                changed();
                open();
            } else if (dualLens) {
                dualLens = false;
                zoom = 1f;
                msg("Wide and tele together isn't available here: " + err);
                changed();
                open();
            } else {
                msg("Camera failed: " + err);
            }
            return;
        }
        ids = p.ids;
        factor = p.factor;
        isFront = p.front;
        pipSlot = p.pip;
        ready = new boolean[ids.length];
        info = info(ids[0]);
        sensorDeg = info.getInt("sensorDeg");
        opened = true;
        gl.setSources(isFront, pipSlot);
        big = fitSlot(false);
        configure();
        pickVisible(false);
        if (!Float.isNaN(glideTo)) glideAt = android.os.SystemClock.uptimeMillis(); // glide once both new lenses stream
        changed();
    }

    private void closeCamera() {
        if (!Float.isNaN(glideTo)) zoom = glideTo;
        stopGlide();
        opened = false;
        if (bg != null) bg.removeCallbacks(swap);
        try {
            if (core != null) core.close();
        } catch (Exception ignored) {
        }
        ids = new String[0];
        encSlot = -1;
        if (!recording) releaseEncoder();
        closeJpeg();
        if (nightCap != null) nightCap.close();
    }

    /**
     * Mid-clip camera change: drop the encoder from the repeating request before its session goes.
     * The core then drains in-flight frames before closing (the HAL crashed on encoder frames in flight).
     */
    private void detachEncoder() {
        int s = encSlot;
        if (!recording || s < 0) return;
        encSlot = -1;
        repeatSlot(s);
    }

    private void releaseEncoder() {
        releaseEncoder2();
        if (encoder == null) return;
        encoder.release();
        encoder = null;
    }

    /**
     * The camera writes straight into the encoder: a back camera without an inset. Otherwise GL
     * composites the clip (selfie rotation and mirroring, the inset). A clip started GL-drawn stays so;
     * a back clip records its selfie segments through GL, at the clip's size (see switchCamera).
     * A 4K selfie clip is direct too (selfieDirect). Inset clips and 1080p selfie clips stay with GL.
     * After a switch in a 4K clip GL gets a 4K stream of the other camera (glUhd).
     */
    private boolean direct() {
        // Lens pair at 1080p: GL records what the preview shows (aligned crossfade, no cut). 4K stays direct: GL is too slow there.
        boolean pairGl = ids.length == 2 && pipSlot < 0 && !uhd;
        if (front) return selfieDirect();
        return recording ? !glClip && !selfieClip : video && (pipSlot < 0 || dualLens) && !pairGl;
    }

    /**
     * 4K video on the selfie camera alone. Its sensor sits the other way up from the back ones, so such a clip has its
     * own orientation hint (clipHint). Only the camera a clip started on writes the encoder; after a switch GL draws the
     * other one, turned to match, so the segments join.
     */
    private boolean selfieDirect() {
        if (!front || pip) return false;
        if (recording) return selfieClip;
        Bundle i = info(frontId);
        return video && uhd && mode != SLOWMO && !selfie4kFailed && i != null && UHD.equals(largest16x9(i, UHD));
    }

    /** The orientation hint of the clip's segments: the frame of the sensor it started on. */
    private int clipHint(int deg) {
        return selfieClip ? (info(frontId).getInt("sensorDeg") - deg + 360) % 360 : Gl.hint(deg);
    }

    /** A 4K clip's segment that GL draws, from one camera: that camera streams 4K too. Two at once can't keep 60 fps. */
    private boolean glUhd() {
        return recording && !direct() && ids.length == 1 && UHD.equals(encSize);
    }

    private Size clipSize() {
        if (mode == SLOWMO) return slowSize();
        return uhd && direct() ? UHD : FHD;
    }

    /**
     * Electronic stabilization only within what the lenses declare (vendor tag
     * com.mediatek.streamingfeature.availableHfpsEISMaxResolutions: main 3840x2160 at 30, ultrawide and
     * tele 1920x1080 at 60). Above it the camera service aborts ("[checkBuffer]P1F0 970x546 !=
     * ref(1940x1092)") instead of refusing, so 4K above 30 fps records with optical stabilization only.
     * shortcut: the limit is hard-coded from this phone; read the tag per lens to support others.
     */
    private boolean eisFits() {
        // The ultrawide and tele stabilize only up to 1080p (wide and tele record them direct).
        return clipSize() != UHD && !glUhd() || fps <= 30 && !dualLens;
    }

    private void noteEis() {
        if (video && stab && !eisFits()) msg("4K above 30 fps can't use electronic stabilization on this phone. Optical stabilization stays on.");
    }

    /**
     * The persistent encoder surface at the clip size; kept while recording so lenses can change mid-clip.
     * A surface serves one kind of producer (camera or GL): a new kind gets a new surface, made after
     * the cameras that held the old one are closed (openDevices).
     */
    private String prepareEncoder() {
        String err = prepareMainEncoder();
        if (err != null || !dualLens || !direct()) {
            if (!recording) releaseEncoder2();
            return err;
        }
        if (encoder2 != null && encSize.equals(enc2Size)) return null;
        releaseEncoder2();
        File f = new File(ctx.getCacheDir(), "init2.mp4");
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            encoder2 = MediaCodec.createPersistentInputSurface();
            enc2Size = encSize;
            newRecorder(false, raf.getFD(), 0, encoder2).release();
            return null;
        } catch (Exception e) {
            releaseEncoder2();
            return "tele encoder: " + e.getMessage();
        } finally {
            f.delete();
        }
    }

    private String prepareMainEncoder() {
        Size want = recording ? encSize : clipSize();
        boolean h = recording ? encHdr : hdrClip(want);
        if (encoder != null && encDirect == direct() && want.equals(encSize) && encHdr == h) return null;
        android.util.Log.i("Ccam", "encoder " + want + (h ? " HLG Main10" : " SDR") + (direct() ? " direct" : " GL") + ", hdr setting " + hdr);
        releaseEncoder();
        File f = new File(ctx.getCacheDir(), "init.mp4");
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            encoder = MediaCodec.createPersistentInputSurface();
            encSize = want;
            encDirect = direct();
            encHdr = h;
            // A throwaway recorder gives the surface its size and format before a camera sees it.
            newRecorder(false, raf.getFD(), 0, encoder).release();
            return null;
        } catch (Exception e) {
            releaseEncoder();
            if (h && !recording) { // the encoder refused Main10 after all: SDR until HDR is toggled
                Log.i("Ccam", "Main10 recorder failed: " + e);
                hdrFailed = true;
                return prepareMainEncoder();
            }
            return "encoder: " + e.getMessage();
        } finally {
            f.delete();
        }
    }

    /**
     * Whether the next clip records 10-bit HLG: HDR on, a back camera writing the encoder directly
     * (GL renders 8-bit) with HLG10, and a Main10 encoder for the size and rate. Says once why not.
     */
    private boolean hdrClip(Size size) {
        String why = !hdr ? null
                : mode == SLOWMO ? "Slow motion records SDR"
                : !direct() || ids.length != 1 ? "HDR needs the back camera alone (no selfie, dual video or smooth zoom), recording SDR"
                : !hlg(ids[0]) ? "HDR isn't available on camera " + ids[0] + ", recording SDR"
                // No codec-list check: this phone's HEVC encoders list no Main10 yet record it; prepare() and the
                // session are the real test, and both fall back to SDR (hdrFailed).
                : hdrFailed ? "HDR failed at this format, recording SDR"
                : null;
        Log.i("Ccam", "hdrClip " + size + "@" + fps + " mode " + mode + " cameras " + Arrays.toString(ids) + ": "
                + (!hdr ? "HDR setting off" : why == null ? "HLG" : why));
        if (why != null && !why.equals(hdrNote)) msg(why); // the log above has every decision, the toast once per reason
        hdrNote = why;
        return hdr && why == null;
    }

    private void closeJpeg() {
        if (jpeg != null) {
            jpeg.close();
            jpeg = null;
        }
        if (lx != null) {
            lx.close();
            lx = null;
        }
        exposing = false;
    }

    /** Builds every slot's session for the current settings. */
    private void configure() {
        if (!opened) return;
        closeJpeg();
        boolean g = glView;
        Size shown = video && g ? FHD : streamSize(0);
        main.post(() -> ui.onPreviewSize(shown, g));
        encSlot = -1;
        rawStreaming = false;
        for (int s = 0; s < ready.length; s++) ready[s] = false;
        if (!g) { // the camera writes the window: wait until the UI has sized it (windowReady calls back)
            Surface w = previewSurface;
            camWin = w != null && winW == shown.getWidth() && winH == shown.getHeight() ? w : null;
            if (camWin == null) return;
        }
        String err = video ? prepareEncoder() : null;
        if (err != null) {
            fallback(err);
            return;
        }
        // After a camera switch mid-clip: the next segment's recorder first, then its producer connects.
        if (recording && recorder == null && !startSegment()) stopRecording();
        // One producer at a time: GL lets go of the encoder before a camera takes it.
        gl.setEncoder(recording && !direct() ? encoder : null, recDeg, !glClip, // next to direct BT.601 parts
                selfieClip && (clipHint(recDeg) - Gl.hint(recDeg)) % 360 != 0);
        int e = direct() ? big : -1;
        for (int k = 0; k < ids.length; k++) {
            int s = e >= 0 ? (e + 1 + k) % ids.length : k; // the encoder's slot last, after the other session let go of it
            err = configureSlot(s, s == e);
            if (err != null) {
                fallback(err);
                return;
            }
        }
        repeat();
        main.post(ui::onStreaming);
    }

    /** enc: the session also writes the encoder surface (output 1), targeted while recording. */
    private String configureSlot(int s, boolean enc) {
        ready[s] = false;
        afTriggered &= ~(1 << s); // a new session starts unfocused
        if (encSlot == s) encSlot = -1;
        Size size = streamSize(s);
        try {
            Surface in = glView ? gl.input(s, size.getWidth(), size.getHeight()) : camWin;
            Surface[] outs;
            if (mode == LONG_EXP && s == 0) {
                lx = new LongExposure(LongExposure.pickSize(info.getIntArray("yuvSizes")));
                outs = new Surface[]{in, lx.surface()};
            } else if (!video && s == 0) {
                Size js = pickJpegSize();
                jpeg = ImageReader.newInstance(js.getWidth(), js.getHeight(), ImageFormat.JPEG, 2);
                jpeg.setOnImageAvailableListener(this::savePhoto, bg);
                burstInFlight = 0; // a new reader: shots queued on the old one never arrive
                outs = new Surface[]{in, jpeg.getSurface()};
            } else if (enc) {
                outs = new Surface[]{in, encoder};
            } else if (dualLens && s == pipSlot && encoder2 != null) {
                outs = new Surface[]{in, encoder2};
            } else {
                outs = new Surface[]{in};
            }
            Bundle p = params(s);
            if (!video && s == 0 && ultraMaxRes()) p.putIntArray("maxResOutputs", new int[]{1});
            if (!video && s == 0 && rawStream()) p.putBoolean("raw", true);
            if (enc && encHdr) p.putBoolean("hlg10", true); // preview and encoder outputs in 10-bit HLG
            String err = core.configure(s, outs, p);
            if (mode == SLOWMO && slow() != null) SlowMo.logSession(slow(), err);
            if (err != null) return err;
            if (p.getBoolean("raw")) rawStreaming = true;
        } catch (Exception e) {
            return e.getMessage();
        }
        ready[s] = true;
        if (enc) encSlot = s;
        return null;
    }

    /** Preview stream size of a slot (GL input or the window): video 1080p, photos a 4:3 stream. */
    private Size streamSize(int s) {
        if (!video) return pickPreviewSize();
        if (mode == SLOWMO) return slowSize(); // preview at the recording size, as SMVR expects
        return largest16x9(info(ids[s]), glUhd() ? UHD : FHD);
    }

    private static Size largest16x9(Bundle i, Size max) {
        int[] s = i.getIntArray("previewSizes");
        Size best = null;
        for (int k = 0; k + 1 < s.length; k += 2) {
            int w = s[k], h = s[k + 1];
            if (w > max.getWidth() || h > max.getHeight() || Math.abs((double) w / h - 16 / 9.0) > 0.01) continue;
            if (best == null || w * h > best.getWidth() * best.getHeight()) best = new Size(w, h);
        }
        return best != null ? best : max;
    }

    /** Lens pair: the slot with the largest factor at or below the zoom, optionally only streaming ones. */
    private int fitSlot(boolean streaming) {
        if (pipSlot >= 0 || ids.length != 2) return 0;
        int v = factor[0] <= factor[1] ? 0 : 1; // the wider lens frames any zoom in range
        for (int s = 0; s < 2; s++) {
            if ((ready[s] || !streaming) && factor[s] <= zoom + 0.01f && factor[s] > factor[v]) v = s;
        }
        return v;
    }

    /** Show the streaming lens that fits the zoom, with Gl's handoff models up to date. */
    private void pickVisible(boolean fade) {
        int v = fitSlot(true);
        Gl g = gl;
        if (g == null) return;
        if (ids.length == 2 && pipSlot < 0) {
            float change = Math.max(factor[0], factor[1]); // the narrower lens takes over at its factor
            g.setLenses(new float[][]{lensModel(0), lensModel(1)}, Math.abs(zoom / change - 1) < NEAR);
        }
        g.setVisible(v, fade);
    }

    /**
     * Lens pair: after the zoom settles on the other lens, move the encoder surface to it.
     * shortcut: until then (SWAP_DELAY_MS) a clip keeps the old lens, digitally zoomed or held at its
     * zoom limit; shorten the delay while recording if that shows.
     */
    private void scheduleSwap() {
        if (bg == null) return;
        bg.removeCallbacks(swap);
        if (direct() && ids.length == 2) bg.postDelayed(swap, SWAP_DELAY_MS);
    }

    private void moveEncoder() {
        if (!opened || ids.length != 2 || !direct()) return;
        int target = fitSlot(false);
        if (target == big) return;
        int old = big;
        // A surface takes one camera at a time: the old lens lets go first, then the shown lens
        // takes it (a clip in progress freezes briefly). Meanwhile the other lens stands in on the
        // preview if it can frame this zoom; otherwise the picture holds briefly.
        detachEncoder();
        String err = configureSlot(old, false);
        if (err == null) {
            repeatSlot(old);
            ready[target] = false;
            pickVisible(false);
            err = configureSlot(target, true);
        }
        if (err != null) {
            msg("Lens change failed: " + err);
            reopen();
            return;
        }
        big = target;
        repeatSlot(target);
        pickVisible(true);
    }

    /** Drop the inset, then 60 fps, then 4K until the sessions work. */
    private void fallback(String err) {
        if (mode == SLOWMO) { // fail soft: back to normal video
            msg(SlowMo.UNAVAILABLE);
            mode = VIDEO;
            changed();
            reopen();
            return;
        }
        if (encHdr && !recording) {
            Log.i("Ccam", "HLG session failed: " + err);
            hdrFailed = true; // the camera refused the HLG session: SDR (hdrClip says so)
        } else if (selfieDirect() && !recording) {
            selfie4kFailed = true;
            msg("4K selfie video isn't available here, using 1080p");
        } else if (!video && ultraRes) {
            Log.i("Ccam", "full-res session failed: " + err);
            ultraRes = false;
            msg("Full resolution isn't available here");
        } else if (pip) {
            pip = false;
            msg("Picture-in-picture isn't available at this format");
        } else if (video && fps == 60) {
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
        reopen();
    }

    private Bundle params() {
        Bundle i = info;
        Bundle p = new Bundle();
        p.putInt("template", video ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        int af = video ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        if (has(i.getIntArray("afModes"), af)) p.putInt("af", af);
        if (video) {
            p.putInt("fps", fps);
            p.putBoolean("stab", stab && eisFits());
        } else {
            p.putInt("fps", 30); // the default 5 to 30 fps range made the photo preview stutter indoors
        }
        p.putBoolean("ois", i.getBoolean("ois"));
        p.putFloat("zoom", zoom);
        p.putInt("ev", ev);
        if (locked) p.putBoolean("lock", true);
        p.putBoolean("torch", torch);
        int[] m = mode == SLOWMO ? slow() : null;
        if (m != null) SlowMo.apply(p, m);
        // Zero-lag shutter: the HAL keeps recent full frames and a still takes the one from the press, not one
        // queued behind the preview requests in flight. A session key on this HAL, so every photo request carries it.
        // Its buffer holds binned frames, so a full-sensor shot asks for a new one instead.
        if (zsl && !video && mode != LONG_EXP && mode != NIGHT && !ultraMaxRes() && !remosaic()) p.putBoolean("zsl", true);
        return p;
    }

    /** params() for one slot's camera: its own zoom, focus region, AF modes and flash. */
    private Bundle params(int s) {
        Bundle p = params();
        Bundle i = info(ids[s]);
        int af = p.getInt("af", -1);
        if (af >= 0 && !has(i.getIntArray("afModes"), af)) p.remove("af");
        p.putBoolean("ois", i.getBoolean("ois"));
        p.putBoolean("torch", torch && s == flashSlot());
        if (!video && flash != 0 && s == flashSlot()) p.putInt("flashMode", flash);
        if (s == pipSlot) {
            p.putFloat("zoom", 1f);
            p.putInt("ev", 0);
            return p;
        }
        p.putFloat("zoom", slotZoom(s));
        if (s == 0 && (metering || remosaic() || macroMode == MACRO_AUTO && macroAllowed() || trackAllowed())) p.putBoolean("watch", true);
        if (s == 0 && trackAllowed()) {
            p.putInt("faces", i.getInt("faceMode"));
            int[] c = trackCrop(i);
            if (c != null) p.putIntArray("crop", c);
        }
        if (flat && video && !hdr) p.putBoolean("flat", true);
        if (focus != null) p.putIntArray("region", focusRegion(i, isFront[s], focus[0], focus[1]));
        else if (stage) p.putIntArray("region", focusRegion(i, isFront[s], 0.5f, 0.5f)); // Stage meters the lit centre
        if (stage) { // and holds the highlights a little under
            int[] er = i.getIntArray("evRange");
            int e = p.getInt("ev") + Math.round(STAGE_EV / i.getFloat("evStep", 1 / 3f));
            p.putInt("ev", er == null ? e : Math.max(er[0], Math.min(er[1], e)));
        }
        if (moment && snap > 0 && i.getFloat("minFocus") > 0) p.putFloat("focusDist", 1 / snap); // PRO focus, applied below, wins
        // Video: a tap focuses once and holds, so continuous AF can't hunt mid-clip. Photo keeps continuous AF.
        if (focus != null && video && has(i.getIntArray("afModes"), CaptureRequest.CONTROL_AF_MODE_AUTO)) p.putBoolean("afHold", true);
        if (s == fitSlot(true)) pro.apply(p); // manual values belong to the lens on screen
        return p;
    }

    /** HAL zoom ratio of a slot: the zoom over its lens factor, so both lenses of a pair frame alike where they can. */
    private float slotZoom(int s) {
        float[] r = range(ids[s]);
        return Math.max(r[0], Math.min(r[1], zoom / lensK(s)));
    }

    /** Lens pair: a slot's lens factor vs the main lens, from the focal lengths when both report them, else nominal. */
    private float lensK(int s) {
        Bundle i = info(ids[s]), m = info(backId);
        float[] c = i.getFloatArray("calib"), cm = m == null ? null : m.getFloatArray("calib");
        if (ids.length != 2 || pipSlot >= 0 || c == null || cm == null) return factor[s];
        float k = c[0] / i.getIntArray("activeArray")[0] / (cm[0] / m.getIntArray("activeArray")[0]);
        return Math.abs(k / factor[s] - 1) < 0.15f ? k : factor[s]; // implausible calibration: nominal
    }

    /**
     * Lens pair framing of slot s for Gl's handoff: {magnification vs the main lens at 1x, where the
     * lens axis lands off the image centre in x, y}, in upright preview units (uv, y up).
     * shortcut: assumes a 4:3 active array cropped to 16:9 and sensor orientation 90, as in focusRegion.
     */
    private float[] lensModel(int s) {
        float z = slotZoom(s);
        Bundle i = info(ids[s]);
        float[] c = i.getFloatArray("calib");
        if (c == null) return new float[]{z * lensK(s), 0, 0};
        int[] a = i.getIntArray("activeArray");
        // Sensor x runs top to bottom of the upright image (uv y is up) and sensor y right to left (uv x).
        return new float[]{z * lensK(s), -z * (c[2] - a[1] / 2f) / (a[0] * 9 / 16f), -z * (c[1] - a[0] / 2f) / a[0]};
    }

    /** Tap point to a metering box in the camera's active array. */
    private int[] focusRegion(Bundle i, boolean selfie, float nx, float ny) {
        // Portrait preview to sensor coordinates. shortcut: assumes sensor orientation 90 (back)
        // and 270 mirrored (front), true on this phone; generalise before supporting other devices.
        float sx = selfie ? 1 - ny : ny;
        float sy = 1 - nx;
        // With CONTROL_ZOOM_RATIO the full active array maps to the zoomed field of view.
        int[] a = i.getIntArray("activeArray");
        int half = Math.min(a[0], a[1]) / 12;
        int cx = (int) (sx * a[0]), cy = (int) (sy * a[1]);
        return new int[]{Math.max(0, cx - half), Math.max(0, cy - half),
                Math.min(a[0] - 1, cx + half), Math.min(a[1] - 1, cy + half)};
    }

    /** The back slot that drives the torch (the back lenses share one flash LED). */
    private int flashSlot() {
        for (int s = 0; s < ids.length; s++) {
            if (s == pipSlot || isFront[s]) continue;
            Bundle i = info(ids[s]);
            if (i != null && i.getBoolean("flash")) return s;
        }
        return -1;
    }

    private void repeat() {
        for (int s = 0; s < ids.length; s++) if (ready[s]) repeatSlot(s);
    }

    private void repeatSlot(int s) {
        try {
            // output 1: encoder, long-exposure reader, or the tele's own encoder
            boolean both = s == encSlot && recording || s == 0 && exposing || dualLens && s == pipSlot && recording && recorder2 != null;
            int[] targets = both ? new int[]{0, 1} : new int[]{0};
            Bundle p = params(s);
            String err = core.repeat(s, p, targets);
            if (err == null && p.getBoolean("afHold") && (afTriggered & 1 << s) == 0) {
                afTriggered |= 1 << s;
                p.putBoolean("afTrigger", true); // focus once on the tap; AUTO then holds the lens there
                err = core.capture(s, p, targets);
            }
            if (err != null && mode == SLOWMO && !recording) fallback(err); // the HAL refused the slow motion request
            else if (err != null) msg("Preview failed: " + err);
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
        Size u = ultraRes && !video && !front ? UltraRes.size(info) : null;
        if (u != null) return u;
        int[] s = info.getIntArray("jpegSizes");
        Size best = null;
        for (int k = 0; k + 1 < s.length; k += 2) {
            int w = s[k], h = s[k + 1];
            if (w > 4096 || Math.abs((double) w / h - 4 / 3.0) > 0.01) continue;
            if (best == null || w * h > best.getWidth() * best.getHeight()) best = new Size(w, h);
        }
        return best != null ? best : new Size(s[0], s[1]);
    }

    static final String[] QUALITY = {"HIGH", "STANDARD", "SMALL"};
    volatile int quality; // index into QUALITY
    volatile boolean avc; // H.264 instead of HEVC, for editors and players without HEVC

    private int bitrate() {
        int high = UHD.equals(encSize) ? (fps == 60 ? 100_000_000 : 60_000_000) : (fps == 60 ? 40_000_000 : 24_000_000);
        return quality == 0 ? high : quality == 1 ? high * 3 / 5 : high * 3 / 10;
    }

    /** H.264 when chosen and an encoder takes this size and frame rate, else HEVC. */
    private int videoEncoder() {
        if (!avc) return MediaRecorder.VideoEncoder.HEVC;
        android.media.MediaFormat f = android.media.MediaFormat.createVideoFormat(
                android.media.MediaFormat.MIMETYPE_VIDEO_AVC, encSize.getWidth(), encSize.getHeight());
        f.setInteger(android.media.MediaFormat.KEY_FRAME_RATE, fps);
        if (new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).findEncoderForFormat(f) != null) {
            return MediaRecorder.VideoEncoder.H264;
        }
        msg("H.264 can't record " + (UHD.equals(encSize) ? "4K" : "FHD") + fps + " on this phone, using HEVC");
        return MediaRecorder.VideoEncoder.HEVC;
    }

    /** JPEG orientation of slot 0's camera for the current phone rotation. */
    private int rotation() {
        return front ? (sensorDeg - deviceDeg + 360) % 360 : (sensorDeg + deviceDeg) % 360;
    }

    private MediaRecorder newRecorder(boolean withAudio, FileDescriptor fd, int deg, Surface input) throws Exception {
        MediaRecorder r = new MediaRecorder(ctx);
        // Made on the camera thread, so these run there too.
        r.setOnErrorListener((x, what, extra) -> recorderStopped(x, "Recording stopped by an error (" + what + ", " + extra + ")"));
        r.setOnInfoListener((x, what, extra) -> {
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) recorderStopped(x, "Clip reached the size limit, saved");
        });
        boolean lapse = mode == TIMELAPSE;
        if (lapse || mode == SLOWMO) withAudio = false; // time-lapse and slow motion clips are silent
        try {
            if (withAudio) {
                r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
                AudioDeviceInfo mic = micType == 0 ? null : micDevice(micType);
                if (mic != null) {
                    r.setPreferredDevice(mic);
                    // A Bluetooth headset mic only streams once it is the communication device (SCO / LE audio link up).
                    boolean bt = mic.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || mic.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET;
                    if (bt && commDevice == null) {
                        AudioManager am = ctx.getSystemService(AudioManager.class);
                        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                            if (d.getType() == mic.getType() && am.setCommunicationDevice(d)) commDevice = d;
                        }
                    }
                }
            }
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setOutputFile(fd);
            r.setVideoSize(encSize.getWidth(), encSize.getHeight());
            r.setVideoFrameRate(lapse ? 30 : fps);
            // Keeps one frame every timelapse/30 s (by timestamp, so camera- and GL-fed frames both work); plays at 30.
            if (lapse) r.setCaptureRate(30.0 / timelapse);
            r.setVideoEncodingBitRate(bitrate());
            r.setVideoEncoder(encHdr ? MediaRecorder.VideoEncoder.HEVC : videoEncoder()); // HDR (Main10) needs HEVC
            // HLG: MediaRecorder passes only profile and level to the codec; the BT.2020 HLG colour tags come from
            // the camera's 10-bit buffers (Codec2 turns the input dataspace into the stream's colour aspects).
            if (encHdr) r.setVideoEncodingProfileLevel(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                    Hdr.level(encSize.getWidth(), encSize.getHeight(), lapse ? 30 : fps));
            if (withAudio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                r.setAudioChannels(2);
                r.setAudioSamplingRate(48000);
                r.setAudioEncodingBitRate(256_000);
            }
            if (mode == SLOWMO && slow() != null) SlowMo.recorder(r, slow());
            // Back lenses write in their sensor frame (90 degrees on this phone, see focusRegion) and GL
            // draws every camera in that same frame, so one hint covers lens and camera changes.
            // A 4K selfie clip keeps its own sensor's frame instead.
            r.setOrientationHint(clipHint(deg));
            Location l = location;
            if (l != null) r.setLocation((float) l.getLatitude(), (float) l.getLongitude());
            // A limit above 4 GB also switches the file to 64-bit offsets; without one the recorder ends every clip
            // at 4 GB (about 5 min of 4K60).
            r.setMaxFileSize(Math.max(SPACE_STOP, freeBytes() - SPACE_STOP));
            r.setInputSurface(input);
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
        if (!opened || encoder == null) return;
        glClip = !direct();
        if (!glClip && encSlot < 0) return; // session not built yet
        if (freeBytes() < SPACE_STOP + (100L << 20)) {
            msg("Storage full, can't record");
            return;
        }
        selfieClip = front && !glClip;
        recDeg = deviceDeg;
        Log.i("Ccam", "clip " + (glClip ? "GL" : "direct") + " " + encSize + "@" + fps + " cameras " + Arrays.toString(ids));
        if (!startSegment()) return;
        if (dualLens && encoder2 != null) startSecond();
        recording = true;
        spaceWarned = false;
        bg.removeCallbacks(spaceTick);
        bg.post(spaceTick);
        playSound(startSound);
        // The cameras are already streaming: no session change, no warm-up.
        if (recorder2 != null) repeatSlot(pipSlot);
        if (encSlot >= 0) repeatSlot(encSlot); // one more target on the same request
        else gl.setEncoder(encoder, recDeg); // selfie or inset: GL composites the clip
        main.post(() -> ui.onRecording(true));
    }

    /** A recorder on the encoder surface into a new pending video: the clip, or its next segment. */
    private boolean startSegment() {
        try {
            recUri = insertPending("VID_" + stamp() + ".mp4", "video/mp4",
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            recPfd = cr.openFileDescriptor(recUri, "rw");
            recorder = newRecorder(audio, recPfd.getFileDescriptor(), recDeg, encoder);
            recorder.start();
            if (mode == SLOWMO) Log.i(SlowMo.TAG, "recorder started");
            return true;
        } catch (Exception e) {
            if (recorder != null) {
                recorder.release();
                recorder = null;
            }
            closePfd();
            if (recUri != null) cr.delete(recUri, null, null);
            recUri = null;
            if (mode == SLOWMO) Log.w(SlowMo.TAG, "recorder failed", e);
            msg("Can't record: " + e.getMessage());
            return false;
        }
    }

    /** Stops the segment's recorder (its feed already stopped) and keeps its file, or deletes an empty one. */
    private void finishSegment() {
        if (recorder == null) return; // stopped between a switch and the next segment
        boolean ok = true;
        try {
            recorder.stop();
        } catch (RuntimeException e) {
            ok = false; // stop() throws when no frames were written
        }
        recorder.release();
        recorder = null;
        closePfd();
        if (ok || playable(recUri)) parts.add(recUri);
        else cr.delete(recUri, null, null);
        recUri = null;
    }

    private void stopRecording() {
        recording = false;
        if (commDevice != null) {
            ctx.getSystemService(AudioManager.class).clearCommunicationDevice();
            commDevice = null;
        }
        // Stop feeding the encoder before stopping it.
        if (encSlot >= 0) repeatSlot(encSlot);
        if (recorder2 != null && pipSlot >= 0) repeatSlot(pipSlot);
        gl.setEncoder(null, 0);
        finishSegment();
        finishSecond();
        playSound(stopSound); // after the recorder stopped, so the clip doesn't record it
        List<Uri> clip = new ArrayList<>(parts);
        parts.clear();
        if (clip.isEmpty()) {
            msg("Clip too short, not saved");
        } else if (clip.size() == 1) {
            Uri uri = clip.get(0);
            if (windFilter()) {
                Location l = location;
                Portrait.EXEC.execute(() -> saveFiltered(uri, l)); // rewrites the whole file: off the camera thread
            } else {
                publish(uri);
                main.post(() -> ui.onSaved(uri, "video/mp4"));
            }
        } else {
            int deg = clipHint(recDeg);
            Portrait.EXEC.execute(() -> saveJoined(clip, deg)); // seconds for a long 4K clip: off the camera thread
        }
        main.post(() -> ui.onRecording(false));
    }

    /** Joins a clip's segments into one new video and deletes them; if they don't fit together, publishes them apart. */
    private void saveJoined(List<Uri> clip, int deg) {
        Uri out = null;
        String err = null;
        ParcelFileDescriptor[] in = new ParcelFileDescriptor[clip.size()];
        try {
            long total = 0;
            for (Uri u : clip) total += size(u);
            if (total > MUXER_MAX) throw new java.io.IOException("over 4 GB");
            FileDescriptor[] fds = new FileDescriptor[in.length];
            for (int i = 0; i < in.length; i++) {
                in[i] = cr.openFileDescriptor(clip.get(i), "r");
                fds[i] = in[i].getFileDescriptor();
            }
            out = insertPending("VID_" + stamp() + ".mp4", "video/mp4",
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            try (ParcelFileDescriptor o = cr.openFileDescriptor(out, "rw")) {
                if (!Mp4Join.join(fds, o.getFileDescriptor(), deg)) err = "The camera switch parts don't match, saved as separate clips";
            }
        } catch (Exception e) {
            err = "Couldn't join the clip, saved it in parts: " + e.getMessage();
        } finally {
            for (ParcelFileDescriptor p : in) {
                try {
                    if (p != null) p.close();
                } catch (Exception ignored) {
                }
            }
        }
        if (err == null) {
            for (Uri u : clip) cr.delete(u, null, null);
            if (wind) {
                saveFiltered(out, location);
                return;
            }
            publish(out);
            Uri saved = out;
            main.post(() -> ui.onSaved(saved, "video/mp4"));
            return;
        }
        if (out != null) cr.delete(out, null, null);
        for (Uri u : clip) publish(u);
        msg(err);
        Uri last = clip.get(clip.size() - 1);
        main.post(() -> ui.onSaved(last, "video/mp4"));
    }

    /** The clip being stopped has sound to filter (time-lapse and slow motion are silent). */
    private boolean windFilter() {
        return wind && audio && mode != TIMELAPSE && mode != SLOWMO;
    }

    /** Wind filter: the clip with high-passed audio replaces the pending original; on failure the original is kept. */
    private void saveFiltered(Uri in, Location l) {
        Uri out = null;
        try {
            if (size(in) > MUXER_MAX) throw new java.io.IOException("over 4 GB");
            out = insertPending("VID_" + stamp() + ".mp4", "video/mp4",
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            boolean done;
            try (ParcelFileDescriptor i = cr.openFileDescriptor(in, "r"); ParcelFileDescriptor o = cr.openFileDescriptor(out, "rw")) {
                done = WindFilter.apply(i.getFileDescriptor(), o.getFileDescriptor(),
                        l == null ? null : new float[]{(float) l.getLatitude(), (float) l.getLongitude()});
            }
            if (done) {
                publish(out);
                cr.delete(in, null, null);
                Uri saved = out;
                main.post(() -> ui.onSaved(saved, "video/mp4"));
                return;
            }
            cr.delete(out, null, null);
        } catch (Exception e) {
            if (out != null) cr.delete(out, null, null);
            Log.w("Ccam", "wind filter failed", e);
            msg("Wind filter failed, kept the clip as recorded: " + e.getMessage());
        }
        publish(in);
        main.post(() -> ui.onSaved(in, "video/mp4"));
    }

    private void closePfd() {
        if (recPfd == null) return;
        try {
            recPfd.close();
        } catch (Exception ignored) {
        }
        recPfd = null;
    }

    /** Max-res JPEG stream configured: its captures run in SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION. */
    /** Photo flash: 0 off, 1 auto, 2 on. */
    void setFlash(int f) {
        post(() -> {
            flash = f;
            repeat();
            changed();
        });
    }

    /** z: the UI's zoom (the camera thread applies it a moment later). */
    boolean ultraAvailable(float z) {
        return ultraSize(z) != null;
    }

    /** ULTRA-RES chip text: the photo's megapixels at this zoom ("50M" main, "10M" tele). */
    String ultraLabel(float z) {
        Size s = ultraSize(z);
        return s == null ? "50M" : Math.round(s.getWidth() * (float) s.getHeight() / 1e6f) + "M";
    }

    /**
     * ULTRA-RES photo size at zoom z: from 3x the telephoto's native JPEG (hidden lenses only), else the
     * main camera's full-res size; null if neither. This phone's main lists nothing above 4096x3072, so
     * there the chip only shows from 3x.
     */
    private Size ultraSize(float z) {
        int l = extraLenses ? lensFor(z) : MAIN;
        Bundle i = infos.get(lensId(l));
        if (i == null) return null;
        Size s = UltraRes.size(i);
        return s == null && l == TELE ? UltraRes.largest43(i.getIntArray("jpegSizes")) : s;
    }

    private boolean ultraMaxRes() {
        return ultraRes && mode == PHOTO && UltraRes.size(info) != null && UltraRes.needsMaxRes(info);
    }

    private int seenIso; // the watched preview's exposure
    private long seenExposure;

    /** Full-sensor photos through the vendor's remosaic mode (Motorola). */
    private boolean remosaic() {
        return ultraRes && mode == PHOTO && !front && UltraRes.needsRemosaic(info);
    }

    private void takePhoto() {
        if (!bursting && android.os.SystemClock.uptimeMillis() - burstLastAt > BURST_LOST_MS) burstInFlight = 0; // a burst shot that never came
        if (opened) playSound(clickSound);
        if (mode == NIGHT) {
            if (opened) nightCap.capture(rotation());
            return;
        }
        if (!opened || jpeg == null) return;
        if (flash != 0 && flashSlot() == 0) {
            // Let auto-exposure meter with the pre-flash first; watchFlash takes the shot once it settles.
            if (metering) return;
            metering = true;
            preflashSeen = false;
            meterAt = android.os.SystemClock.uptimeMillis();
            repeatSlot(0); // now watched
            Bundle pre = params(0);
            pre.putBoolean("precapture", true);
            try {
                core.capture(0, pre, new int[]{0});
            } catch (Exception ignored) {
            }
            bg.postDelayed(meterDone, METER_MAX_MS);
            return;
        }
        stillCapture();
    }

    // Flash metering: from the precapture trigger until AE leaves PRECAPTURE. METER_MIN_MS: how long the trigger may
    // take to show in the results before a settled state counts as "no pre-flash needed" (auto flash in good light).
    private static final long METER_MIN_MS = 300, METER_MAX_MS = 1500;
    private boolean metering, preflashSeen;
    private long meterAt;
    private final Runnable meterDone = this::meterDone;

    private void watchFlash(Bundle r) {
        int ae = r.getInt("ae", -1);
        if (ae == android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_PRECAPTURE) preflashSeen = true;
        else if (preflashSeen || ae >= 0 && ae != android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_SEARCHING
                && android.os.SystemClock.uptimeMillis() - meterAt >= METER_MIN_MS) meterDone();
    }

    private void meterDone() {
        if (!metering) return;
        metering = false;
        bg.removeCallbacks(meterDone);
        Log.i("Ccam", "flash metered in " + (android.os.SystemClock.uptimeMillis() - meterAt) + " ms, pre-flash seen " + preflashSeen);
        stillCapture();
        if (opened) repeatSlot(0); // stops watching unless something else needs it
    }

    private void stillCapture() {
        if (!opened || jpeg == null) return;
        Bundle p = params(0);
        p.putInt("template", CameraDevice.TEMPLATE_STILL_CAPTURE);
        p.putInt("jpegOrientation", rotation());
        boolean maxRes = ultraMaxRes();
        if (remosaic()) {
            p.putBoolean("remosaic", true);
            // The HAL exposes a session's first such photo about 0.8 EV over the preview, so it gets the preview's values.
            if (flash == 0 && seenIso > 0 && seenExposure > 0 && !p.containsKey("iso") && !p.containsKey("exposureNs")) {
                p.putInt("iso", seenIso);
                p.putLong("exposureNs", seenExposure);
            }
        }
        p.putBoolean("zslShot", p.getBoolean("zsl") && flash == 0); // a flash shot needs a new frame, lit
        p.putLong("pressNs", pressNs);
        if (maxRes) {
            // Max-res requests may only target max-res streams, and regions/zoom use another
            // coordinate space. shortcut: 50M shots ignore zoom and tap-to-focus regions.
            p.putBoolean("maxRes", true);
            p.remove("region");
            p.putFloat("zoom", 1f);
        }
        Uri dng = null;
        try {
            String err;
            if (rawStreaming && !maxRes && pendingRaw == null) { // shortcut: a shot while the last DNG is still writing gets none
                dng = insertPending("IMG_" + stamp() + ".dng", "image/x-adobe-dng",
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
                pendingRaw = dng;
                try (ParcelFileDescriptor fd = cr.openFileDescriptor(dng, "w")) {
                    err = core.captureRaw(0, p, new int[]{0, 1}, fd);
                }
            } else {
                err = core.capture(0, p, maxRes ? new int[]{1} : new int[]{0, 1});
            }
            if (err != null) {
                msg("Photo failed: " + err);
                dropDng(dng);
            }
        } catch (Exception e) {
            msg("Photo failed: " + e.getMessage());
            dropDng(dng);
        }
    }

    private void dropDng(Uri dng) {
        if (dng == null) return;
        pendingRaw = null;
        cr.delete(dng, null, null);
    }

    private void savePhoto(ImageReader reader) {
        try (Image img = reader.acquireNextImage()) {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            if (burstInFlight > 0) {
                burstInFlight--;
                saveBurst(bytes);
                return;
            }
            // shortcut: the effect runs on the camera thread (about a second at 12.5 MP); move it to a worker if the UI stalls.
            if (mode == TILT) {
                try {
                    bytes = TiltShift.apply(bytes, tiltPos, deviceDeg);
                } catch (Exception | OutOfMemoryError e) {
                    msg("Tilt-shift failed, saved the plain photo");
                }
            }
            saveJpeg(bytes, -1);
            if (mode == PORTRAIT) savePortrait(bytes);
        } catch (Exception e) {
            msg("Photo not saved: " + e.getMessage());
        }
    }

    /** Portrait mode: blur the background off the camera thread and save it next to the normal photo. */
    private void savePortrait(byte[] jpeg) {
        float f = fNumber;
        int style = blurStyle;
        Portrait.EXEC.execute(() -> {
            Uri uri = null;
            try {
                byte[] out = Portrait.render(jpeg, f, style);
                if (out == null) {
                    msg("No subject found, kept the normal photo");
                    return;
                }
                uri = insertPending("IMG_" + stamp() + "_PORTRAIT.jpg", "image/jpeg",
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
                try (OutputStream os = cr.openOutputStream(uri)) {
                    os.write(out);
                }
                Location l = location;
                if (l != null) NightCapture.setExif(cr, uri, -1, l);
                publish(uri);
                Uri saved = uri;
                main.post(() -> ui.onSaved(saved, "image/jpeg"));
            } catch (Exception | OutOfMemoryError e) {
                if (uri != null) cr.delete(uri, null, null);
                msg("Portrait not saved: " + e.getMessage());
            }
        });
    }

    /** Merges LongExposure.MILLIS of frames from the YUV reader, then saves the JPEG. */
    private void longExposure() {
        if (!opened || exposing || lx == null) return;
        LongExposure l = lx;
        int rot = rotation();
        l.start(longStyle == LongExposure.LIGHTEN);
        exposing = true;
        repeatSlot(0); // now also feeds the YUV reader
        hint("Hold still");
        bg.postDelayed(() -> {
            if (lx != l) return; // session was rebuilt meanwhile
            exposing = false;
            hint(null);
            repeatSlot(0);
            byte[] jpg = l.finish(rot);
            if (jpg != null) saveJpeg(jpg, -1);
            else msg("No frames captured");
        }, LongExposure.MILLIS);
    }

    // ---- burst: hold the shutter in Photo ----------------------------------------------
    // Paced by the pipeline: at most BURST_INFLIGHT JPEGs requested and not yet back, BURST_GAP_MS
    // apart (10 fps at best), and no new shot while BURST_WRITES are waiting for the disk. The JPEG
    // reader's 2 images are enough: savePhoto copies each one out and closes it at once.
    static final int BURST_MAX = 50;
    private static final int BURST_INFLIGHT = 3, BURST_WRITES = 6;
    private static final long BURST_GAP_MS = 100, BURST_LOST_MS = 2000;
    // shortcut: one writer thread for the app's lifetime, like Portrait.EXEC.
    private static final java.util.concurrent.ExecutorService BURST_IO = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile boolean bursting;
    private int burstInFlight, burstShots, burstSaved; // camera thread
    private long burstLastAt;
    private String burstStamp;
    private volatile Uri burstLast; // writer thread
    private final java.util.concurrent.atomic.AtomicInteger burstWrites = new java.util.concurrent.atomic.AtomicInteger();
    private final Runnable burstStep = this::burstStep;

    /** Photo mode at the normal JPEG size: a burst makes no sense with night, long exposure, 50M, portrait, tilt or video. */
    boolean canBurst() {
        return mode == PHOTO && !video && !ultraRes;
    }

    /** Shutter held (true) or let go (false). Where a burst can't run, a hold takes one normal photo. */
    void burst(boolean on) {
        post(() -> {
            if (!on) {
                stopBurst();
            } else if (!bursting) {
                if (!canBurst() || !opened || jpeg == null) {
                    takePhoto();
                    return;
                }
                bursting = true;
                burstLast = null;
                burstShots = burstSaved = 0;
                burstLastAt = 0;
                burstStamp = stamp();
                burstStep();
            }
        });
    }

    private void stopBurst() {
        if (!bursting) return;
        bursting = false;
        bg.removeCallbacks(burstStep);
        hint(null);
        if (burstInFlight == 0) { // nothing left to arrive: show the last shot once the writer is done
            BURST_IO.execute(() -> {
                Uri u = burstLast;
                if (u != null) main.post(() -> ui.onSaved(u, "image/jpeg"));
            });
        }
    }

    private void burstStep() {
        if (!bursting) return;
        if (!opened || jpeg == null || !canBurst() || burstShots >= BURST_MAX) {
            stopBurst();
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (burstInFlight > 0 && now - burstLastAt > BURST_LOST_MS) burstInFlight = 0; // a dropped shot must not stall the burst
        if (burstInFlight < BURST_INFLIGHT && burstWrites.get() < BURST_WRITES && now - burstLastAt >= BURST_GAP_MS) {
            Bundle p = params(0);
            // shortcut: no flash in a burst, each shot would need its own pre-flash metering (700 ms, see takePhoto).
            p.remove("flashMode");
            p.putInt("template", CameraDevice.TEMPLATE_STILL_CAPTURE);
            p.putInt("jpegOrientation", rotation());
            try {
                String err = core.capture(0, p, new int[]{0, 1});
                if (err != null) {
                    msg("Burst stopped: " + err);
                    stopBurst();
                    return;
                }
            } catch (Exception e) {
                msg("Burst stopped: " + e.getMessage());
                stopBurst();
                return;
            }
            burstInFlight++;
            burstLastAt = now;
            playSound(clickSound);
            hint(String.valueOf(++burstShots));
        }
        bg.postDelayed(burstStep, 15);
    }

    /** Camera thread: hands one burst JPEG to the writer, so the camera thread never waits on the disk. */
    private void saveBurst(byte[] bytes) {
        String name = String.format(Locale.US, "IMG_%s_BURST%03d.jpg", burstStamp, ++burstSaved);
        boolean last = !bursting && burstInFlight == 0; // only the last shot refreshes the thumbnail (each decode costs)
        burstWrites.incrementAndGet();
        BURST_IO.execute(() -> {
            try {
                Uri u = writeJpeg(bytes, -1, name, last);
                if (u != null) burstLast = u;
            } finally {
                burstWrites.decrementAndGet();
            }
        });
    }

    /** exifDeg: rotation to write into EXIF after saving, or -1 when the JPEG is already right. */
    void saveJpeg(byte[] bytes, int exifDeg) {
        writeJpeg(bytes, exifDeg, "IMG_" + stamp() + ".jpg", true);
    }

    /** Returns the saved photo, or null. */
    private Uri writeJpeg(byte[] bytes, int exifDeg, String name, boolean show) {
        Uri uri = null;
        try {
            uri = insertPending(name, "image/jpeg",
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
            try (OutputStream os = cr.openOutputStream(uri)) {
                os.write(bytes);
            }
            Location l = location; // normal, tilt-shift, long exposure and night shots all save here
            if (exifDeg >= 0 || l != null) NightCapture.setExif(cr, uri, exifDeg, l);
            publish(uri);
            Uri saved = uri;
            if (show) main.post(() -> ui.onSaved(saved, "image/jpeg"));
            return saved;
        } catch (Exception e) {
            if (uri != null) cr.delete(uri, null, null);
            msg("Photo not saved: " + e.getMessage());
            return null;
        }
    }
}
