package dev.ccam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WindFilterTest {
    /** RMS of a filtered stereo sine after the filter settles. */
    private static double rmsAfter(double hz) {
        int rate = 48000, ch = 2, n = rate * ch; // one second
        short[] s = new short[n];
        for (int i = 0; i < n; i++) s[i] = (short) (10000 * Math.sin(2 * Math.PI * hz * (i / ch) / rate));
        new WindFilter.HighPass(rate, ch, WindFilter.CUTOFF_HZ).apply(s, n);
        double sum = 0;
        for (int i = n / 2; i < n; i++) sum += (double) s[i] * s[i];
        return Math.sqrt(sum / (n / 2.0));
    }

    @Test
    public void cutsRumbleKeepsVoice() {
        double in = 10000 / Math.sqrt(2);
        assertTrue(rmsAfter(20) < in * 0.05); // wind rumble: down more than 26 dB
        assertEquals(in, rmsAfter(1000), in * 0.02); // voice band: unchanged
        assertEquals(in / Math.sqrt(2), rmsAfter(WindFilter.CUTOFF_HZ), in * 0.03); // -3 dB at the cutoff
    }

    @Test
    public void levelBar() {
        assertEquals("", MainActivity.levelBar(0));
        assertEquals("  ▮▮▮▮▮▮▮▮▮▮▮▮", MainActivity.levelBar(32767));
        assertEquals("  ▮▮▮▮▮▮▯▯▯▯▯▯", MainActivity.levelBar(1036)); // -30 dBFS: half of the -60..0 scale
    }
}
