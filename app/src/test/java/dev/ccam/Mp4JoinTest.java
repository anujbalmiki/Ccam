package dev.ccam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class Mp4JoinTest {
    /** Two segments of 60 fps video and AAC audio: the second plays on right after the first. */
    @Test
    public void segmentsRunOn() {
        long v = 16_667, a = 21_333; // us per video frame, per AAC frame at 48 kHz
        // Segment 1: video 0..300 frames from t = 0, audio 0..234 frames from t = 0.
        long end1 = Math.max(Mp4Join.place(0, 0, Mp4Join.trackEnd(299 * v, 300 * v)),
                Mp4Join.place(0, 0, Mp4Join.trackEnd(233 * a, 234 * a)));
        assertEquals(301 * v, end1); // the longer track: video, plus one frame
        // Segment 2's samples start at 5000 us (audio) and 40000 us (video, the camera started late).
        long first = 5_000;
        assertEquals(end1, Mp4Join.place(end1, first, 5_000)); // the earliest sample lands at the end of segment 1
        assertEquals(end1 + 35_000, Mp4Join.place(end1, first, 40_000)); // video keeps its delay within the segment
        assertTrue(Mp4Join.place(end1, first, 5_000) > 300 * v); // after the last sample written: the muxer needs that
    }

    @Test
    public void singleSampleTrackEndsJustAfterIt() {
        assertEquals(1001, Mp4Join.trackEnd(1000, 1000));
    }

    /** Selfie colour fix: BT.2020 encode then BT.601 decode of the compensated colour gives the original back. */
    @Test
    public void selfieColoursSurviveThe601Headers() {
        float[] m = Gl.BT2020_AS_601;
        double[] src = {0.2, 0.7, 0.3};
        double[] g = new double[3];
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) g[r] += m[c * 3 + r] * src[c]; // column-major
        double[] yuv = yuv(g, 0.2627, 0.0593), back = rgb(yuv, 0.299, 0.114);
        for (int k = 0; k < 3; k++) org.junit.Assert.assertEquals(src[k], back[k], 1e-4);
    }

    @Test
    public void headersDifferingOnlyInColourTagsJoin() {
        byte[] a = {0x40, 1, 2, 3, 4, 5, 6, 7}, b = a.clone(), c = a.clone();
        b[5] = 9;
        c[1] = 9; c[2] = 9; c[3] = 9; c[4] = 9; c[5] = 9;
        org.junit.Assert.assertTrue(Mp4Join.colourTagsOnly(java.nio.ByteBuffer.wrap(a), java.nio.ByteBuffer.wrap(b)));
        org.junit.Assert.assertFalse(Mp4Join.colourTagsOnly(java.nio.ByteBuffer.wrap(a), java.nio.ByteBuffer.wrap(c)));
        org.junit.Assert.assertFalse(Mp4Join.colourTagsOnly(java.nio.ByteBuffer.wrap(a), java.nio.ByteBuffer.wrap(new byte[7])));
    }

    private static double[] yuv(double[] p, double kr, double kb) {
        double y = kr * p[0] + (1 - kr - kb) * p[1] + kb * p[2];
        return new double[]{y, (p[2] - y) / (2 * (1 - kb)), (p[0] - y) / (2 * (1 - kr))};
    }

    private static double[] rgb(double[] p, double kr, double kb) {
        double r = p[0] + 2 * (1 - kr) * p[2], b = p[0] + 2 * (1 - kb) * p[1];
        return new double[]{r, (p[0] - kr * r - kb * b) / (1 - kr - kb), b};
    }
}
