package dev.ccam;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.ComposeShader;
import android.graphics.HardwareRenderer;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.hardware.HardwareBuffer;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Portrait mode in software: find the subject with ML Kit, blur the background of the JPEG.
 * Segmentation and blur run on a ~1 MP copy; the blur is upscaled and blended into the full photo
 * through a feathered mask, so the subject keeps full detail. The background is blurred without the
 * subject's pixels (weighted by the mask, then normalized), so the subject does not halo into it.
 */
final class Portrait {
    /** f-number stops for the blur slider. */
    static final float[] STOPS = {1.4f, 2f, 2.8f, 4f, 5.6f, 8f, 11f, 16f};
    /** One job at a time: each needs about two full-size bitmaps. */
    static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    /** Blur shapes: a plain Gaussian, a lens disc, a Biotar-like swirl, and tall ovals like a cine lens. */
    static final String[] STYLES = {"Soft", "Round", "Swirl", "Oval"};
    static final int SOFT = 0, ROUND = 1, SWIRL = 2, OVAL = 3;

    // Gathers the aperture's shape around each pixel, in linear light with bright spots weighted up, so they open
    // into discs instead of fading. The input is premultiplied by the background mask; the output is too.
    private static final String LENS = """
            uniform shader content;
            uniform float2 size;
            uniform float radius;
            uniform float style;
            const int N = 500;
            half4 main(float2 p) {
                float2 d = (p - size * 0.5) / (0.5 * length(size));
                float q = length(d);
                float2 u = q > 0.001 ? d / q : float2(1.0, 0.0);
                float squeeze = 1.0 - 0.65 * smoothstep(0.1, 0.8, q);
                float3 sum = float3(0.0);
                float weight = 0.0;
                float cover = 0.0;
                for (int i = 0; i < N; i++) {
                    float a = float(i) * 2.3999632;
                    float2 o = sqrt((float(i) + 0.5) / float(N)) * radius * float2(cos(a), sin(a));
                    if (style > 2.5) {
                        o.x *= 0.5;
                    } else if (style > 1.5) {
                        float r = dot(o, u) * squeeze;
                        float t = dot(o, float2(-u.y, u.x));
                        o = r * u + t * float2(-u.y, u.x);
                    }
                    float4 c = float4(content.eval(clamp(p + o, float2(0.5), size - 0.5)));
                    if (c.a > 0.004) {
                        float3 rgb = min(c.rgb / c.a, float3(1.0));
                        float light = 0.5 * (max(rgb.r, max(rgb.g, rgb.b)) + dot(rgb, float3(0.3, 0.6, 0.1)));
                        float w = c.a * (1.0 + 30.0 * smoothstep(0.88, 1.0, light)); // clipped: far brighter than it reads
                        sum += rgb * rgb * w;
                        weight += w;
                        cover += c.a;
                    }
                }
                if (weight <= 0.0) return half4(0.0);
                float alpha = cover / float(N);
                return half4(float4(sqrt(sum / weight) * alpha, alpha));
            }
            """;

    private static final int WORK = 1024; // long side of the working copy, roughly
    // shortcut: blur strength picked by eye (4% of the long side at f/1); calibrate against stock portraits.
    private static final float BLUR_AT_F1 = 0.04f;
    private static final float FEATHER = 0.0015f; // mask softening, fraction of the long side

    private static SubjectSegmenter subject; // used on EXEC only
    private static Segmenter selfie;

