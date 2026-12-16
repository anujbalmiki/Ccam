package dev.ccam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TrimTest {
    private static final long[] SYNC = {33_000, 1_033_000, 2_033_000, 3_033_000}; // a key frame each second, video late by 33 ms

    @Test
    public void startsAtTheKeyFrameAtOrBefore() {
        assertEquals(1_033_000, Trim.keyStart(SYNC, 1_500_000));
        assertEquals(2_033_000, Trim.keyStart(SYNC, 2_033_000)); // exactly on a key frame
        assertEquals(3_033_000, Trim.keyStart(SYNC, 9_000_000)); // past the last one
    }

    @Test
    public void beforeTheFirstKeyFrameStartsAtIt() {
        assertEquals(33_000, Trim.keyStart(SYNC, 0));
        assertEquals(0, Trim.keyStart(new long[0], 500_000));
    }

    @Test
    public void keepsSamplesFromStartUpToEnd() {
        long start = Trim.keyStart(SYNC, 1_500_000), to = 2_500_000;
        assertFalse(Trim.keep(1_000_000, start, to)); // audio before the key frame: video can't show it
        assertTrue(Trim.keep(start, start, to));
        assertTrue(Trim.keep(2_499_999, start, to));
        assertFalse(Trim.keep(to, start, to));
    }
}
