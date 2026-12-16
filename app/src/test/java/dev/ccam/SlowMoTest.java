package dev.ccam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class SlowMoTest {
    // com.mediatek.smvrfeature.availableSmvrModes on the main camera of the edge 60 pro.
    private static final int[] PHONE = {1280, 720, 240, 8, 1920, 1080, 120, 4};

    @Test
    public void picksTheEntryForTheRate() {
        assertArrayEquals(new int[]{1920, 1080, 120, 4}, SlowMo.pick(PHONE, 120));
        assertArrayEquals(new int[]{1280, 720, 240, 8}, SlowMo.pick(PHONE, 240));
    }

    @Test
    public void largestSizeWinsAndJunkIsIgnored() {
        int[] modes = {1280, 720, 120, 4, 1920, 1080, 120, 4, 3840, 2160, 120, 0, 640};
        assertArrayEquals(new int[]{1920, 1080, 120, 4}, SlowMo.pick(modes, 120));
    }

    @Test
    public void noModeNoSlowMotion() {
        assertNull(SlowMo.pick(PHONE, 960));
        assertNull(SlowMo.pick(null, 120));
        assertNull(SlowMo.pick(new int[0], 120));
    }
}
