package dev.ccam;

import java.util.Arrays;

/**
 * Pure-Java panorama stitcher for frames taken while the phone turns in place.
 * Each frame is projected onto a cylinder at the yaw the gyro reported, the gyro estimate is
 * refined by matching each overlap (coarse then fine), and neighbours meet at a feathered seam
 * halfway between their centres. The result is cropped to the rows every frame covers.
 * shortcut: no feature matching, exposure compensation or roll correction (AE/AWB are locked
 * instead); move to OpenCV's Stitcher through a JNI shim (needs the NDK) if seams show ghosting.
 */
final class Stitch {
    static final class Pano {
        final int[] px;
        final int w, h;

        Pano(int[] px, int w, int h) {
            this.px = px;
            this.w = w;
            this.h = h;
        }
    }

    private static final int BAND = 96; // seam feather width in pixels

    private Stitch() {
    }

    /** frames: upright ARGB images, w x h each. yaw: radians, increasing to the right. f: focal length in pixels. */
    static Pano stitch(int[][] frames, int w, int h, double[] yaw, double f) {
        Integer[] order = new Integer[frames.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(yaw[a], yaw[b]));
        int[][] fr = new int[frames.length][];
        double[] y = new double[frames.length];
        for (int i = 0; i < order.length; i++) {
            fr[i] = frames[order[i]];
            y[i] = yaw[order[i]];
        }
        double[][] c = align(fr, w, h, y, f);
        return compose(fr, w, h, f, c[0], c[1]);
    }

    /** Frame centres on the cylinder in pixels, {x[], y[]}, frame 0 at (0, 0). Frames must be sorted by yaw. */
    static double[][] align(int[][] fr, int w, int h, double[] yaw, double f) {
        int n = fr.length;
        double half = f * Math.atan(w / 2.0 / f);
        double[] cx = new double[n], cy = new double[n];
        short[] prevCoarse = warpGray(fr[0], w, h, f, half, 4), prevFine = warpGray(fr[0], w, h, f, half, 1);
        int gw4 = (int) (2 * half / 4), gh4 = h / 4, gw1 = (int) (2 * half), gh1 = h;
        for (int i = 1; i < n; i++) {
            short[] coarse = warpGray(fr[i], w, h, f, half, 4), fine = warpGray(fr[i], w, h, f, half, 1);
            int pred = (int) Math.round(f * (yaw[i] - yaw[i - 1]) / 4);
            // Coarse: +-96 px around the gyro estimate (sensor and frame timestamps differ), +-48 px vertically.
            int[] d = match(prevCoarse, coarse, gw4, gh4, pred, 0, 24, 12, 2);
            d = match(prevFine, fine, gw1, gh1, d[0] * 4, d[1] * 4, 4, 4, 4);
            cx[i] = cx[i - 1] + d[0];
            cy[i] = cy[i - 1] + d[1];
            prevCoarse = coarse;
            prevFine = fine;
        }
        return new double[][]{cx, cy};
    }