    /** The portrait as JPEG bytes (upright, no EXIF), or null when no subject is found. Run on {@link #EXEC}. */
    static byte[] render(byte[] jpeg, float fNumber, int style) throws Exception {
        int orientation = new ExifInterface(new ByteArrayInputStream(jpeg))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        o.inJustDecodeBounds = false;
        o.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(o.outWidth, o.outHeight) / WORK));
        Bitmap small = upright(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o), orientation);

        float[] fg = segment(small);
        if (fg == null) return null;

        int w = small.getWidth(), h = small.getHeight(), n = w * h, side = Math.max(w, h);
        int[] px = new int[n];
        small.getPixels(px, 0, w, 0, 0, w, h);
        int[] bg = new int[n];
        for (int i = 0; i < n; i++) {
            int a = Math.round(255 * (1 - Math.max(0, Math.min(1, fg[i]))));
            bg[i] = a << 24 | (px[i] & 0xFFFFFF);
        }
        // Blur the background only: premultiplied by its mask, so un-premultiplying normalizes it.
        int[] bl = new int[n];
        float radius = BLUR_AT_F1 * side / fNumber;
        effect(Bitmap.createBitmap(bg, w, h, Bitmap.Config.ARGB_8888), style == SOFT ? gauss(radius) : lens(w, h, radius, style))
                .getPixels(bl, 0, w, 0, 0, w, h);
        for (int i = 0; i < n; i++) {
            // Almost no background nearby means deep inside the subject, where the mask hides the blur anyway.
            bl[i] = (bl[i] >>> 24 < 16 ? px[i] : bl[i]) | 0xFF000000;
            bg[i] &= 0xFF000000;
        }
        Bitmap blurred = Bitmap.createBitmap(bl, w, h, Bitmap.Config.ARGB_8888);
        Bitmap mask = effect(Bitmap.createBitmap(bg, w, h, Bitmap.Config.ARGB_8888), gauss(Math.max(1f, FEATHER * side)));

        o.inSampleSize = 1;
        o.inMutable = true;
        Bitmap out = upright(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o), orientation);
        Matrix up = new Matrix();
        up.setScale((float) out.getWidth() / w, (float) out.getHeight() / h);
        Paint p = new Paint();
        p.setShader(new ComposeShader(shader(mask, up), shader(blurred, up), PorterDuff.Mode.SRC_IN));
        new Canvas(out).drawPaint(p); // background blur over the sharp photo, weighted by the mask

        ByteArrayOutputStream os = new ByteArrayOutputStream(jpeg.length);
        out.compress(Bitmap.CompressFormat.JPEG, 95, os);
        out.recycle();
        return os.toByteArray();
    }

    /** Foreground confidence per pixel, or null if there is no subject. */
    private static float[] segment(Bitmap b) throws Exception {
        InputImage in = InputImage.fromBitmap(b, 0);
        float[] fg = new float[b.getWidth() * b.getHeight()];
        try {
            if (subject == null) subject = SubjectSegmentation.getClient(
                    new SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build());
            Tasks.await(subject.process(in)).getForegroundConfidenceMask().get(fg);
            if (found(fg)) return fg;
        } catch (Exception e) {
            // The Play services model is still downloading or missing: use the bundled selfie model.
        }
        if (selfie == null) selfie = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build());
        SegmentationMask m = Tasks.await(selfie.process(in));
        if (m.getWidth() != b.getWidth() || m.getHeight() != b.getHeight()) throw new IllegalStateException("mask size");
        ByteBuffer buf = m.getBuffer();
        for (int i = 0; i < fg.length; i++) fg[i] = buf.getFloat();
        return found(fg) ? fg : null;
    }

    private static boolean found(float[] fg) {
        int count = 0;
        for (float f : fg) if (f > 0.5f) count++;
        return count > fg.length / 100;
    }

    private static Shader shader(Bitmap b, Matrix m) {
        BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        s.setLocalMatrix(m);
        s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        return s;
    }

    private static RenderEffect gauss(float radius) {
        return RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP);
    }

    private static RenderEffect lens(int w, int h, float radius, int style) {
        RuntimeShader s = new RuntimeShader(LENS);
        s.setFloatUniform("size", w, h);
        s.setFloatUniform("radius", radius * 1.2f); // a disc spreads as much as the Gaussian at about 1.2x its radius
        s.setFloatUniform("style", style);
        // A touch of Gaussian before and after hides the shader's separate samples.
        RenderEffect touch = gauss(Math.max(1f, radius * 0.03f));
        return RenderEffect.createChainEffect(touch, RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(s, "content"), touch));
    }

    /** Runs a RenderEffect over a bitmap on the GPU; keeps alpha (premultiplied). */
    private static Bitmap effect(Bitmap src, RenderEffect fx) throws Exception {
        int w = src.getWidth(), h = src.getHeight();
        try (ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 1,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)) {
            RenderNode node = new RenderNode("blur");
            node.setPosition(0, 0, w, h);
            node.setRenderEffect(fx);
            RecordingCanvas c = node.beginRecording();
            c.drawBitmap(src, 0, 0, null);
            node.endRecording();
            HardwareRenderer r = new HardwareRenderer();
            try {
                r.setOpaque(false);
                r.setSurface(reader.getSurface());
                r.setContentRoot(node);
                r.createRenderRequest().setWaitForPresent(true).syncAndDraw();
            } finally {
                r.destroy();
                node.discardDisplayList();
            }
            try (Image img = reader.acquireNextImage(); HardwareBuffer hb = img.getHardwareBuffer()) {
                Bitmap hw = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB));
                if (hw == null) throw new IllegalStateException("blur readback failed");
                Bitmap out = hw.copy(Bitmap.Config.ARGB_8888, false);
                hw.recycle();
                return out;
            }
        }
    }

    /** Applies the EXIF orientation to the pixels; the input bitmap is recycled if a copy is made. */
    private static Bitmap upright(Bitmap b, int orientation) {
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1, 1);
            case ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180);
            case ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1, -1);
            case ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90);
                m.postScale(-1, 1);
            }
            case ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90);
            case ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90);
                m.postScale(-1, 1);
            }
            case ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90);
            default -> {
                return b;
            }
        }
        RectF r = new RectF(0, 0, b.getWidth(), b.getHeight());
        m.mapRect(r);
        m.postTranslate(-r.left, -r.top);
        Bitmap out = Bitmap.createBitmap(Math.round(r.width()), Math.round(r.height()), Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(b, m, new Paint(Paint.FILTER_BITMAP_FLAG));
        b.recycle();
        return out;
    }
}
