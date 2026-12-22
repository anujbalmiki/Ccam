package dev.ccam;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * GPU stage between the cameras and the screen for night, the lens pair, the inset and selfie clips,
 * and the encoder for selfie, inset and 1080p lens pair clips (otherwise the camera writes both, see Cam). Each camera slot streams into its own
 * SurfaceTexture; frames of the visible slot pace drawing. The preview is drawn upright portrait;
 * the encoder in the back camera's landscape space, so one orientation hint fits the whole clip,
 * whichever camera is live. That lets cameras change mid-recording, show a picture-in-picture
 * inset, and crossfade between lenses in the preview.
 *
 * SurfaceTexture's transform already turns camera frames upright for the phone held in portrait
 * (and mirrors the selfie camera), so the matrices below start from an upright image.
 *
 * Lens pair handoff (preview, and the encoder of a 1080p lens pair clip): the incoming lens is drawn
 * lined up with the outgoing one, from Cam's framing model of each lens refined by {@link Align} on
 * small copies of both read back near and during the handoff, then eased to its native framing.
 */
final class Gl {
    static final int SLOTS = 2;
    private static final long FADE_NS = 200_000_000L;
    private static final long EASE_NS = 500_000_000L; // after the fade: alignment back to native framing
    private static final long RESID_NS = 2_000_000_000L, NEAR_GAP_NS = 300_000_000L;
    // shortcut: fixed 8 ms preview pacing margin (one 120 Hz vsync); measure frame arrival jitter on the
    // phone if the preview still stutters, or lower it if the preview feels late.
    private static final long PACE_NS = 8_000_000L, LAT_CREEP_NS = 50_000L;
    private static final float PIP_SIZE = 0.3f, PIP_MARGIN = 0.03f;
    private static final int SS = 4; // handoff readback supersampling: box-averaged so the small copies don't alias
    private static final int RW = 2 * Align.W * SS, RH = Align.H * SS;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VS = "attribute vec4 aPos;\nattribute vec4 aUv;\nuniform mat4 uTex;\n"
            + "varying vec2 v;\nvoid main() { gl_Position = aPos; v = (uTex * aUv).xy; }\n";
    private static final String FS = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\nuniform samplerExternalOES s;\nuniform float uAlpha;\nuniform mat3 uCol;\nvarying vec2 v;\n"
            + "void main() { gl_FragColor = vec4(uCol * texture2D(s, v).rgb, uAlpha); }\n";
    private static final float[] IDENTITY3 = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    /**
     * Column-major RGB -> RGB that a BT.2020-matrix encode followed by a BT.601 decode turns back into the input.
     * This encoder tags GL input as BT.2020 but camera input as BT.601; a selfie segment of a back clip is joined
     * under the back segments' BT.601 headers, so its colours are pre-compensated here.
     */
    static final float[] BT2020_AS_601 = {1.03630f, 0.04109f, -0.01846f, -0.03040f, 0.88073f, -0.03624f, -0.00590f, 0.07818f, 1.05470f};

    private final HandlerThread thread = new HandlerThread("gl");
    private final Handler h;
    private EGLDisplay dpy;
    private EGLContext ctx;
    private EGLConfig cfg;
    private EGLSurface idle, preview = EGL14.EGL_NO_SURFACE, encoder = EGL14.EGL_NO_SURFACE;
    private Surface win; // the preview window behind `preview`
    private int encoderDeg;
    private boolean encoderFlip;
    private float[] encoderCol = IDENTITY3;
    private long lastTs;
    private final SurfaceTexture[] st = new SurfaceTexture[SLOTS];
    private final Surface[] inputs = new Surface[SLOTS];
    private final int[] tex = new int[SLOTS];
    private final float[][] stm = new float[SLOTS][16];
    private final boolean[] hasFrame = new boolean[SLOTS];
    private volatile int framed; // bit per slot: a frame arrived since setSources (read by Cam's thread)
    private int prog, aPos, aUv, uTex, uAlpha, uCol;
    private final FloatBuffer pos = floats(8), uv = floats(8);
    private final float[] m = new float[16], mt = new float[16];