    /** Luma of the frame warped onto the cylinder, one sample every ds pixels; -1 outside the frame. */
    private static short[] warpGray(int[] px, int w, int h, double f, double half, int ds) {
        int gw = (int) (2 * half / ds), gh = h / ds;
        short[] g = new short[gw * gh];
        for (int gx = 0; gx < gw; gx++) {
            double t = (gx * ds - half) / f;
            int xs = (int) (f * Math.tan(t) + w / 2.0);
            double inv = 1 / Math.cos(t);
            for (int gy = 0; gy < gh; gy++) {
                int ys = (int) ((gy * ds - h / 2.0) * inv + h / 2.0);
                short v = -1;
                if (xs >= 0 && xs < w && ys >= 0 && ys < h) {
                    int p = px[ys * w + xs];
                    v = (short) ((((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8);
                }
                g[gy * gw + gx] = v;
            }
        }
        return g;
    }

    /** Offset of b relative to a (grid pixels) with the lowest mean abs difference near (px, py). */
    private static int[] match(short[] a, short[] b, int gw, int gh, int px, int py, int rx, int ry, int step) {
        double best = Double.MAX_VALUE;
        int[] out = {px, py};
        for (int dy = py - ry; dy <= py + ry; dy++) {
            for (int dx = px - rx; dx <= px + rx; dx++) {
                long sum = 0;
                int count = 0;
                for (int y = Math.max(0, -dy); y < Math.min(gh, gh - dy); y += step) {
                    int ra = (y + dy) * gw, rb = y * gw;
                    for (int x = Math.max(0, -dx); x < Math.min(gw, gw - dx); x += step) {
                        int va = a[ra + x + dx], vb = b[rb + x];
                        if (va < 0 || vb < 0) continue;
                        sum += Math.abs(va - vb);
                        count++;
                    }
                }
                if (count < 200) continue;
                // A small pull towards the estimate keeps flat areas (sky, walls) from drifting.
                double cost = (double) sum / count + 0.05 * (Math.abs(dx - px) + Math.abs(dy - py));
                if (cost < best) {
                    best = cost;
                    out = new int[]{dx, dy};
                }
            }
        }
        return out;
    }

    static Pano compose(int[][] fr, int w, int h, double f, double[] cx, double[] cy) {
        int n = fr.length;
        double half = f * Math.atan(w / 2.0 / f);
        double[] seam = new double[Math.max(0, n - 1)], band = new double[seam.length];
        for (int j = 0; j < n - 1; j++) {
            seam[j] = (cx[j] + cx[j + 1]) / 2;
            band[j] = Math.max(1, Math.min(BAND, 0.8 * (2 * half - (cx[j + 1] - cx[j]))));
        }
        double x0 = cx[0] - half;
        int width = (int) (cx[n - 1] + half - x0);
        int[] fa = new int[width], fb = new int[width];
        float[] ft = new float[width];
        // Pass 1: which frames feed each column, and the rows all of them cover (cylinder edges curve in).
        double top = -1e9, bottom = 1e9;
        int k = 0;
        for (int x = 0; x < width; x++) {
            double c = x0 + x + 0.5;
            while (k < n - 1 && c >= seam[k]) k++;
            int a = k, b = k;
            double t = 0;
            if (k < n - 1 && c > seam[k] - band[k] / 2) {
                b = k + 1;
                t = (c - (seam[k] - band[k] / 2)) / band[k];
            } else if (k > 0 && c < seam[k - 1] + band[k - 1] / 2) {
                a = k - 1;
                t = (c - (seam[k - 1] - band[k - 1] / 2)) / band[k - 1];
            }
            fa[x] = a;
            fb[x] = b;
            ft[x] = (float) t;
            for (int i : new int[]{a, b}) {
                double cos = Math.cos((c - cx[i]) / f);
                top = Math.max(top, cy[i] + h / 2.0 * (1 - cos));
                bottom = Math.min(bottom, cy[i] + h / 2.0 * (1 + cos));
            }
        }
        int y0 = (int) Math.ceil(top), height = (int) Math.floor(bottom) - y0;
        int[] out = new int[width * height];
        // Pass 2: sample and blend.
        for (int x = 0; x < width; x++) {
            double c = x0 + x + 0.5;
            int a = fa[x], b = fb[x];
            int wb = Math.round(ft[x] * 256);
            double ta = (c - cx[a]) / f, tb = (c - cx[b]) / f;
            double xa = f * Math.tan(ta) + w / 2.0 - 0.5, xb = f * Math.tan(tb) + w / 2.0 - 0.5;
            double ia = 1 / Math.cos(ta), ib = 1 / Math.cos(tb);
            for (int y = 0; y < height; y++) {
                double yc = y0 + y + 0.5;
                int p = sample(fr[a], w, h, xa, (yc - cy[a] - h / 2.0) * ia + h / 2.0 - 0.5);
                if (a != b && wb > 0) {
                    int q = sample(fr[b], w, h, xb, (yc - cy[b] - h / 2.0) * ib + h / 2.0 - 0.5);
                    p = mix(p, q, wb);
                }
                out[y * width + x] = p;
            }
        }
        return new Pano(out, width, height);
    }

    /** Bilinear sample, clamped to the frame. */
    private static int sample(int[] px, int w, int h, double x, double y) {
        x = Math.max(0, Math.min(w - 1.001, x));
        y = Math.max(0, Math.min(h - 1.001, y));
        int ix = (int) x, iy = (int) y;
        int fx = (int) ((x - ix) * 256), fy = (int) ((y - iy) * 256);
        int i = iy * w + ix;
        return mix(mix(px[i], px[i + 1], fx), mix(px[i + w], px[i + w + 1], fx), fy);
    }

    /** p * (256 - t) + q * t, per channel, t in 0..256; alpha forced opaque. */
    private static int mix(int p, int q, int t) {
        int s = 256 - t;
        int r = (((p >> 16) & 255) * s + ((q >> 16) & 255) * t) >> 8;
        int g = (((p >> 8) & 255) * s + ((q >> 8) & 255) * t) >> 8;
        int b = ((p & 255) * s + (q & 255) * t) >> 8;
        return 0xFF000000 | r << 16 | g << 8 | b;
    }
}
