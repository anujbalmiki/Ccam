package dev.ccam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Size;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements SurfaceHolder.Callback, Cam.Listener {
    private static final int ACCENT = 0xFFA8C7FA;
    // Zoom pills, relative to the main lens; the HAL switches physical lenses by zoom.
    private static final float[] PILLS = {0.5f, 1f, 2f, 3f};
    private static final long IDLE_MS = 60_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Cam cam;
    private AspectFrame frame;
    private SurfaceView preview;
    private Overlay overlay;
    private ImageView torch, stab, grid, pip, shutter, gallery, switchCam;
    private TextView format, recTime, modeVideo, modePhoto, modePro, modeNight, modeMore, ultra, raw, macro, hint, timer;
    private int timerSec, countdown;
    private android.widget.GridLayout morePanel;
    private View zoomBar, fBar;
    private TextView fLabel;
    private ProPanel proPanel;
    private TextView[] pills;
    private View modes;
    private View[] rotating;
    private float zoom = 1f;
    private android.animation.ValueAnimator zoomAnim;
    private int ev;
    private float evDrag;
    private long recStart;
    private boolean askedPermissions;
    private OrientationEventListener orientation;
    private EffectModes fx;
    // Idle pause: no input for IDLE_MS closes the cameras behind the "paused" overlay.
    private View paused;
    private TextView smoothZoom, wideTeleTile, trackTile, qualityTile, codecTile, hdrTile, flatTile, windTile, micTile;
    private boolean asleep, swallow;
    private long lastInput;
    private final Runnable idleCheck = this::idleCheck;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.main);
        WindowInsetsController ic = getWindow().getInsetsController();
        ic.hide(WindowInsets.Type.statusBars());
        ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        View root = findViewById(R.id.root);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets nav = in.getInsets(WindowInsets.Type.navigationBars());
            Insets cut = in.getInsets(WindowInsets.Type.displayCutout());
            v.setPadding(0, cut.top, 0, nav.bottom);
            return in;
        });

        frame = findViewById(R.id.previewFrame);
        preview = findViewById(R.id.preview);
        overlay = findViewById(R.id.overlay);
        torch = findViewById(R.id.torch);
        stab = findViewById(R.id.stab);
        grid = findViewById(R.id.grid);
        pip = findViewById(R.id.pip);
        format = findViewById(R.id.format);
        recTime = findViewById(R.id.recTime);
        modes = findViewById(R.id.modes);
        modeVideo = findViewById(R.id.modeVideo);
        modePhoto = findViewById(R.id.modePhoto);
        modePro = findViewById(R.id.modePro);
        modeNight = findViewById(R.id.modeNight);
        modeMore = findViewById(R.id.modeMore);
        morePanel = findViewById(R.id.morePanel);
        ultra = findViewById(R.id.ultra);
        raw = findViewById(R.id.raw);
        macro = findViewById(R.id.macro);
        macro.setOnClickListener(v -> { // AUTO, ON, OFF
            int m = (cam.macroMode + 1) % 3;
            cam.setMacroMode(m);
            getPreferences(MODE_PRIVATE).edit().putInt("macro", m).apply();
            onMessage(new String[]{"Macro auto: the ultrawide takes over up close", "Macro on: ultrawide close focus", "Macro off"}[m]);
        });
        hint = findViewById(R.id.hint);
        timer = findViewById(R.id.timer);
        timer.setOnClickListener(v -> {
            timerSec = timerSec == 0 ? 3 : timerSec == 3 ? 10 : 0;
            refresh();
        });
        zoomBar = findViewById(R.id.zoomBar);
        fBar = findViewById(R.id.fBar);
        fLabel = findViewById(R.id.fLabel);
        shutter = findViewById(R.id.shutter);
        gallery = findViewById(R.id.gallery);
        switchCam = findViewById(R.id.switchCam);
        pills = new TextView[]{findViewById(R.id.z0), findViewById(R.id.z1), findViewById(R.id.z2), findViewById(R.id.z3)};
        rotating = new View[]{torch, stab, grid, pip, format, gallery, switchCam, pills[0], pills[1], pills[2], pills[3], ultra, timer};
        gallery.setClipToOutline(true);

        cam = new Cam(this, this);
        // Saved settings before anything can start the camera: the first session is built from them.
        cam.lensPair = getPreferences(MODE_PRIVATE).getBoolean("lensPair", false);
        cam.quality = getPreferences(MODE_PRIVATE).getInt("quality", 0) % Cam.QUALITY.length;
        cam.avc = getPreferences(MODE_PRIVATE).getBoolean("avc", false);
        cam.hdr = getPreferences(MODE_PRIVATE).getBoolean("hdr", false);
        cam.raw = getPreferences(MODE_PRIVATE).getBoolean("raw", false);
        cam.flat = getPreferences(MODE_PRIVATE).getBoolean("flat", false);
        cam.wind = getPreferences(MODE_PRIVATE).getBoolean("wind", false);
        cam.micType = getPreferences(MODE_PRIVATE).getInt("mic", 0);
        cam.macroMode = getPreferences(MODE_PRIVATE).getInt("macro", Cam.MACRO_AUTO) % 3;
        cam.track = getPreferences(MODE_PRIVATE).getBoolean("track", false);
        int launch = getPreferences(MODE_PRIVATE).getInt("format", 0); // 0: the last used, else FHD30, FHD60, 4K30, 4K60
        cam.uhd = launch == 0 ? getPreferences(MODE_PRIVATE).getBoolean("uhd", true) : launch >= 3;
        cam.fps = launch == 0 ? getPreferences(MODE_PRIVATE).getInt("fps", 60) : launch % 2 == 0 ? 60 : 30;
        fx = new EffectModes(this, cam);
        preview.getHolder().addCallback(this);

        torch.setOnClickListener(v -> {
            if (cam.video) cam.setTorch(!cam.torch);
            else cam.setFlash((cam.flash + 1) % 3);
        });
        stab.setOnClickListener(v -> cam.setStab(!cam.stab));
        grid.setOnClickListener(v -> { // cycles off, grid, grid + level
            boolean lvl = overlay.grid && !overlay.level;
            overlay.grid = !overlay.grid || lvl;
            overlay.level = lvl;
            overlay.sense(lvl);
            getPreferences(MODE_PRIVATE).edit().putBoolean("grid", overlay.grid).putBoolean("level", lvl).apply();
            overlay.invalidate();
            refresh();
        });
        format.setOnClickListener(v -> showFormats(formatPanel.getVisibility() != View.VISIBLE));
        formatPanel = findViewById(R.id.formatPanel);
        fmtOptions = new TextView[]{findViewById(R.id.fmtFhd), findViewById(R.id.fmtUhd), findViewById(R.id.fmt30), findViewById(R.id.fmt60)};
        fmtOptions[2].setText(fpsLabel(30));
        fmtOptions[3].setText(fpsLabel(60));
        fmtOptions[0].setOnClickListener(v -> pickFormat(false, cam.fps));
        fmtOptions[1].setOnClickListener(v -> pickFormat(true, cam.fps));
        fmtOptions[2].setOnClickListener(v -> pickFormat(cam.uhd, 30));
        fmtOptions[3].setOnClickListener(v -> pickFormat(cam.uhd, 60));
        pip.setOnClickListener(v -> {
            cam.setPip(!cam.pip);
            onMessage(cam.pip ? "Dual video off" : "Dual video: front and back together");
        });
        modeVideo.setOnClickListener(v -> setMode(Cam.VIDEO));
        modePhoto.setOnClickListener(v -> setMode(Cam.PHOTO));
        proPanel = new ProPanel(findViewById(R.id.proPanel), cam);
        modePro.setOnClickListener(v -> togglePro());
        modeNight.setOnClickListener(v -> setMode(Cam.NIGHT));
        findViewById(R.id.modePortrait).setOnClickListener(v -> setMode(Cam.PORTRAIT));
        ((SeekBar) findViewById(R.id.fSlider)).setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                cam.fNumber = Portrait.STOPS[p];
                fLabel.setText("f/" + fmt(Portrait.STOPS[p]));
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        modeMore.setOnClickListener(v -> showMore(morePanel.getVisibility() != View.VISIBLE));
        moreTile("DUAL\nVIDEO", R.drawable.ic_pip, () -> {
            setMode(Cam.VIDEO);
            cam.setPip(true);
            onMessage("Dual video: front and back together");
        });
        moreTile("SCAN", R.drawable.ic_scan, () -> startActivity(new Intent(this, ScanActivity.class)));
        moreTile("PANORAMA", R.drawable.ic_pano, () -> startActivity(new Intent(this, PanoramaActivity.class)));
        moreTile("TIMELAPSE", R.drawable.ic_lapse, () -> setMode(Cam.TIMELAPSE));
        moreTile("SLOW\nMOTION", R.drawable.ic_slowmo, () -> setMode(Cam.SLOWMO));
        moreTile("TILT-SHIFT", R.drawable.ic_tilt, () -> setMode(Cam.TILT));
        moreTile("LONG\nEXPOSURE", R.drawable.ic_long, () -> setMode(Cam.LONG_EXP));
        smoothZoom = moreTile("SMOOTH\nZOOM", R.drawable.ic_lenses, () -> {
            boolean on = !cam.lensPair;
            cam.setLensPair(on);
            getPreferences(MODE_PRIVATE).edit().putBoolean("lensPair", on).apply();
            onMessage(on ? "Smooth lens zoom at 60 fps on, uses more power" : "Smooth lens zoom off, saves power");
            refresh();
        });
        ((View) smoothZoom.getParent()).setContentDescription("Smooth lens zoom at 60 fps (uses more power)");
        wideTeleTile = moreTile("WIDE +\nTELE", R.drawable.ic_wide_tele, () -> {
            boolean on = !cam.dualLens;
            if (on) setMode(Cam.VIDEO);
            cam.setDualLens(on);
            onMessage(on ? "Ultrawide and tele: two clips at once" : "Wide and tele off");
        });
        ((View) wideTeleTile.getParent()).setContentDescription("Record ultrawide and tele at once, a clip each");
        trackTile = moreTile("TRACK", R.drawable.ic_track, () -> {
            boolean on = !cam.track;
            cam.setTrack(on);
            getPreferences(MODE_PRIVATE).edit().putBoolean("track", on).apply();
            onMessage(on ? "Tracking: video frames and follows the main face" : "Tracking off");
        });
        ((View) trackTile.getParent()).setContentDescription("Video follows the main face");
        qualityTile = moreTile("QUALITY", R.drawable.ic_quality, () -> {
            if (cam.recording) return;
            cam.quality = (cam.quality + 1) % Cam.QUALITY.length;
            getPreferences(MODE_PRIVATE).edit().putInt("quality", cam.quality).apply();
            onMessage(new String[]{"Highest bitrate, best detail", "Standard bitrate, about 60% of the size",
                    "Small files, about 30% of the size"}[cam.quality]);
            refresh();
        });
        codecTile = moreTile("CODEC", R.drawable.ic_codec, () -> {
            if (cam.recording) return;
            cam.avc = !cam.avc;
            getPreferences(MODE_PRIVATE).edit().putBoolean("avc", cam.avc).apply();
            onMessage(cam.avc ? "H.264: plays everywhere, bigger files" : "HEVC: smaller files at the same quality");
            refresh();
        });
        hdrTile = moreTile("HDR", R.drawable.ic_hdr, () -> {
            boolean on = !cam.hdr;
            cam.setHdr(on);
            getPreferences(MODE_PRIVATE).edit().putBoolean("hdr", on).apply();
            onMessage(on ? "HDR video on: 10-bit HLG on the back camera" : "HDR video off");
            refresh();
        });
        ((View) hdrTile.getParent()).setContentDescription("HDR video, 10-bit HLG");
        flatTile = moreTile("FLAT", R.drawable.ic_flat, () -> {
            boolean on = !cam.flat;
            cam.setFlat(on);
            getPreferences(MODE_PRIVATE).edit().putBoolean("flat", on).apply();
            onMessage(on ? "Flat profile: low contrast for grading (not with HDR)" : "Flat profile off");
            refresh();
        });
        ((View) flatTile.getParent()).setContentDescription("Flat colour profile for video");
        windTile = moreTile("WIND", R.drawable.ic_mic, () -> {
            cam.wind = !cam.wind;
            getPreferences(MODE_PRIVATE).edit().putBoolean("wind", cam.wind).apply();
            onMessage(cam.wind ? "Wind filter: cuts rumble below 120 Hz after each clip" : "Wind filter off");
            refresh();
        });
        ((View) windTile.getParent()).setContentDescription("Wind noise filter for video sound");
        micTile = moreTile("MIC", R.drawable.ic_mic, () -> {
            if (cam.recording) return;
            cam.micType = nextMic(cam.micType);
            getPreferences(MODE_PRIVATE).edit().putInt("mic", cam.micType).apply();
            onMessage("Microphone: " + micLabel(cam.micType));
            refresh();
        });
        ((View) micTile.getParent()).setContentDescription("Microphone for video");
        scopeTiles();
        moreTile("SETTINGS", R.drawable.ic_settings, () -> startActivity(new Intent(this, SettingsActivity.class)));
        paused = findViewById(R.id.paused);
        if (cam.nightCap == null) modeNight.setVisibility(View.GONE);
        ultra.setOnClickListener(v -> cam.setUltraRes(!cam.ultraRes));
        raw.setOnClickListener(v -> {
            boolean on = !cam.raw;
            cam.setRaw(on);
            getPreferences(MODE_PRIVATE).edit().putBoolean("raw", on).apply();
            onMessage(on ? "RAW: a DNG with each photo" : "RAW off");
        });
        for (int i = 0; i < pills.length; i++) {
            int k = i;
            pills[i].setOnClickListener(v -> tapPill(k));
        }
        shutter.setOnClickListener(v -> pressShutter());
        // Hold in Photo: a burst until release. Not taken (other modes, timer): the release is a normal click.
        shutter.setOnLongClickListener(v -> startBurst());
        shutter.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) stopBurst();
            return false; // the click and long-click still run
        });
        switchCam.setOnClickListener(v -> { // also mid-recording: the clip carries on
            switchCam.animate().rotationBy(180).setDuration(300).start();
            zoom = 1f;
            ev = 0;
            if (!cam.recording) coverPreview();
            evBase = null;
            overlay.setLocked(false);
            cam.switchCamera();
            cam.setEv(0);
            refresh();
        });
        gallery.setOnClickListener(v -> {
            if (!cam.recording) startActivity(new Intent(this, GalleryActivity.class));
        });
        setupGestures();

        orientation = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int deg) {
                if (deg == ORIENTATION_UNKNOWN) return;
                int snapped = ((deg + 45) / 90 * 90) % 360;
                if (snapped == cam.deviceDeg) return;
                cam.deviceDeg = snapped;
                float r = -snapped;
                if (r < -180) r += 360;
                for (View v : rotating) v.animate().rotation(r).setDuration(250).start();
            }
        };

        loadLastCapture();
        refresh();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadLastCapture(); // scan and panorama save from their own screens
        // Settings may have changed on the settings screen.
        android.content.SharedPreferences p = getPreferences(MODE_PRIVATE);
        cam.soundVolume = SettingsActivity.VOLUMES[p.getInt("sound", 2)];
        volumeKeys = p.getBoolean("volumeKeys", true);
        overlay.grid = p.getBoolean("grid", true);
        overlay.level = overlay.grid && p.getBoolean("level", false);
        overlay.invalidate();
        refresh();
        wake();
    }

    /** Back from the idle pause or from the background: camera on, idle timer armed. */
    private void wake() {
        asleep = false;
        paused.setVisibility(View.GONE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        orientation.enable();
        overlay.sense(true);
        lastInput = SystemClock.uptimeMillis();
        main.removeCallbacks(idleCheck);
        main.postDelayed(idleCheck, IDLE_MS);
        cam.locate(getPreferences(MODE_PRIVATE).getBoolean("location", false));
        if (granted(Manifest.permission.CAMERA)) {
            cam.audio = granted(Manifest.permission.RECORD_AUDIO);
            cam.start();
        } else if (!askedPermissions) {
            askedPermissions = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(idleCheck);
        orientation.disable();
        overlay.sense(false);
        keyHeld = false; // a key or finger let go while paused never reports its release
        stopBurst();
        cam.stop();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (granted(Manifest.permission.CAMERA)) {
            cam.audio = granted(Manifest.permission.RECORD_AUDIO);
            cam.start();
        } else {
            Toast.makeText(this, "Ccam needs camera access", Toast.LENGTH_LONG).show();
        }
    }

    /** One check per minute at most; never pauses mid-recording, mid-countdown or mid night/long exposure shot. */
    private void idleCheck() {
        long left = lastInput + IDLE_MS - SystemClock.uptimeMillis();
        if (left > 0 || cam.recording || countdown > 0 || cam.busy()) {
            main.postDelayed(idleCheck, left > 0 ? left : IDLE_MS);
            return;
        }
        // Portrait blur runs on its own thread after the shot, so closing the camera can't cut it.
        asleep = true;
        cam.stop(); // closes every camera and the GL stage
        orientation.disable();
        overlay.sense(false);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // the screen may time out too
        paused.setVisibility(View.VISIBLE);
    }

    // Any touch or key counts as use. While paused it only wakes the camera; the rest of that gesture is dropped.
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (asleep || swallow) {
            if (asleep && a == MotionEvent.ACTION_DOWN) wake();
            swallow = a != MotionEvent.ACTION_UP && a != MotionEvent.ACTION_CANCEL;
            return true;
        }
        lastInput = SystemClock.uptimeMillis();
        return super.dispatchTouchEvent(e);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (asleep) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) wake();
            return true;
        }
        lastInput = SystemClock.uptimeMillis();
        return super.dispatchKeyEvent(e);
    }

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    // Volume (unless turned off in Settings) and camera keys work as the shutter, like the stock app.
    private boolean volumeKeys = true;
    // A shutter key is down where a burst can run: the photo waits for the release, a hold bursts.
    private boolean keyHeld;

    private boolean shutterKey(int code) {
        boolean volume = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN;
        return volume && volumeKeys || code == KeyEvent.KEYCODE_CAMERA;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (shutterKey(code)) {
            if (e.getRepeatCount() == 0) {
                if (cam.canBurst() && timerSec == 0) keyHeld = true;
                else pressShutter();
            } else if (keyHeld && !bursting
                    && e.getEventTime() - e.getDownTime() >= android.view.ViewConfiguration.getLongPressTimeout()) {
                startBurst();
            }
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (shutterKey(code)) {
            if (keyHeld) {
                keyHeld = false;
                if (bursting) stopBurst();
                else pressShutter();
            }
            return true;
        }
        return super.onKeyUp(code, e);
    }

    private boolean bursting;

    /** Shutter held: burst in Photo mode. False where it can't run, so the release takes a normal photo. */
    private boolean startBurst() {
        if (bursting || !cam.canBurst() || timerSec > 0 || countdown > 0) return false;
        bursting = true;
        shutter.animate().scaleX(0.85f).scaleY(0.85f).setDuration(80).start();
        cam.burst(true);
        return true;
    }

    private void stopBurst() {
        if (!bursting) return;
        bursting = false;
        shutter.animate().scaleX(1f).scaleY(1f).setDuration(80).start();
        cam.burst(false);
    }

    // ---- surface ---------------------------------------------------------------------

    @Override
    public void surfaceCreated(SurfaceHolder h) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int fmt, int w, int ht) {
        cam.setSurface(h.getSurface(), w, ht);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        cam.clearSurface();
    }

    // ---- engine callbacks (main thread) ----------------------------------------------

    @Override
    public void onPreviewSize(Size s, boolean gl) {
        android.view.ViewGroup root = (android.view.ViewGroup) frame.getParent();
        android.transition.TransitionManager.beginDelayedTransition(root, new android.transition.ChangeBounds()
                .setDuration(240).setInterpolator(new android.view.animation.DecelerateInterpolator()));
        if (!frame.setRatio((float) s.getWidth() / s.getHeight())) android.transition.TransitionManager.endTransitions(root);
        // GL draws it upright portrait; a camera writes landscape buffers and the system rotates them.
        if (gl) preview.getHolder().setFixedSize(s.getHeight(), s.getWidth());
        else preview.getHolder().setFixedSize(s.getWidth(), s.getHeight());
    }

    @Override
    public void onRecording(boolean on) {
        recStart = SystemClock.elapsedRealtime();
        recTime.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) tick();
        refresh();
    }

    private void tick() {
        if (!cam.recording) return;
        long s = (SystemClock.elapsedRealtime() - recStart) / 1000;
        recTime.setText(String.format(Locale.US, "●  %02d:%02d", s / 60, s % 60) + levelBar(cam.audioLevel()));
        main.postDelayed(this::tick, 100);
    }

    /** Live input level as 12 segments over -60..0 dBFS; empty when the clip has no sound. */
    static String levelBar(int peak) {
        if (peak <= 0) return "";
        double db = 20 * Math.log10(peak / 32767.0);
        int n = (int) Math.round(Math.max(0, Math.min(1, (db + 60) / 60)) * 12);
        return "  " + "▮".repeat(n) + "▯".repeat(12 - n);
    }

    /** The next microphone choice: Android's choice, then each connected input type. */
    private int nextMic(int type) {
        int k = 0;
        for (int i = 0; i < Cam.MIC_TYPES.length; i++) if (Cam.MIC_TYPES[i] == type) k = i + 1;
        for (int i = k; i < Cam.MIC_TYPES.length; i++) if (cam.micDevice(Cam.MIC_TYPES[i]) != null) return Cam.MIC_TYPES[i];
        return 0;
    }

    private static String micLabel(int type) {
        for (int i = 0; i < Cam.MIC_TYPES.length; i++) if (Cam.MIC_TYPES[i] == type) return Cam.MIC_NAMES[i];
        return "AUTO";
    }

    @Override
    public void onSaved(Uri uri, String mime) {
        showThumb(uri);
    }

    @Override
    public void onMessage(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onSettingsChanged() {
        refresh();
    }

    // ---- UI actions ------------------------------------------------------------------

    private void pressShutter() {
        shutter.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80)
                .withEndAction(() -> shutter.animate().scaleX(1f).scaleY(1f).setDuration(80).start()).start();
        if (cam.video || timerSec == 0) {
            cam.shutter();
            return;
        }
        if (countdown > 0) { // a second press cancels the timer
            countdown = 0;
            onHint(null);
            return;
        }
        countdown = timerSec;
        tickTimer();
    }

    private void tickTimer() {
        if (countdown <= 0) return;
        onHint(String.valueOf(countdown));
        main.postDelayed(() -> {
            if (countdown <= 0) return;
            if (--countdown == 0) {
                onHint(null);
                cam.shutter();
            } else {
                tickTimer();
            }
        }, 1000);
    }

    private Integer evBase; // exposure before the current tap's drag, restored by the next tap

    private void lockFocus(boolean on) {
        cam.setLock(on);
        overlay.setLocked(on);
    }

    private void setMode(int m) {
        showMore(false);
        if (cam.recording || cam.mode == m) return;
        evBase = null;
        overlay.setLocked(false);
        coverPreview();
        zoom = 1f;
        ev = 0;
        cam.setEv(0);
        cam.setMode(m);
    }

    /** PRO adds manual controls on top of VIDEO or PHOTO; from NIGHT it goes back to PHOTO with them. */
    private void togglePro() {
        if (cam.recording) return;
        // From any other mode, PRO lands in PHOTO with the controls on.
        boolean other = cam.mode != Cam.PHOTO && cam.mode != Cam.VIDEO;
        if (other) setMode(Cam.PHOTO);
        cam.pro.on = other || !cam.pro.on;
        cam.updatePro();
        refresh();
    }

    @Override
    public void onHint(String text) {
        hint.setText(text);
        hint.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private View formatPanel;
    private TextView[] fmtOptions; // FHD, 4K, 30, 60

    /** "30" over a small "FPS", as in the stock picker. */
    private static CharSequence fpsLabel(int fps) {
        android.text.SpannableString s = new android.text.SpannableString(fps + "\nFPS");
        s.setSpan(new android.text.style.RelativeSizeSpan(0.55f), s.length() - 3, s.length(), 0);
        return s;
    }

    /** A format from the picker, kept for "remember last used" at launch. */
    private void pickFormat(boolean uhd, int fps) {
        coverPreview();
        cam.setFormat(uhd, fps);
        getPreferences(MODE_PRIVATE).edit().putBoolean("uhd", uhd).putInt("fps", fps).apply();
    }

    private void showFormats(boolean on) {
        on &= !cam.recording;
        if (on == (formatPanel.getVisibility() == View.VISIBLE)) return;
        if (on) showMore(false);
        reveal(formatPanel, on, 8);
    }

    private boolean lensPills() {
        return cam.extraLenses && !cam.front && cam.mode != Cam.SLOWMO; // slow motion: main lens only
    }

    private void tapPill(int i) {
        // Glide the zoom; the engine hands off between lenses (camera 4 at 30 fps, a lens pair at 60).
        if (zoomAnim != null) zoomAnim.cancel();
        zoomAnim = android.animation.ValueAnimator.ofFloat(zoom, PILLS[i]).setDuration(300);
        zoomAnim.addUpdateListener(a -> setZoom((float) a.getAnimatedValue()));
        zoomAnim.start();
    }

    private void setZoom(float z) {
        float[] r = cam.zoomRange();
        zoom = Math.max(r[0], Math.min(r[1], z));
        cam.setZoom(zoom);
        refreshZoom();
    }

    private void setupGestures() {
        float dp = getResources().getDisplayMetrics().density;
        ScaleGestureDetector scale = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                setZoom(zoom * d.getScaleFactor());
                return true;
            }
        });
        GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (morePanel.getVisibility() == View.VISIBLE) { // a tap on the preview closes MORE
                    showMore(false);
                    return true;
                }
                // A new spot starts fresh: drop the lock and any exposure the last drag set.
                if (evBase != null) cam.setEv(evBase);
                ev = evBase != null ? evBase : cam.ev; // the PRO panel may have changed it
                evBase = null;
                lockFocus(false);
                cam.focusAt(e.getX() / frame.getWidth(), e.getY() / frame.getHeight());
                overlay.showFocus(e.getX(), e.getY());
                evDrag = 0;
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                // Tap, adjust, then hold: lock focus, exposure and white balance where they are.
                if (morePanel.getVisibility() == View.VISIBLE || scale.isInProgress()) return;
                if (!overlay.focusVisible()) { // held without a tap first: focus there, lock once it settles
                    cam.focusAt(e.getX() / frame.getWidth(), e.getY() / frame.getHeight());
                    overlay.showFocus(e.getX(), e.getY());
                    main.postDelayed(() -> lockFocus(true), 700);
                } else lockFocus(true);
                frame.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                // After a tap, dragging up or down sets exposure, like the stock app's sun slider.
                if (scale.isInProgress() || !overlay.focusVisible() || Math.abs(dy) < Math.abs(dx)) return false;
                if (evBase == null) evBase = ev;
                evDrag += dy;
                int steps = (int) (evDrag / (16 * dp));
                if (steps == 0) return true;
                evDrag -= steps * 16 * dp;
                int[] r = cam.evRange();
                ev = Math.max(r[0], Math.min(r[1], ev + steps));
                cam.setEv(ev);
                overlay.showEv(String.format(Locale.US, "EV %+.1f", ev * cam.evStep()));
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                // Swipe down opens MORE, swipe up closes it (not right after a tap, when dragging sets exposure,
                // unless MORE is open: then a swipe up always closes it).
                boolean open = morePanel.getVisibility() == View.VISIBLE;
                if (Math.abs(vy) > 1000 && Math.abs(vy) > 2 * Math.abs(vx) && (open && vy < 0 || !overlay.focusVisible()) && !cam.recording) {
                    showMore(vy > 0);
                    return true;
                }
                return false;
            }
        });
        frame.setOnTouchListener((v, e) -> {
            if (formatPanel.getVisibility() == View.VISIBLE) { // a touch outside the picker closes it
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) showFormats(false);
                return true;
            }
            scale.onTouchEvent(e);
            if (!scale.isInProgress()) gestures.onTouchEvent(e);
            return true;
        });
    }

    private void refresh() {
        boolean video = cam.video, rec = cam.recording;
        int vis = video ? View.VISIBLE : View.GONE;
        int formats = video && cam.mode != Cam.SLOWMO ? View.VISIBLE : View.GONE; // slow motion: its own chip, no EIS, no inset
        torch.setVisibility(cam.mode == Cam.NIGHT ? View.GONE : View.VISIBLE);
        stab.setVisibility(formats);
        format.setVisibility(formats);
        torch.setImageResource(video ? (cam.torch ? R.drawable.ic_flash_on : R.drawable.ic_flash_off)
                : cam.flash == 1 ? R.drawable.ic_flash_auto : cam.flash == 2 ? R.drawable.ic_flash_on : R.drawable.ic_flash_off);
        timer.setVisibility(!video && cam.mode != Cam.LONG_EXP ? View.VISIBLE : View.GONE);
        timer.setText("TIMER\n" + (timerSec == 0 ? "OFF" : timerSec + "s"));
        timer.setTextColor(timerSec != 0 ? ACCENT : 0xFFFFFFFF);
        stab.setImageResource(cam.stab ? R.drawable.ic_stab_on : R.drawable.ic_stab_off);
        grid.setAlpha(overlay.grid ? 1f : 0.5f);
        if (overlay.level) grid.setColorFilter(ACCENT); // accent tint marks grid + level
        else grid.clearColorFilter();
        pip.setVisibility(formats);
        pip.setAlpha(cam.pip ? 1f : 0.5f);
        String f = (cam.uhd ? "4K" : "FHD") + "\n" + cam.fps;
        if (cam.hdr) { // a small accent HDR line under the format
            android.text.SpannableString s = new android.text.SpannableString(f + "\nHDR");
            s.setSpan(new android.text.style.ForegroundColorSpan(ACCENT), f.length() + 1, s.length(), 0);
            s.setSpan(new android.text.style.RelativeSizeSpan(0.75f), f.length() + 1, s.length(), 0);
            format.setText(s);
        } else {
            format.setText(f);
        }
        int on = ACCENT, off = 0xFFFFFFFF;
        fmtOptions[0].setTextColor(cam.uhd ? off : on);
        fmtOptions[1].setTextColor(cam.uhd ? on : off);
        fmtOptions[2].setTextColor(cam.fps == 60 ? off : on);
        fmtOptions[3].setTextColor(cam.fps == 60 ? on : off);
        if (rec || formats != View.VISIBLE) showFormats(false);
        // Settings that rebuild the session are locked while recording.
        for (View v : new View[]{stab, format}) v.setAlpha(rec ? 0.35f : 1f);
        boolean night = cam.mode == Cam.NIGHT;
        styleMode(modeVideo, cam.mode == Cam.VIDEO);
        styleMode(modePhoto, cam.mode == Cam.PHOTO);
        styleMode(modePro, cam.pro.on && !night);
        styleMode(modeNight, night);
        styleMode(findViewById(R.id.modePortrait), cam.mode == Cam.PORTRAIT);
        fBar.setVisibility(cam.mode == Cam.PORTRAIT ? View.VISIBLE : View.GONE);
        // A MORE mode takes the MORE slot's highlight and name, like the stock app.
        int m = cam.mode;
        boolean more = m == Cam.TIMELAPSE || m == Cam.TILT || m == Cam.LONG_EXP || m == Cam.SLOWMO;
        styleMode(modeMore, more);
        modeMore.setText(m == Cam.TIMELAPSE ? "TIMELAPSE" : m == Cam.TILT ? "TILT-SHIFT" : m == Cam.LONG_EXP ? "LONG EXPOSURE"
                : m == Cam.SLOWMO ? "SLOW MOTION" : "MORE");
        fx.refresh();
        Bundle info = cam.info();
        refreshUltra();
        zoomBar.setVisibility(night || cam.dualLens ? View.INVISIBLE : View.VISIBLE);
        proPanel.sync();
        switchCam.setVisibility(night ? View.INVISIBLE : View.VISIBLE);
        modes.setVisibility(rec ? View.INVISIBLE : View.VISIBLE);
        shutter.setImageResource(!video ? R.drawable.shutter_photo
                : rec ? R.drawable.shutter_stop : R.drawable.shutter_video);
        smoothZoom.setText(cam.lensPair ? "SMOOTH ZOOM\nON" : "SMOOTH ZOOM\nOFF");
        smoothZoom.setTextColor(cam.lensPair ? ACCENT : 0xFFFFFFFF);
        qualityTile.setText("QUALITY\n" + Cam.QUALITY[cam.quality]);
        codecTile.setText(cam.avc ? "CODEC\nH.264" : "CODEC\nHEVC");
        flatTile.setText(cam.flat ? "FLAT\nON" : "FLAT\nOFF");
        flatTile.setTextColor(cam.flat ? ACCENT : 0xFFFFFFFF);
        windTile.setText(cam.wind ? "WIND\nON" : "WIND\nOFF");
        windTile.setTextColor(cam.wind ? ACCENT : 0xFFFFFFFF);
        micTile.setText("MIC\n" + micLabel(cam.micType));
        micTile.setTextColor(cam.micType != 0 ? ACCENT : 0xFFFFFFFF);
        hdrTile.setText(cam.hdr ? "HDR\nON" : "HDR\nOFF");
        wideTeleTile.setText(cam.dualLens ? "WIDE + TELE\nON" : "WIDE + TELE\nOFF");
        wideTeleTile.setTextColor(cam.dualLens ? ACCENT : 0xFFFFFFFF);
        trackTile.setText(cam.track ? "TRACK\nON" : "TRACK\nOFF");
        trackTile.setTextColor(cam.track ? ACCENT : 0xFFFFFFFF);
        hdrTile.setTextColor(cam.hdr ? ACCENT : 0xFFFFFFFF);
        refreshScopes();
        zoom = cam.zoomGoal(); // mid lens pair change the camera is still at the old zoom
        refreshZoom();
    }

    private void showMore(boolean on) {
        on &= !cam.recording;
        if (on == (morePanel.getVisibility() == View.VISIBLE)) return;
        ImageView blur = findViewById(R.id.moreBlur);
        if (on) {
            if (formatPanel != null) showFormats(false);
            blurPreview(blur);
        }
        reveal(morePanel, on, 12);
        reveal(blur, on, 0);
    }

    /** Subtle open and close: fade with a short slide (dy dp down when opening) and a slight scale. */
    private void reveal(View v, boolean on, int dy) {
        float d = dy * getResources().getDisplayMetrics().density;
        v.animate().cancel();
        if (on) {
            v.setAlpha(0f);
            v.setTranslationY(-d);
            v.setScaleX(dy == 0 ? 1f : 0.97f);
            v.setScaleY(dy == 0 ? 1f : 0.97f);
            v.setVisibility(View.VISIBLE);
            v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).withEndAction(null).start();
        } else if (v.getVisibility() == View.VISIBLE) {
            v.animate().alpha(0f).translationY(-d * 0.5f).setDuration(160)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator())
                    .withEndAction(() -> v.setVisibility(View.GONE)).start();
        }
    }

    /** Copies the current preview frame, small, into v and blurs it (PixelCopy reads a SurfaceView). */
    private final Runnable uncover = () -> reveal(findViewById(R.id.modeCover), false, 0);

    /** Holds the last frame, blurred, over the preview until the next session runs (onStreaming), so a switch fades. */
    private void coverPreview() {
        ImageView c = findViewById(R.id.modeCover);
        main.removeCallbacks(uncover);
        if (c.getVisibility() != View.VISIBLE) {
            blurPreview(c);
            c.animate().cancel();
            c.setTranslationY(0f);
            c.setAlpha(0f);
            c.setVisibility(View.VISIBLE);
            c.animate().alpha(1f).setDuration(90).start();
        }
        main.postDelayed(uncover, 2500); // never left up if no session follows
    }

    @Override
    public void onStreaming() {
        main.removeCallbacks(uncover);
        if (findViewById(R.id.modeCover).getVisibility() == View.VISIBLE) main.postDelayed(uncover, 220); // the first frames land meanwhile
    }

    private void blurPreview(ImageView v) {
        int w = preview.getWidth() / 4, h = preview.getHeight() / 4;
        v.setImageDrawable(null);
        v.setBackgroundColor(0xCC000000); // until the copy lands, or if it fails
        if (w <= 0 || h <= 0 || !preview.getHolder().getSurface().isValid()) return;
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            android.view.PixelCopy.request(preview, bmp, r -> {
                if (r != android.view.PixelCopy.SUCCESS) return;
                v.setImageBitmap(bmp);
                v.setColorFilter(0x59000000, android.graphics.PorterDuff.Mode.SRC_ATOP); // a little darker for the labels
            }, main);
        } catch (IllegalArgumentException e) {
            // no buffer yet: the dark fill stays
        }
        v.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(40, 40, android.graphics.Shader.TileMode.CLAMP));
    }

    /** A MORE panel tile: round dark icon with a label under it. Returns the label. */
    private TextView moreTile(String label, int icon, Runnable action) {
        float dp = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout tile = new android.widget.LinearLayout(this);
        tile.setOrientation(android.widget.LinearLayout.VERTICAL);
        tile.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        tile.setPadding(0, (int) (4 * dp), 0, (int) (4 * dp));
        tile.setMinimumWidth((int) (88 * dp)); // four columns fit the width; a fixed width keeps them even
        ImageView i = new ImageView(this);
        i.setImageResource(icon);
        i.setBackgroundResource(R.drawable.circle_dark);
        int pad = (int) (14 * dp);
        i.setPadding(pad, pad, pad, pad);
        tile.addView(i, new android.widget.LinearLayout.LayoutParams((int) (56 * dp), (int) (56 * dp)));
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(11);
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(0, (int) (6 * dp), 0, 0);
        tile.addView(t);
        tile.setContentDescription(label.replace('\n', ' '));
        tile.setOnClickListener(v -> {
            showMore(false);
            action.run();
        });
        morePanel.addView(tile);
        return t;
    }

    // ---- focus peaking, zebras, histogram (see Scopes) ----------------------------------

    private Scopes scopes;
    private final TextView[] scopeTile = new TextView[Scopes.NAMES.length];

    /** A MORE tile for each scope, saved like the other settings. */
    private void scopeTiles() {
        scopes = findViewById(R.id.scopes);
        scopes.watch(preview);
        String[] msg = {"Focus peaking: in-focus edges in red", "Zebras: stripes on clipped highlights",
                "Histogram: brightness spread, top left"};
        for (int i = 0; i < scopeTile.length; i++) {
            int k = i;
            scopes.on[k] = getPreferences(MODE_PRIVATE).getBoolean(Scopes.KEYS[k], false);
            scopeTile[k] = moreTile(Scopes.NAMES[k], Scopes.ICONS[k], () -> {
                scopes.on[k] = !scopes.on[k];
                getPreferences(MODE_PRIVATE).edit().putBoolean(Scopes.KEYS[k], scopes.on[k]).apply();
                onMessage(scopes.on[k] ? msg[k] + (cam.video || cam.pro.on ? "" : ", in video and Pro") : Scopes.NAMES[k] + " off");
                refresh();
            });
        }
    }

    private void refreshScopes() {
        if (scopes == null) return; // before onCreate made the tiles
        for (int i = 0; i < scopeTile.length; i++) {
            scopeTile[i].setText(Scopes.NAMES[i] + (scopes.on[i] ? "\nON" : "\nOFF"));
            scopeTile[i].setTextColor(scopes.on[i] ? ACCENT : 0xFFFFFFFF);
        }
        scopes.setActive(cam.video || cam.pro.on);
    }

    private TextView centred;

    private void styleMode(TextView t, boolean selected) {
        t.setTextColor(selected ? ACCENT : 0xFFFFFFFF);
        t.setBackgroundResource(selected ? R.drawable.mode_selected : 0);
        // Glide a newly selected mode to the centre, once: re-scrolling on every refresh swallowed taps on the bar.
        if (selected && t != centred && t.getWidth() > 0) {
            centred = t;
            ((android.widget.HorizontalScrollView) modes).smoothScrollTo(t.getLeft() + t.getWidth() / 2 - modes.getWidth() / 2, 0);
        }
    }

    /** Highlight the pill at or below the current zoom; it shows the real zoom, e.g. "1.4x". */
    /** The 50M / 10M chip depends on the zoom (the telephoto's own camera from 3x). */
    private void refreshUltra() {
        ultra.setVisibility(cam.mode == Cam.PHOTO && !cam.front && cam.ultraAvailable(zoom) ? View.VISIBLE : View.GONE);
        ultra.setText(cam.ultraLabel(zoom));
        ultra.setTextColor(cam.ultraRes ? ACCENT : 0xFFFFFFFF);
        raw.setVisibility(cam.rawAvailable() ? View.VISIBLE : View.GONE);
        raw.setTextColor(cam.raw ? ACCENT : 0xFFFFFFFF);
        // MACRO: shown where it can work; accent while the ultrawide stands in, dim when off.
        int mm = cam.macroMode;
        macro.setVisibility(cam.macroAllowed() || cam.macro() ? View.VISIBLE : View.GONE);
        macro.setText(mm == Cam.MACRO_OFF ? "MACRO\nOFF" : mm == Cam.MACRO_ON ? "MACRO\nON" : cam.macro() ? "MACRO" : "MACRO\nAUTO");
        macro.setTextColor(cam.macro() ? ACCENT : 0xFFFFFFFF);
        macro.setAlpha(mm == Cam.MACRO_OFF ? 0.5f : 1f);
    }

    private void refreshZoom() {
        refreshUltra();
        boolean extra = lensPills();
        float effective = zoom; // the engine's zoom is relative to the main lens
        int active = extra ? 0 : 1;
        for (int i = 0; i < pills.length; i++) {
            if ((extra || i > 0) && effective >= PILLS[i] - 0.05f) active = i;
        }
        for (int i = 0; i < pills.length; i++) {
            TextView p = pills[i];
            p.setVisibility(i == 0 && !extra ? View.GONE : View.VISIBLE);
            boolean on = i == active;
            p.setBackgroundResource(on ? R.drawable.pill_selected : 0);
            p.setTextColor(on ? ACCENT : 0xFFFFFFFF);
            p.setText(on ? fmt(effective) + "x" : fmt(PILLS[i]));
        }
    }

    private static String fmt(float z) {
        return Math.abs(z - Math.round(z)) < 0.05f ? String.valueOf(Math.round(z)) : String.format(Locale.US, "%.1f", z);
    }

    // ---- gallery ---------------------------------------------------------------------

    private void loadLastCapture() {
        io.execute(() -> {
            // Without media read permission this only sees Ccam's own captures, which is what we want.
            Uri files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String[] cols = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE};
            Bundle q = new Bundle();
            q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,3) AND "
                    + MediaStore.Files.FileColumns.OWNER_PACKAGE_NAME + "=?");
            q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{getPackageName()});
            q.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.Files.FileColumns.DATE_ADDED + " DESC");
            q.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
            try (Cursor c = getContentResolver().query(files, cols, q, null)) {
                if (c == null || !c.moveToFirst()) {
                    main.post(() -> gallery.setImageDrawable(null)); // the last one was deleted in the gallery
                    return;
                }
                boolean isVideo = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                Uri base = isVideo ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                Uri uri = ContentUris.withAppendedId(base, c.getLong(0));
                String mime = isVideo ? "video/mp4" : "image/jpeg";
                main.post(() -> onSaved(uri, mime));
            } catch (Exception ignored) {
                // No thumbnail is fine.
            }
        });
    }

    private void showThumb(Uri uri) {
        io.execute(() -> {
            try {
                Bitmap b = getContentResolver().loadThumbnail(uri, new Size(192, 192), null);
                main.post(() -> gallery.setImageBitmap(b));
            } catch (Exception ignored) {
            }
        });
    }
}
