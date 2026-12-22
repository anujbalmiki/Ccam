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
    // Moment: classic focal lengths (35 mm equivalent; the main lens is 24 mm) as zoom stops.
    private static final int[] MOMENT_MM = {24, 35, 50, 85};

    private float stop(int i) {
        return cam.moment ? MOMENT_MM[i] / 24f : PILLS[i];
    }
    private static final long IDLE_MS = 60_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Cam cam;
    private AspectFrame frame;
    private SurfaceView preview;
    private Overlay overlay;
    private ImageView torch, sheetButton, shutter, gallery, switchCam;
    private TextView format, recTime, modeVideo, modePhoto, modePro, modeNight, modeMore, macroBadge, hint;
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
    private TextView wideTeleTile;
    private QuickSheet sheet;
    private View sheetPanel;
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
        sheetButton = findViewById(R.id.sheetButton);
        sheetPanel = findViewById(R.id.quickSheet);
        macroBadge = findViewById(R.id.macroBadge);
        format = findViewById(R.id.format);
        recTime = findViewById(R.id.recTime);
        modes = findViewById(R.id.modes);
        modeVideo = findViewById(R.id.modeVideo);
        modePhoto = findViewById(R.id.modePhoto);
        modePro = findViewById(R.id.modePro);
        modeNight = findViewById(R.id.modeNight);
        modeMore = findViewById(R.id.modeMore);
        morePanel = findViewById(R.id.morePanel);
        hint = findViewById(R.id.hint);
        zoomBar = findViewById(R.id.zoomBar);
        dial = findViewById(R.id.zoomDial);
        dial.setAnchor(zoomBar);
        fBar = findViewById(R.id.fBar);
        fLabel = findViewById(R.id.fLabel);
        shutter = findViewById(R.id.shutter);
        gallery = findViewById(R.id.gallery);
        switchCam = findViewById(R.id.switchCam);
        pills = new TextView[]{findViewById(R.id.z0), findViewById(R.id.z1), findViewById(R.id.z2), findViewById(R.id.z3)};
        rotating = new View[]{torch, sheetButton, format, gallery, switchCam, pills[0], pills[1], pills[2], pills[3]};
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
        cam.blurStyle = getPreferences(MODE_PRIVATE).getInt("blur", Portrait.ROUND) % Portrait.STYLES.length;
        int launch = getPreferences(MODE_PRIVATE).getInt("format", 0); // 0: the last used, else FHD30, FHD60, 4K30, 4K60
        cam.uhd = launch == 0 ? getPreferences(MODE_PRIVATE).getBoolean("uhd", true) : launch >= 3;
        cam.fps = launch == 0 ? getPreferences(MODE_PRIVATE).getInt("fps", 60) : launch % 2 == 0 ? 60 : 30;
        fx = new EffectModes(this, cam);
        preview.getHolder().addCallback(this);

        torch.setOnClickListener(v -> {
            if (cam.video) cam.setTorch(!cam.torch);
            else cam.setFlash((cam.flash + 1) % 3);
        });
        sheetButton.setOnClickListener(v -> showSheet(sheetPanel.getVisibility() != View.VISIBLE));
        format.setOnClickListener(v -> showFormats(formatPanel.getVisibility() != View.VISIBLE));
        formatPanel = findViewById(R.id.formatPanel);
        fmtOptions = new TextView[]{findViewById(R.id.fmtFhd), findViewById(R.id.fmtUhd), findViewById(R.id.fmt30), findViewById(R.id.fmt60)};
        fmtOptions[2].setText(fpsLabel(30));
        fmtOptions[3].setText(fpsLabel(60));
        fmtOptions[0].setOnClickListener(v -> pickFormat(false, cam.fps));
        fmtOptions[1].setOnClickListener(v -> pickFormat(true, cam.fps));
        fmtOptions[2].setOnClickListener(v -> pickFormat(cam.uhd, 30));
        fmtOptions[3].setOnClickListener(v -> pickFormat(cam.uhd, 60));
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
        // MORE holds modes only; settings live in the quick settings sheet.
        moreTile("Dual video", R.drawable.ic_pip, () -> {
            setMode(Cam.VIDEO);
            cam.setPip(true);
            onMessage("Dual video: front and back together");
        });
        wideTeleTile = moreTile("Wide + tele", R.drawable.ic_wide_tele, () -> {
            boolean on = !cam.dualLens;
            if (on) setMode(Cam.VIDEO);
            cam.setDualLens(on);
            onMessage(on ? "Ultrawide and tele: two clips at once" : "Wide and tele off");
        });
        ((View) wideTeleTile.getParent()).setContentDescription("Record ultrawide and tele at once, a clip each");
        moreTile("Stage", R.drawable.ic_stage, () -> {
            if (cam.mode != Cam.VIDEO) setMode(Cam.PHOTO);
            cam.setStage(true);
            onMessage("Stage: tele, metered for the lit centre");
        });
        moreTile("Moment", R.drawable.ic_moment, () -> {
            setMode(Cam.PHOTO);
            cam.setMoment(true);
            onMessage("Moment: 24, 35, 50 and 85 mm, snap focus in quick settings");
        });
        moreTile("Panorama", R.drawable.ic_pano, () -> launch(PanoramaActivity.class));
        moreTile("Scan", R.drawable.ic_scan, () -> launch(ScanActivity.class));
        moreTile("Time-lapse", R.drawable.ic_lapse, () -> setMode(Cam.TIMELAPSE));
        moreTile("Slow motion", R.drawable.ic_slowmo, () -> setMode(Cam.SLOWMO));
        moreTile("Tilt-shift", R.drawable.ic_tilt, () -> setMode(Cam.TILT));
        moreTile("Long exposure", R.drawable.ic_long, () -> setMode(Cam.LONG_EXP));
        scopes = findViewById(R.id.scopes);
        scopes.watch(preview);
        for (int k = 0; k < Scopes.KEYS.length; k++) scopes.on[k] = getPreferences(MODE_PRIVATE).getBoolean(Scopes.KEYS[k], false);
        buildSheet();
        paused = findViewById(R.id.paused);
        if (cam.nightCap == null) modeNight.setVisibility(View.GONE);
        for (int i = 0; i < pills.length; i++) {
            int k = i;
            pills[i].setOnClickListener(v -> tapPill(k));
            pills[i].setOnTouchListener(pillDrag);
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
            if (!cam.recording) launch(GalleryActivity.class);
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

        setShowWhenLocked(secure());
        loadLastCapture();
        refresh();
    }

    // ---- opened from the lock screen -------------------------------------------------------
    // The camera shortcut on a locked phone sends STILL_IMAGE_CAMERA_SECURE: Ccam then shows over the lock screen,
    // with no earlier photo in the corner, and asks to unlock before anything but the camera opens.

    private boolean secure() {
        return MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE.equals(getIntent().getAction());
    }

    private boolean keyguard() {
        return getSystemService(android.app.KeyguardManager.class).isKeyguardLocked();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        setShowWhenLocked(secure());
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Screen off: don't come back over the lock screen at the next wake.
        if (secure() && !getSystemService(android.os.PowerManager.class).isInteractive()) finish();
    }

    private void launch(Class<?> screen) {
        Intent i = new Intent(this, screen);
        if (!keyguard()) {
            startActivity(i);
            return;
        }
        getSystemService(android.app.KeyguardManager.class).requestDismissKeyguard(this, new android.app.KeyguardManager.KeyguardDismissCallback() {
            @Override
            public void onDismissSucceeded() {
                startActivity(i);
            }
        });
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
        overlay.level = p.getBoolean("level", false);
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
        if (cam.recording) return;
        if (cam.mode == m) { // PHOTO or VIDEO again: out of Stage or Moment
            cam.setStage(false);
            cam.setMoment(false);
            return;
        }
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
        if (on) {
            showMore(false);
            showSheet(false);
        }
        reveal(formatPanel, on, 8);
    }

    private boolean lensPills() {
        return cam.extraLenses && !cam.front && cam.mode != Cam.SLOWMO; // slow motion: main lens only
    }

    private void tapPill(int i) {
        // Glide the zoom; the engine hands off between lenses (camera 4 at 30 fps, a lens pair at 60).
        if (zoomAnim != null) zoomAnim.cancel();
        zoomAnim = android.animation.ValueAnimator.ofFloat(zoom, stop(i)).setDuration(300);
        zoomAnim.addUpdateListener(a -> setZoom((float) a.getAnimatedValue()));
        zoomAnim.start();
    }

    // ---- zoom dial: drag sideways on the pills and the dial turns under the finger (its rim follows it) ----

    private ZoomDial dial;
    private float dragX, dragZoom;
    private boolean dragging;
    private static final float[] DIAL_STOPS = {0.5f, 1, 2, 3, 5, 10, 20, 30, 40, 50}; // a haptic tick when crossing one

    private final View.OnTouchListener pillDrag = (v, e) -> {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragX = e.getRawX();
                dragging = false;
                return false; // the pill still sees a plain tap
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - dragX;
                if (!dragging) {
                    if (Math.abs(dx) < android.view.ViewConfiguration.get(this).getScaledTouchSlop()) return false;
                    dragging = true; // from here the drag is the dial's: the pill gets a cancel, so no click
                    MotionEvent c = MotionEvent.obtain(e);
                    c.setAction(MotionEvent.ACTION_CANCEL);
                    v.onTouchEvent(c);
                    c.recycle();
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    if (zoomAnim != null) zoomAnim.cancel();
                    dragX = e.getRawX();
                    dragZoom = zoom;
                    dx = 0;
                }
                float before = zoom;
                double deg = Math.toDegrees(-dx / dial.radius()); // finger left: higher values come under the pointer
                setZoom(dragZoom * (float) Math.pow(2, deg / ZoomDial.DEG_PER_DOUBLING));
                dialTick(before, zoom);
                dial.show(zoom, cam.zoomRange());
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!dragging) return false;
                dragging = false;
                dial.release();
                return true;
        }
        return dragging;
    };

    private void dialTick(float a, float b) {
        for (float m : DIAL_STOPS) {
            if (a != b && (a - m) * (b - m) <= 0 && a != m) {
                dial.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                return;
            }
        }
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
                float before = zoom;
                setZoom(zoom * d.getScaleFactor());
                dialTick(before, zoom);
                if (zoomBar.getVisibility() == View.VISIBLE) dial.show(zoom, cam.zoomRange());
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector d) {
                dial.release();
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
            if (formatPanel.getVisibility() == View.VISIBLE || sheetPanel.getVisibility() == View.VISIBLE) { // a touch outside closes it
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    showFormats(false);
                    showSheet(false);
                }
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
        torch.setVisibility(cam.mode == Cam.NIGHT ? View.INVISIBLE : View.VISIBLE);
        format.setVisibility(formats);
        torch.setImageResource(video ? (cam.torch ? R.drawable.ic_flash_on : R.drawable.ic_flash_off)
                : cam.flash == 1 ? R.drawable.ic_flash_auto : cam.flash == 2 ? R.drawable.ic_flash_on : R.drawable.ic_flash_off);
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
        if (rec) showSheet(false);
        format.setAlpha(rec ? 0.35f : 1f); // settings that rebuild the session are locked while recording
        sheetButton.setVisibility(rec ? View.INVISIBLE : View.VISIBLE);
        boolean night = cam.mode == Cam.NIGHT;
        boolean extraMode = cam.stage || cam.moment; // shown on the MORE slot
        styleMode(modeVideo, cam.mode == Cam.VIDEO && !extraMode);
        styleMode(modePhoto, cam.mode == Cam.PHOTO && !extraMode);
        styleMode(modePro, cam.pro.on && !night);
        styleMode(modeNight, night);
        styleMode(findViewById(R.id.modePortrait), cam.mode == Cam.PORTRAIT);
        fBar.setVisibility(cam.mode == Cam.PORTRAIT ? View.VISIBLE : View.GONE);
        // A MORE mode takes the MORE slot's highlight and name, like the stock app.
        int m = cam.mode;
        boolean more = m == Cam.TIMELAPSE || m == Cam.TILT || m == Cam.LONG_EXP || m == Cam.SLOWMO || extraMode;
        styleMode(modeMore, more);
        modeMore.setText(cam.stage ? "Stage" : cam.moment ? "Moment" : m == Cam.TIMELAPSE ? "Time-lapse" : m == Cam.TILT ? "Tilt-shift"
                : m == Cam.LONG_EXP ? "Long exposure" : m == Cam.SLOWMO ? "Slow motion" : "More");
        fx.refresh();
        Bundle info = cam.info();
        refreshUltra();
        zoomBar.setVisibility(night || cam.dualLens ? View.INVISIBLE : View.VISIBLE);
        proPanel.sync();
        switchCam.setVisibility(night ? View.INVISIBLE : View.VISIBLE);
        modes.setVisibility(rec ? View.INVISIBLE : View.VISIBLE);
        shutter.setImageResource(!video ? R.drawable.shutter_photo
                : rec ? R.drawable.shutter_stop : R.drawable.shutter_video);
        wideTeleTile.setTextColor(cam.dualLens ? ACCENT : 0xFFFFFFFF);
        scopes.setActive(cam.video || cam.pro.on);
        if (sheetPanel.getVisibility() == View.VISIBLE) sheet.refresh(); // showSheet refreshes it on opening
        zoom = cam.zoomGoal(); // mid lens pair change the camera is still at the old zoom
        refreshZoom();
    }

    // ---- quick settings sheet -------------------------------------------------------------

    /** Every row reads its state live and shows only where it applies (photo, video, a mode, a connected mic). */
    private void buildSheet() {
        sheet = new QuickSheet(this, findViewById(R.id.quickBody));
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        java.util.function.BooleanSupplier always = () -> true, video = () -> cam.video,
                videoFull = () -> cam.video && cam.mode != Cam.SLOWMO; // slow motion has its own fixed format

        sheet.section("Photo");
        sheet.segmented("Timer", () -> new String[]{"Off", "3 s", "10 s"}, () -> timerSec == 0 ? 0 : timerSec == 3 ? 1 : 2,
                i -> timerSec = new int[]{0, 3, 10}[i], () -> !cam.video && cam.mode != Cam.LONG_EXP && cam.mode != Cam.NIGHT);
        sheet.segmented("Snap focus", () -> new String[]{"Auto", "1.5 m", "3 m", "6 m"}, () -> indexOf(Cam.SNAPS, cam.snap),
                i -> cam.setSnap(Cam.SNAPS[i]), () -> cam.moment);
        sheet.segmented("Background blur", () -> Portrait.STYLES, () -> cam.blurStyle, i -> {
            cam.blurStyle = i;
            prefs.edit().putInt("blur", i).apply();
        }, () -> cam.mode == Cam.PORTRAIT);
        sheet.toggle("Full res", R.drawable.ic_quality, () -> cam.ultraRes, () -> cam.setUltraRes(!cam.ultraRes),
                () -> cam.mode == Cam.PHOTO && !cam.front && cam.ultraAvailable(zoom));
        sheet.toggle("RAW", R.drawable.ic_codec, () -> cam.raw, () -> {
            boolean on = !cam.raw; // cam.raw itself changes later, on the camera thread
            cam.setRaw(on);
            prefs.edit().putBoolean("raw", on).apply();
        }, cam::rawAvailable);

        sheet.section("Video");
        sheet.segmented("Quality", () -> new String[]{"High", "Standard", "Small"}, () -> cam.quality, i -> {
            if (cam.recording) return;
            cam.quality = i;
            prefs.edit().putInt("quality", i).apply();
        }, video);
        sheet.segmented("Codec", () -> new String[]{"HEVC", "H.264"}, () -> cam.avc ? 1 : 0, i -> {
            if (cam.recording) return;
            cam.avc = i == 1;
            prefs.edit().putBoolean("avc", cam.avc).apply();
        }, videoFull);
        sheet.toggle("Stabilize", R.drawable.ic_stab_on, () -> cam.stab, () -> cam.setStab(!cam.stab), videoFull);
        sheet.toggle("HDR", R.drawable.ic_hdr, () -> cam.hdr, () -> {
            cam.setHdr(!cam.hdr);
            prefs.edit().putBoolean("hdr", cam.hdr).apply();
        }, videoFull);
        sheet.toggle("Flat", R.drawable.ic_flat, () -> cam.flat, () -> {
            boolean on = !cam.flat;
            cam.setFlat(on);
            prefs.edit().putBoolean("flat", on).apply();
        }, videoFull);
        sheet.toggle("Smooth zoom", R.drawable.ic_lenses, () -> cam.lensPair, () -> {
            cam.setLensPair(!cam.lensPair);
            prefs.edit().putBoolean("lensPair", cam.lensPair).apply();
        }, () -> videoFull.getAsBoolean() && cam.extraLenses);
        sheet.toggle("Track faces", R.drawable.ic_track, () -> cam.track, () -> {
            boolean on = !cam.track;
            cam.setTrack(on);
            prefs.edit().putBoolean("track", on).apply();
        }, () -> cam.mode == Cam.VIDEO);

        sheet.section("Sound");
        java.util.function.BooleanSupplier sound = () -> cam.video && cam.mode != Cam.TIMELAPSE && cam.mode != Cam.SLOWMO; // those are silent
        sheet.segmented("Microphone", () -> micNames(micChoices()), () -> indexOf(micChoices(), cam.micType), i -> {
            if (cam.recording) return;
            cam.micType = micChoices()[i];
            prefs.edit().putInt("mic", cam.micType).apply();
        }, sound);
        sheet.toggle("Wind filter", R.drawable.ic_mic, () -> cam.wind, () -> {
            cam.wind = !cam.wind;
            prefs.edit().putBoolean("wind", cam.wind).apply();
        }, sound);

        sheet.section("Focus");
        sheet.segmented("Macro", () -> new String[]{"Auto", "On", "Off"}, () -> cam.macroMode, i -> {
            cam.setMacroMode(i);
            prefs.edit().putInt("macro", i).apply();
        }, () -> !cam.front && cam.extraLenses && (cam.mode == Cam.PHOTO || cam.mode == Cam.VIDEO));

        sheet.section("Display");
        sheet.toggle("Grid", R.drawable.ic_grid, () -> overlay.grid, () -> {
            overlay.grid = !overlay.grid;
            prefs.edit().putBoolean("grid", overlay.grid).apply();
            overlay.invalidate();
        }, always);
        sheet.toggle("Level", R.drawable.ic_level, () -> overlay.level, () -> {
            overlay.level = !overlay.level;
            overlay.sense(overlay.level);
            prefs.edit().putBoolean("level", overlay.level).apply();
            overlay.invalidate();
        }, always);
        String[] scopeNames = {"Peaking", "Zebras", "Histogram"};
        for (int k = 0; k < scopeNames.length; k++) {
            int i = k;
            sheet.toggle(scopeNames[k], Scopes.ICONS[k], () -> scopes.on[i], () -> {
                scopes.on[i] = !scopes.on[i];
                prefs.edit().putBoolean(Scopes.KEYS[i], scopes.on[i]).apply();
                if (scopes.on[i] && !cam.video && !cam.pro.on) onMessage(scopeNames[i] + " shows in Video and Pro");
            }, always);
        }
        sheet.link("All settings", () -> {
            showSheet(false);
            launch(SettingsActivity.class);
        });
    }

    private void showSheet(boolean on) {
        on &= !cam.recording;
        if (on == (sheetPanel.getVisibility() == View.VISIBLE)) return;
        if (on) {
            showMore(false);
            showFormats(false);
            sheet.refresh();
            // Content height, at most about 60% of the screen; the rest scrolls.
            View body = findViewById(R.id.quickBody), root = findViewById(R.id.root);
            body.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth() - Math.round(16 * getResources().getDisplayMetrics().density),
                    View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
            sheetPanel.getLayoutParams().height = Math.min(body.getMeasuredHeight(), Math.round(root.getHeight() * 0.6f));
            sheetPanel.requestLayout();
        }
        sheetButton.setScaleY(on ? -1f : 1f); // the chevron points up while open
        reveal(sheetPanel, on, 12);
    }

    /** Auto (0), then each connected kind of microphone once. */
    private int[] micChoices() {
        java.util.ArrayList<Integer> t = new java.util.ArrayList<>();
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        t.add(0);
        for (int type : Cam.MIC_TYPES) {
            String n = micLabel(type);
            if (!names.contains(n) && cam.micDevice(type) != null) {
                names.add(n);
                t.add(type);
            }
        }
        if (cam.micType != 0 && !t.contains(cam.micType)) t.add(cam.micType); // chosen earlier, unplugged now: still shown
        int[] out = new int[t.size()];
        for (int i = 0; i < out.length; i++) out[i] = t.get(i);
        return out;
    }

    private static String[] micNames(int[] types) {
        String[] out = new String[types.length];
        for (int i = 0; i < types.length; i++) {
            String n = micLabel(types[i]);
            out[i] = n.equals("AUTO") ? "Auto" : n.equals("PHONE") ? "Phone" : n.equals("WIRED") ? "Wired" : n.equals("BT") ? "Bluetooth" : n;
        }
        return out;
    }

    private static int indexOf(int[] a, int v) {
        for (int i = 0; i < a.length; i++) if (a[i] == v) return i;
        return 0;
    }

    private static int indexOf(float[] a, float v) {
        for (int i = 0; i < a.length; i++) if (a[i] == v) return i;
        return 0;
    }

    private void showMore(boolean on) {
        on &= !cam.recording;
        if (on == (morePanel.getVisibility() == View.VISIBLE)) return;
        ImageView blur = findViewById(R.id.moreBlur);
        if (on) {
            if (formatPanel != null) showFormats(false);
            showSheet(false);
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
        macroBadge.setVisibility(cam.macro() && !cam.recording ? View.VISIBLE : View.GONE);
        if (sheetPanel.getVisibility() == View.VISIBLE) sheet.refresh(); // the 50 MP tile depends on the zoom
    }

    private void refreshZoom() {
        refreshUltra();
        boolean mm = cam.moment, extra = lensPills() || mm; // Moment: all four focal lengths are on the main lens or up
        float effective = zoom; // the engine's zoom is relative to the main lens
        int active = extra ? 0 : 1;
        for (int i = 0; i < pills.length; i++) {
            if ((extra || i > 0) && effective >= stop(i) - 0.05f) active = i;
        }
        for (int i = 0; i < pills.length; i++) {
            TextView p = pills[i];
            p.setVisibility(i == 0 && !extra ? View.GONE : View.VISIBLE);
            boolean on = i == active;
            p.setBackgroundResource(on ? R.drawable.pill_selected : 0);
            p.setTextColor(on ? ACCENT : 0xFFFFFFFF);
            p.setText(mm ? (on ? Math.round(effective * 24) + "mm" : String.valueOf(MOMENT_MM[i])) : on ? fmt(effective) + "x" : fmt(PILLS[i]));
        }
    }

    private static String fmt(float z) {
        return Math.abs(z - Math.round(z)) < 0.05f ? String.valueOf(Math.round(z)) : String.format(Locale.US, "%.1f", z);
    }

    // ---- gallery ---------------------------------------------------------------------

    private void loadLastCapture() {
        if (keyguard()) { // locked: only shots taken from here on show up (onSaved)
            gallery.setImageDrawable(null);
            return;
        }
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
