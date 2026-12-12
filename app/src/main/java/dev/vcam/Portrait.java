package dev.vcam;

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

    private static final int WORK = 1024; // long side of the working copy, roughly
    // shortcut: blur strength picked by eye (4% of the long side at f/1); calibrate against stock portraits.
    private static final float BLUR_AT_F1 = 0.04f;
    private static final float FEATHER = 0.0015f; // mask softening, fraction of the long side

    private static SubjectSegmenter subject; // used on EXEC only
    private static Segmenter selfie;

    /** The portrait as JPEG bytes (upright, no EXIF), or null when no subject is found. Run on {@link #EXEC}. */
    static byte[] render(byte[] jpeg, float fNumber) throws Exception {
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
        blur(Bitmap.createBitmap(bg, w, h, Bitmap.Config.ARGB_8888), BLUR_AT_F1 * side / fNumber)
                .getPixels(bl, 0, w, 0, 0, w, h);
        for (int i = 0; i < n; i++) {
            // Almost no background nearby means deep inside the subject, where the mask hides the blur anyway.
            bl[i] = (bl[i] >>> 24 < 16 ? px[i] : bl[i]) | 0xFF000000;
            bg[i] &= 0xFF000000;
        }
        Bitmap blurred = Bitmap.createBitmap(bl, w, h, Bitmap.Config.ARGB_8888);
        Bitmap mask = blur(Bitmap.createBitmap(bg, w, h, Bitmap.Config.ARGB_8888), Math.max(1f, FEATHER * side));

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

    /** GPU Gaussian blur through RenderEffect; keeps alpha (premultiplied). */
    private static Bitmap blur(Bitmap src, float radius) throws Exception {
        int w = src.getWidth(), h = src.getHeight();
        try (ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 1,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)) {
            RenderNode node = new RenderNode("blur");
            node.setPosition(0, 0, w, h);
            node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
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
