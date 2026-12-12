package dev.vcam;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ComposeShader;
import android.graphics.ImageDecoder;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Shader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Tilt-shift: a sharp band across the photo, blur that grows above and below it, a little extra
 * saturation. Plain CPU graphics: blur at 1/8 and 1/32 size, scale back up, fade in by distance.
 */
final class TiltShift {
    /** Half height of the sharp band, as a fraction of the frame. TiltBand draws the same band. */
    static final float BAND = 0.08f;
    private static final int R = 2; // box blur radius at the small size

    /**
     * pos: band centre as a fraction of the portrait preview height (what TiltBand shows).
     * deviceDeg: how the phone was held, so the band lands where the user saw it.
     */
    // shortcut: the output JPEG drops the camera's EXIF (date, exposure); copy it with ExifInterface if the gallery needs it.
    static byte[] apply(byte[] jpeg, float pos, int deviceDeg) throws IOException {
        // ImageDecoder applies the EXIF orientation, so the bitmap is upright.
        Bitmap src = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg)),
                (d, info, s) -> d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
        int w = src.getWidth(), h = src.getHeight();
        // The band is horizontal on the portrait screen; held sideways, it runs top to bottom in the upright photo.
        boolean across = deviceDeg % 180 != 0;
        float t = deviceDeg == 0 || deviceDeg == 270 ? pos : 1 - pos;
        float len = across ? w : h;

        Bitmap half = src, mild = null;
        for (int s = 2; s <= 32; s *= 2) { // halve step by step: each step averages 2x2, no aliasing
            Bitmap next = Bitmap.createScaledBitmap(half, Math.max(1, w / s), Math.max(1, h / s), true);
            if (half != src && half != mild) half.recycle();
            half = next;
            if (s == 8) mild = half;
        }
        Bitmap strong = half;

        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        ColorMatrix sat = new ColorMatrix();
        sat.setSaturation(1.2f);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        p.setColorFilter(new ColorMatrixColorFilter(sat));
        c.drawBitmap(src, 0, 0, p);
        layer(c, p, blur(mild), w, h, BAND, BAND + 0.15f, t, len, across);
        layer(c, p, blur(strong), w, h, BAND + 0.12f, BAND + 0.45f, t, len, across);
        src.recycle();
        mild.recycle();
        strong.recycle();

        ByteArrayOutputStream os = new ByteArrayOutputStream(jpeg.length);
        out.compress(Bitmap.CompressFormat.JPEG, 95, os);
        out.recycle();
        return os.toByteArray();
    }

    /** Draws a blurred copy over the photo: clear inside e1 of the band centre, fully on beyond e2. */
    private static void layer(Canvas c, Paint p, Bitmap small, int w, int h, float e1, float e2,
                              float t, float len, boolean across) {
        BitmapShader bs = new BitmapShader(small, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix m = new Matrix();
        m.setScale((float) w / small.getWidth(), (float) h / small.getHeight());
        bs.setLocalMatrix(m);
        float a = (t - e2) * len, z = (t + e2) * len, k = (e2 - e1) / (2 * e2);
        LinearGradient mask = new LinearGradient(across ? a : 0, across ? 0 : a, across ? z : 0, across ? 0 : z,
                new int[]{0xFF000000, 0, 0, 0xFF000000}, new float[]{0, k, 1 - k, 1}, Shader.TileMode.CLAMP);
        p.setShader(new ComposeShader(bs, mask, PorterDuff.Mode.DST_IN));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        small.recycle();
    }

    /** Two passes of a box blur each way: close to a Gaussian. Returns a new bitmap. */
    private static Bitmap blur(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h], tmp = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        for (int pass = 0; pass < 2; pass++) {
            box(px, tmp, h, w, 1, w); // rows
            box(tmp, px, w, h, w, 1); // columns
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    /** Box blur along each line (step apart within a line, lineStride between lines); clamps at the ends. */
    private static void box(int[] in, int[] out, int lines, int len, int step, int lineStride) {
        int n = 2 * R + 1;
        for (int l = 0; l < lines; l++) {
            int base = l * lineStride;
            for (int i = 0; i < len; i++) {
                int r = 0, g = 0, b = 0;
                for (int k = -R; k <= R; k++) {
                    int px = in[base + Math.max(0, Math.min(len - 1, i + k)) * step];
                    r += (px >> 16) & 0xFF;
                    g += (px >> 8) & 0xFF;
                    b += px & 0xFF;
                }
                out[base + i * step] = 0xFF000000 | (r / n) << 16 | (g / n) << 8 | (b / n);
            }
        }
    }
}