    // Layout, only touched on the GL thread.
    private final boolean[] front = new boolean[SLOTS];
    private int visible, fadeFrom = -1, pip = -1;
    private long fadeStart, minLat = Long.MAX_VALUE;

    // Handoff alignment, GL thread. A correction {s, tx, ty} draws output uv q from source uv
    // 0.5 + s(q - 0.5) + t. lens: per slot {magnification, principal offset x, y} from Cam, or null.
    private final float[][] lens = new float[SLOTS][];
    private boolean near, busy;
    private float[] handoff, resid; // the visible slot's correction until eased out; last measured residual
    private int residFrom = -1, gen, fbo;
    private long easeStart, residAt, measuredAt;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    Gl() {
        thread.start();
        h = new Handler(thread.getLooper());
        run(this::init);
    }

    /** The surface a camera slot streams into, with the buffer size it should use. */
    Surface input(int slot, int w, int ht) {
        st[slot].setDefaultBufferSize(w, ht);
        return inputs[slot];
    }

    /** Preview window, or null when it goes away; blocks so the window is free when this returns. */
    void setPreview(Surface s) {
        run(() -> {
            if (s == win) return;
            win = s;
            if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, preview);
            preview = s == null ? EGL14.EGL_NO_SURFACE : window(s);
            if (preview != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(dpy, preview, preview, ctx)) {
                EGL14.eglSwapInterval(dpy, 0); // never wait for the display: it stalled the encoder (45 fps at 4K60)
            }
            idle();
        });
    }

    /** Recorder input while recording, or null; deviceDeg is the phone rotation when the clip started. */
    void setEncoder(Surface s, int deviceDeg) {
        setEncoder(s, deviceDeg, false, false);
    }

    /**
     * as601: the clip's other segments come straight from a camera (BT.601 headers), see BT2020_AS_601.
     * flip: they are in a sensor frame half a turn from the usual one (a 4K selfie clip), so draw this one that way too.
     */
    void setEncoder(Surface s, int deviceDeg, boolean as601, boolean flip) {
        run(() -> {
            encoderFlip = flip;
            encoderCol = as601 ? BT2020_AS_601 : IDENTITY3;
            if (encoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, encoder);
            encoder = s == null ? EGL14.EGL_NO_SURFACE : window(s);
            encoderDeg = deviceDeg;
            lastTs = 0;
            idle();
        });
    }

    /** Which slots hold a selfie camera, and which slot (or -1) is drawn as the inset. */
    void setSources(boolean[] isFront, int pipSlot) {
        boolean[] f = isFront.clone();
        framed = 0; // now, so Cam doesn't see the old cameras' frames before the post runs
        h.post(() -> {
            System.arraycopy(f, 0, front, 0, Math.min(f.length, SLOTS));
            for (int i = f.length; i < SLOTS; i++) front[i] = false;
            pip = pipSlot;
            for (int i = 0; i < SLOTS; i++) {
                hasFrame[i] = false; // new cameras: wait for their frames
                lens[i] = null;
            }
            framed = 0;
            handoff = resid = null;
            gen++;
            minLat = Long.MAX_VALUE;
        });
    }

    /** Lens pair: each slot's framing model (see Cam.lensModel); near: the zoom is close to a lens change. */
    void setLenses(float[][] models, boolean nearSwitch) {
        h.post(() -> {
            System.arraycopy(models, 0, lens, 0, Math.min(models.length, SLOTS));
            near = nearSwitch;
        });
    }

    /** Every slot up to n has drawn a frame since the last setSources (callable from any thread). */
    boolean framed(int n) {
        return framed == (1 << n) - 1;
    }

    /** Slot shown full frame; with fade, the old one dissolves into it over 200 ms. */
    void setVisible(int slot, boolean fade) {
        h.post(() -> {
            if (slot == visible) return;
            int old = visible;
            fadeFrom = fade && hasFrame[old] ? old : -1;
            fadeStart = System.nanoTime();
            easeStart = fadeStart + (fadeFrom >= 0 ? FADE_NS : 0);
            visible = slot;
            handoff = hasFrame[old] ? match(old, slot) : null;
            minLat = Long.MAX_VALUE; // another camera, another delivery latency
        });
    }

    void release() {
        run(() -> {
            worker.shutdownNow(); // on the GL thread: no measure() can submit after this
            for (int i = 0; i < SLOTS; i++) {
                inputs[i].release();
                st[i].release();
            }
            if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, preview);
            if (encoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, encoder);
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(dpy, idle);
            EGL14.eglDestroyContext(dpy, ctx);
            EGL14.eglTerminate(dpy);
        });
        thread.quitSafely();
    }

    // ---- GL thread -------------------------------------------------------------------

    private void run(Runnable r) {
        CountDownLatch done = new CountDownLatch(1);
        h.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await();
        } catch (InterruptedException ignored) {
        }
    }

    private void init() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(dpy, v, 0, v, 1);
        int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] n = new int[1];
        EGL14.eglChooseConfig(dpy, attrs, 0, configs, 0, 1, n, 0);
        if (n[0] == 0) throw new IllegalStateException("no recordable EGL config");
        cfg = configs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        idle = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        idle();

        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, VS));
        GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, FS));
        GLES20.glLinkProgram(prog);
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aUv = GLES20.glGetAttribLocation(prog, "aUv");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");
        uAlpha = GLES20.glGetUniformLocation(prog, "uAlpha");
        uCol = GLES20.glGetUniformLocation(prog, "uCol");

        GLES20.glGenTextures(SLOTS, tex, 0);
        for (int i = 0; i < SLOTS; i++) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[i]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            st[i] = new SurfaceTexture(tex[i]);
            inputs[i] = new Surface(st[i]);
            int k = i;
            st[i].setOnFrameAvailableListener(t -> onFrame(k), h);
        }
        uv.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);

        // Handoff readback target: both lenses side by side, SS times Align.W x Align.H each.
        int[] t = new int[2];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, RW, RH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glGenFramebuffers(1, t, 1);
        fbo = t[1];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void onFrame(int slot) {
        idle();
        try {
            st[slot].updateTexImage();
        } catch (RuntimeException e) {
            return; // released or abandoned
        }
        st[slot].getTransformMatrix(stm[slot]);
        hasFrame[slot] = true;
        if ((framed & 1 << slot) == 0) framed |= 1 << slot;
        if (slot != visible) return; // the other slot only updates its texture: one pace, the shown lens's
        render(monotonic(st[slot].getTimestamp()));
        measure();
    }

    /**
     * The selfie camera stamps frames with elapsedRealtime (includes deep sleep, hours ahead here), the back
     * cameras with the monotonic clock the direct encoder path uses. Mixing them in one clip made the muxer
     * stop the video track at the switch. A stamp more than a second ahead of now must be the realtime clock.
     */
    static long monotonic(long ts) {
        long now = System.nanoTime();
        return ts - now > 1_000_000_000L ? ts - (android.os.SystemClock.elapsedRealtimeNanos() - now) : ts;
    }

    private void render(long ts) {
        float a = 1f;
        if (fadeFrom >= 0) {
            a = (System.nanoTime() - fadeStart) / (float) FADE_NS;
            if (a >= 1f || !hasFrame[fadeFrom]) {
                a = 1f;
                fadeFrom = -1;
            }
        }
        float[] corr = shown(); // the clip gets the same lens alignment as the preview
        // Encoder first: a recorded frame matters more than a preview frame.
        if (encoder != EGL14.EGL_NO_SURFACE && ts > lastTs && draw(encoder, true, a, corr)) {
            EGLExt.eglPresentationTimeANDROID(dpy, encoder, ts);
            EGL14.eglSwapBuffers(dpy, encoder);
            lastTs = ts;
        }
        if (preview != EGL14.EGL_NO_SURFACE && draw(preview, false, a, corr)) {
            if (ts > 0) EGLExt.eglPresentationTimeANDROID(dpy, preview, paced(ts));
            EGL14.eglSwapBuffers(dpy, preview);
        }
    }

    /**
     * Preview present time: the frame's sensor time plus the lowest delivery latency seen lately plus a
     * margin, so frames that reach this thread unevenly still reach the screen evenly (swap interval 0
     * otherwise shows each one whenever it lands). Never more than PACE_NS ahead of now, whatever clock
     * the camera stamps with.
     */
    private long paced(long ts) {
        long lat = System.nanoTime() - ts;
        minLat = minLat == Long.MAX_VALUE ? lat : Math.min(minLat + LAT_CREEP_NS, lat);
        return ts + minLat + PACE_NS;
    }

    /** Correction of the visible slot now: the full handoff match until the fade ends, then eased out. */
    private float[] shown() {
        if (handoff == null) return null;
        float u = (System.nanoTime() - easeStart) / (float) EASE_NS;
        if (u >= 1) {
            handoff = null;
            return null;
        }
        float w = u <= 0 ? 1 : 1 - u * u * (3 - 2 * u);
        return new float[]{1 + (handoff[0] - 1) * w, handoff[1] * w, handoff[2] * w};
    }

    /** Lens pair: correction that draws slot b lined up with slot a, from Cam's models; null without them. */
    private float[] nominal(int a, int b) {
        float[] la = lens[a], lb = lens[b];
        if (la == null || lb == null) return null;
        float s = lb[0] / la[0];
        return new float[]{s, lb[1] - s * la[1], lb[2] - s * la[2]};
    }

    /** nominal() refined by the last measurement of the same pair, if recent. */
    private float[] match(int a, int b) {
        float[] d = nominal(a, b);
        boolean fresh = resid != null && residFrom == a && System.nanoTime() - residAt < RESID_NS;
        return d != null && fresh ? Align.compose(d, resid) : d;
    }

    /**
     * Near and during a lens handoff: reads small copies of the shown lens and the other one (drawn
     * with the nominal match) and measures what is left over on the worker. A few ms of GL work per
     * measurement, none otherwise. shortcut: re-measures every NEAR_GAP_NS while the zoom rests near
     * a lens change; measure only on zoom moves if that costs too much power.
     */
    private void measure() {
        boolean fading = fadeFrom >= 0;
        int a = fading ? fadeFrom : visible, b = fading ? visible : 1 - visible;
        long now = System.nanoTime();
        if (busy || !fading && (!near || now - measuredAt < NEAR_GAP_NS)) return;
        float[] d = nominal(a, b);
        if (d == null || !hasFrame[a] || !hasFrame[b]) return;
        idle();
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, RW, RH);
        GLES20.glUseProgram(prog);
        GLES20.glDisable(GLES20.GL_BLEND);
        quad(a, false, 0, 0, 0.5f, 1, 1f, null);
        quad(b, false, 0.5f, 0, 1, 1, 1f, d);
        ByteBuffer px = ByteBuffer.allocateDirect(RW * RH * 4);
        GLES20.glReadPixels(0, 0, RW, RH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        busy = true;
        measuredAt = now;
        int g = gen;
        worker.execute(() -> {
            float[] r = Align.estimate(luma(px, 0), luma(px, Align.W * SS));
            h.post(() -> measured(g, a, b, r));
        });
    }

    private void measured(int g, int a, int b, float[] r) {
        busy = false;
        if (r == null || g != gen) return;
        long now = System.nanoTime();
        boolean fresh = resid != null && residFrom == a && now - residAt < RESID_NS;
        resid = fresh ? new float[]{(resid[0] + r[0]) / 2, (resid[1] + r[1]) / 2, (resid[2] + r[2]) / 2} : r;
        residFrom = a;
        residAt = now;
        if (fadeFrom == a && visible == b && handoff != null) handoff = match(a, b);
    }

    /** Luma of the readback half starting at column x0, SS x SS box-averaged to Align.W x Align.H, rows bottom up like uv. */
    private static float[] luma(ByteBuffer px, int x0) {
        float[] out = new float[Align.W * Align.H];
        for (int y = 0; y < RH; y++) {
            for (int x = 0; x < Align.W * SS; x++) {
                int p = (y * RW + x0 + x) * 4;
                out[y / SS * Align.W + x / SS] += 0.299f * (px.get(p) & 255) + 0.587f * (px.get(p + 1) & 255) + 0.114f * (px.get(p + 2) & 255);
            }
        }
        return out; // sums of SS * SS pixels: the scale doesn't matter to Align
    }

    private boolean draw(EGLSurface target, boolean enc, float alpha, float[] corr) {
        if (!EGL14.eglMakeCurrent(dpy, target, target, ctx)) return false;
        int[] w = new int[1], ht = new int[1];
        EGL14.eglQuerySurface(dpy, target, EGL14.EGL_WIDTH, w, 0);
        EGL14.eglQuerySurface(dpy, target, EGL14.EGL_HEIGHT, ht, 0);
        GLES20.glViewport(0, 0, w[0], ht[0]);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(prog);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        if (fadeFrom >= 0) quad(fadeFrom, enc, 0, 0, 1, 1, 1f, null);
        quad(visible, enc, 0, 0, 1, 1, alpha, corr);
        if (pip >= 0 && pip != visible) {
            // Inset in the top-right of the upright frame; for the encoder, turn that corner into
            // landscape buffer space (the clip is shown rotated by the orientation hint).
            float c = 1 - PIP_MARGIN - PIP_SIZE / 2, cx = c - 0.5f, cy = c - 0.5f;
            if (enc) {
                double r = Math.toRadians(hint(encoderDeg));
                float x = (float) (cx * Math.cos(r) - cy * Math.sin(r));
                float y = (float) (cx * Math.sin(r) + cy * Math.cos(r));
                cx = x;
                cy = y;
            }
            float hs = PIP_SIZE / 2;
            quad(pip, enc, cx + 0.5f - hs, cy + 0.5f - hs, cx + 0.5f + hs, cy + 0.5f + hs, 1f, null);
        }
        return true;
    }

    /** Orientation hint the recorder uses: the back camera's, for the phone rotation at record start. */
    static int hint(int deviceDeg) {
        return (90 + deviceDeg) % 360;
    }

    /** Draws a slot into the rectangle (x0, y0)-(x1, y1) of the output, in 0..1 units, y up; c: handoff correction or null. */
    private void quad(int slot, boolean enc, float x0, float y0, float x1, float y1, float alpha, float[] c) {
        if (!hasFrame[slot]) return;
        // Output position -> upright source position, then SurfaceTexture's own transform.
        Matrix.setIdentityM(m, 0);
        if (c != null) { // upright q -> 0.5 + s(q - 0.5) + t
            Matrix.translateM(m, 0, 0.5f - 0.5f * c[0] + c[1], 0.5f - 0.5f * c[0] + c[2], 0);
            Matrix.scaleM(m, 0, c[0], c[0], 1);
        }
        if (enc) {
            Matrix.translateM(m, 0, 0.5f, 0.5f, 0);
            if (encoderFlip) Matrix.rotateM(m, 0, 180, 0, 0, 1);
            if (front[slot]) {
                // Recordings show the true (unmirrored) scene; the selfie stream arrives mirrored and
                // turns the other way when the phone rotates.
                Matrix.scaleM(m, 0, -1, 1, 1);
                Matrix.rotateM(m, 0, -(90 + 2 * encoderDeg), 0, 0, 1);
            } else {
                Matrix.rotateM(m, 0, -90, 0, 0, 1);
            }
            Matrix.translateM(m, 0, -0.5f, -0.5f, 0);
        }
        Matrix.multiplyMM(mt, 0, stm[slot], 0, m, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[slot]);
        pos.put(new float[]{x0 * 2 - 1, y0 * 2 - 1, x1 * 2 - 1, y0 * 2 - 1, x0 * 2 - 1, y1 * 2 - 1, x1 * 2 - 1, y1 * 2 - 1}).position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pos);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uv);
        GLES20.glEnableVertexAttribArray(aUv);
        GLES20.glUniformMatrix4fv(uTex, 1, false, mt, 0);
        GLES20.glUniform1f(uAlpha, alpha);
        GLES20.glUniformMatrix3fv(uCol, 1, false, enc ? encoderCol : IDENTITY3, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void idle() {
        EGL14.eglMakeCurrent(dpy, idle, idle, ctx);
    }

    private EGLSurface window(Surface s) {
        return EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }

    private static FloatBuffer floats(int n) {
        return ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }
}
