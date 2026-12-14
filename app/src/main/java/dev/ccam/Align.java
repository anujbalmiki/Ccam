package dev.ccam;

/**
 * Lens handoff alignment, pure Java so it runs in JVM tests. Two small luma images of the same scene
 * (upright, uv x across, uv y up, row 0 at the bottom) from two lenses; finds the scale and shift that
 * line b up with a, by phase correlation at a few candidate scales (robust to the lenses' exposure
 * and colour differences). A transform {s, tx, ty} maps uv q to 0.5 + s(q - 0.5) + t.
 * shortcut: scale and shift only, no roll or lens distortion; add a rotation search if handoffs
 * still show a tilt.
 */
final class Align {
    static final int W = 64, H = 128;
    private static final double STEP = 0.02;
    private static final int SCALES = 11; // 0.90 to 1.10
    // shortcut: confidence floor and limits picked by reasoning, not on the phone; tune them if real
    // scenes get rejected (falls back to the static model) or wrong matches get through.
    private static final double MIN_PEAK = 0.06, MAX_SHIFT = 0.15;

    private Align() {
    }

    /** The transform r with a(q) = b(r(q)), or null when the images don't match confidently. */
    static float[] estimate(float[] a, float[] b) {
        double[][] fa = spectrum(a, 1);
        double[] peaks = new double[SCALES], best = null;
        int bi = 0;
        for (int i = 0; i < SCALES; i++) {
            double[] r = correlate(fa, b, scale(i));
            peaks[i] = r[0];
            if (best == null || r[0] > best[0]) {
                best = r;
                bi = i;
            }
        }
        double s = scale(bi);
        if (bi > 0 && bi < SCALES - 1) { // parabola through the peak heights around the best scale
            double den = peaks[bi - 1] - 2 * peaks[bi] + peaks[bi + 1];
            if (den < 0) {
                s += STEP * 0.5 * (peaks[bi - 1] - peaks[bi + 1]) / den;
                double[] r = correlate(fa, b, s);
                if (r[0] >= best[0] * 0.9) best = r;
                else s = scale(bi);
            }
        }
        double tx = s * best[1] / W, ty = s * best[2] / H;
        if (best[0] < MIN_PEAK || Math.abs(tx) > MAX_SHIFT || Math.abs(ty) > MAX_SHIFT) return null;
        return new float[]{(float) s, (float) tx, (float) ty};
    }

    /** d after r: uv q goes through r first, then d. */
    static float[] compose(float[] d, float[] r) {
        return new float[]{d[0] * r[0], d[0] * r[1] + d[1], d[0] * r[2] + d[2]};
    }

    private static double scale(int i) {
        return 1 + (i - SCALES / 2) * STEP;
    }

    /** {peak height, x shift, y shift in pixels} of b resampled at scale s against a's spectrum. */
    private static double[] correlate(double[][] fa, float[] b, double s) {
        double[][] fb = spectrum(b, s);
        double[] re = fb[0], im = fb[1];
        for (int k = 0; k < re.length; k++) { // conj(A) * B, magnitude dropped: only the phase is matched
            double r = fa[0][k] * re[k] + fa[1][k] * im[k], i = fa[0][k] * im[k] - fa[1][k] * re[k];
            double m = Math.hypot(r, i) + 1e-9;
            re[k] = r / m;
            im[k] = i / m;
        }
        fft2(re, im, true);
        int p = 0;
        for (int k = 1; k < re.length; k++) if (re[k] > re[p]) p = k;
        int px = p % W, py = p / W;
        double dx = px + sub(re[py * W + (px + W - 1) % W], re[p], re[py * W + (px + 1) % W]);
        double dy = py + sub(re[(py + H - 1) % H * W + px], re[p], re[(py + 1) % H * W + px]);
        if (dx > W / 2.0) dx -= W;
        if (dy > H / 2.0) dy -= H;
        return new double[]{re[p], dx, dy};
    }

    private static double sub(double l, double c, double r) {
        double den = l - 2 * c + r;
        return den < 0 ? 0.5 * (l - r) / den : 0;
    }

    /** Spectrum of img sampled at uv 0.5 + s(q - 0.5), mean removed, Hann windowed. */
    private static double[][] spectrum(float[] img, double s) {
        double[] re = new double[W * H], im = new double[W * H];
        double mean = 0;
        for (int y = 0; y < H; y++) {
            double fy = (0.5 + s * ((y + 0.5) / H - 0.5)) * H - 0.5;
            for (int x = 0; x < W; x++) {
                double fx = (0.5 + s * ((x + 0.5) / W - 0.5)) * W - 0.5;
                re[y * W + x] = bilinear(img, fx, fy);
                mean += re[y * W + x];
            }
        }
        mean /= W * H;
        for (int y = 0; y < H; y++) {
            double wy = 0.5 - 0.5 * Math.cos(2 * Math.PI * (y + 0.5) / H);
            for (int x = 0; x < W; x++) {
                re[y * W + x] = (re[y * W + x] - mean) * wy * (0.5 - 0.5 * Math.cos(2 * Math.PI * (x + 0.5) / W));
            }
        }
        fft2(re, im, false);
        return new double[][]{re, im};
    }

    private static double bilinear(float[] img, double x, double y) {
        x = Math.max(0, Math.min(W - 1, x));
        y = Math.max(0, Math.min(H - 1, y));
        int x0 = Math.min((int) x, W - 2), y0 = Math.min((int) y, H - 2);
        double fx = x - x0, fy = y - y0;
        int k = y0 * W + x0;
        return (img[k] * (1 - fx) + img[k + 1] * fx) * (1 - fy) + (img[k + W] * (1 - fx) + img[k + W + 1] * fx) * fy;
    }

    /** In-place 2D FFT of a W x H grid; the inverse is scaled by 1 / (W H). */
    private static void fft2(double[] re, double[] im, boolean inv) {
        double[] r = new double[W], i = new double[W];
        for (int y = 0; y < H; y++) {
            System.arraycopy(re, y * W, r, 0, W);
            System.arraycopy(im, y * W, i, 0, W);
            fft(r, i, inv);
            System.arraycopy(r, 0, re, y * W, W);
            System.arraycopy(i, 0, im, y * W, W);
        }
        double[] cr = new double[H], ci = new double[H];
        double n = inv ? 1.0 / (W * H) : 1;
        for (int x = 0; x < W; x++) {
            for (int y = 0; y < H; y++) {
                cr[y] = re[y * W + x];
                ci[y] = im[y * W + x];
            }
            fft(cr, ci, inv);
            for (int y = 0; y < H; y++) {
                re[y * W + x] = cr[y] * n;
                im[y * W + x] = ci[y] * n;
            }
        }
    }

    /** Iterative radix-2 FFT; length a power of two. */
    private static void fft(double[] re, double[] im, boolean inv) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = (inv ? 2 : -2) * Math.PI / len, wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int p = i + k, q = p + len / 2;
                    double xr = re[q] * cr - im[q] * ci, xi = re[q] * ci + im[q] * cr;
                    re[q] = re[p] - xr;
                    im[q] = im[p] - xi;
                    re[p] += xr;
                    im[p] += xi;
                    double t = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = t;
                }
            }
        }
    }
}
