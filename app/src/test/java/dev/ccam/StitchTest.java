package dev.ccam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StitchTest {
    private static final int W = 240, H = 320;
    private static final double F = 260;

    /** A smooth textured cylinder seen by a pinhole camera turned to angle a. */
    private static int[] frame(double a) {
        int[] px = new int[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                double t = (x - W / 2.0 + 0.5) / F;
                double col = F * (a + Math.atan(t)), row = (y - H / 2.0 + 0.5) / Math.sqrt(1 + t * t);
                int g = noise(col, row);
                px[y * W + x] = 0xFF000000 | g << 16 | g << 8 | g;
            }
        }
        return px;
    }

    /** Smooth value noise with 12 px cells: aperiodic, so there is a single true match. */
    private static int noise(double col, double row) {
        double gx = col / 12 + 1000, gy = row / 12 + 1000;
        int ix = (int) gx, iy = (int) gy;
        double fx = gx - ix, fy = gy - iy;
        double top = cell(ix, iy) * (1 - fx) + cell(ix + 1, iy) * fx;
        double bot = cell(ix, iy + 1) * (1 - fx) + cell(ix + 1, iy + 1) * fx;
        return (int) (top * (1 - fy) + bot * fy);
    }

    private static int cell(int x, int y) {
        int h = x * 73856093 ^ y * 19349663;
        h ^= h >>> 13;
        h *= 0x5bd1e995;
        return (h >>> 8) & 255;
    }

    @Test
    public void alignRecoversTrueOffsetsFromNoisyGyro() {
        double[] truth = {0, 0.3, 0.6};
        int[][] fr = {frame(truth[0]), frame(truth[1]), frame(truth[2])};
        double[] gyro = {0, 0.3 + 0.03, 0.6 - 0.02}; // ~8 px and ~5 px gyro error
        double[][] c = Stitch.align(fr, W, H, gyro, F);
        for (int i = 0; i < 3; i++) {
            assertEquals(F * truth[i], c[0][i], 1.5);
            assertEquals(0, c[1][i], 1.0);
        }
        Stitch.Pano p = Stitch.compose(fr, W, H, F, c[0], c[1]);
        double half = F * Math.atan(W / 2.0 / F);
        assertEquals(F * 0.6 + 2 * half, p.w, 2);
        assertTrue("cropped too much: " + p.h, p.h > 0.85 * H && p.h <= H);
    }
}
