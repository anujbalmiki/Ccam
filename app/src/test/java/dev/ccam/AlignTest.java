package dev.ccam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class AlignTest {
    private static final int W = Align.W, H = Align.H;

    /** The scene as lens b sees it: b(p) = scene(r^-1(p)), so a = scene lines up with b through r. */
    private static float[] view(double s, double tx, double ty, double gain, double offset) {
        float[] img = new float[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                double u = 0.5 + ((x + 0.5) / W - 0.5 - tx) / s, v = 0.5 + ((y + 0.5) / H - 0.5 - ty) / s;
                img[y * W + x] = (float) (gain * noise(u * W, v * H) + offset);
            }
        }
        return img;
    }

    /** Smooth value noise with 6 px cells: aperiodic, so there is a single true match. */
    private static double noise(double col, double row) {
        double gx = col / 6 + 1000, gy = row / 6 + 1000;
        int ix = (int) gx, iy = (int) gy;
        double fx = gx - ix, fy = gy - iy;
        double top = cell(ix, iy) * (1 - fx) + cell(ix + 1, iy) * fx;
        double bot = cell(ix, iy + 1) * (1 - fx) + cell(ix + 1, iy + 1) * fx;
        return top * (1 - fy) + bot * fy;
    }

    private static int cell(int x, int y) {
        int h = x * 73856093 ^ y * 19349663;
        h ^= h >>> 13;
        h *= 0x5bd1e995;
        return (h >>> 8) & 255;
    }

    private static void check(double s, double tx, double ty) {
        float[] a = view(1, 0, 0, 1, 0);
        float[] b = view(s, tx, ty, 0.6, 40); // the other lens exposes differently
        float[] r = Align.estimate(a, b);
        assertNotNull(r);
        assertEquals(s, r[0], 0.004);
        assertEquals(tx, r[1], 0.004);
        assertEquals(ty, r[2], 0.004);
    }

    @Test
    public void recoversScaleAndShift() {
        check(1, 0, 0);
        check(1.03, 0.02, -0.015);
        check(0.955, -0.035, 0.01);
        check(1.07, 0.0, 0.04);
    }

    @Test
    public void flatSceneIsNotTrusted() {
        float[] flat = new float[W * H];
        assertNull(Align.estimate(flat, flat));
    }

    @Test
    public void composeAppliesResidualFirst() {
        float[] d = {1.1f, 0.02f, -0.01f}, r = {0.98f, 0.01f, 0.03f}, c = Align.compose(d, r);
        double q = 0.8, viaR = 0.5 + r[0] * (q - 0.5) + r[1], viaD = 0.5 + d[0] * (viaR - 0.5) + d[1];
        assertEquals(viaD, 0.5 + c[0] * (q - 0.5) + c[1], 1e-6);
    }
}
