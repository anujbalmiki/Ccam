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

/**
 * GPU stage between the cameras and the screen for night, the lens pair, the inset and selfie clips,
 * and the encoder for selfie and inset clips (otherwise the camera writes both, see Cam). Each camera slot streams into its own
 * SurfaceTexture; frames of the visible slot pace drawing. The preview is drawn upright portrait;
 * the encoder in the back camera's landscape space, so one orientation hint fits the whole clip,
 * whichever camera is live. That lets cameras change mid-recording, show a picture-in-picture
 * inset, and crossfade between lenses in the preview.
 *
 * SurfaceTexture's transform already turns camera frames upright for the phone held in portrait
 * (and mirrors the selfie camera), so the matrices below start from an upright image.
 */
final class Gl {
    static final int SLOTS = 2;
    private static final long FADE_NS = 200_000_000L;
    private static final float PIP_SIZE = 0.3f, PIP_MARGIN = 0.03f;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VS = "attribute vec4 aPos;\nattribute vec4 aUv;\nuniform mat4 uTex;\n"
            + "varying vec2 v;\nvoid main() { gl_Position = aPos; v = (uTex * aUv).xy; }\n";
    private static final String FS = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\nuniform samplerExternalOES s;\nuniform float uAlpha;\nvarying vec2 v;\n"
            + "void main() { gl_FragColor = vec4(texture2D(s, v).rgb, uAlpha); }\n";

    private final HandlerThread thread = new HandlerThread("gl");
    private final Handler h;
    private EGLDisplay dpy;
    private EGLContext ctx;
    private EGLConfig cfg;
    private EGLSurface idle, preview = EGL14.EGL_NO_SURFACE, encoder = EGL14.EGL_NO_SURFACE;
    private Surface win; // the preview window behind `preview`
    private int encoderDeg;
    private long lastTs;
    private final SurfaceTexture[] st = new SurfaceTexture[SLOTS];
    private final Surface[] inputs = new Surface[SLOTS];
    private final int[] tex = new int[SLOTS];
    private final float[][] stm = new float[SLOTS][16];
    private final boolean[] hasFrame = new boolean[SLOTS];
    private int prog, aPos, aUv, uTex, uAlpha;
    private final FloatBuffer pos = floats(8), uv = floats(8);
    private final float[] m = new float[16], mt = new float[16];

    // Layout, only touched on the GL thread.
    private final boolean[] front = new boolean[SLOTS];
    private int visible, fadeFrom = -1, pip = -1;
    private long fadeStart;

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
        run(() -> {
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
        h.post(() -> {
            System.arraycopy(f, 0, front, 0, Math.min(f.length, SLOTS));
            for (int i = f.length; i < SLOTS; i++) front[i] = false;
            pip = pipSlot;
            for (int i = 0; i < SLOTS; i++) hasFrame[i] = false; // new cameras: wait for their frames
        });
    }

    /** Slot shown full frame; with fade, the old one dissolves into it over 200 ms. */
    void setVisible(int slot, boolean fade) {
        h.post(() -> {
            if (slot == visible) return;
            fadeFrom = fade && hasFrame[visible] ? visible : -1;
            fadeStart = System.nanoTime();
            visible = slot;
        });
    }

    void release() {
        run(() -> {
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
        if (slot == visible) render(st[slot].getTimestamp());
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
        // Encoder first: a recorded frame matters more than a preview frame.
        if (encoder != EGL14.EGL_NO_SURFACE && ts > lastTs && draw(encoder, true, a)) {
            EGLExt.eglPresentationTimeANDROID(dpy, encoder, ts);
            EGL14.eglSwapBuffers(dpy, encoder);
            lastTs = ts;
        }
        if (preview != EGL14.EGL_NO_SURFACE && draw(preview, false, a)) EGL14.eglSwapBuffers(dpy, preview);
    }

    private boolean draw(EGLSurface target, boolean enc, float alpha) {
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
        if (fadeFrom >= 0) quad(fadeFrom, enc, 0, 0, 1, 1, 1f);
        quad(visible, enc, 0, 0, 1, 1, alpha);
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
            quad(pip, enc, cx + 0.5f - hs, cy + 0.5f - hs, cx + 0.5f + hs, cy + 0.5f + hs, 1f);
        }
        return true;
    }

    /** Orientation hint the recorder uses: the back camera's, for the phone rotation at record start. */
    static int hint(int deviceDeg) {
        return (90 + deviceDeg) % 360;
    }

    /** Draws a slot into the rectangle (x0, y0)-(x1, y1) of the output, in 0..1 units, y up. */
    private void quad(int slot, boolean enc, float x0, float y0, float x1, float y1, float alpha) {
        if (!hasFrame[slot]) return;
        // Output position -> upright source position, then SurfaceTexture's own transform.
        Matrix.setIdentityM(m, 0);
        if (enc) {
            Matrix.translateM(m, 0, 0.5f, 0.5f, 0);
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
