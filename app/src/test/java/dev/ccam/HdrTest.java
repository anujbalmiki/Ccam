package dev.ccam;

import static org.junit.Assert.assertEquals;

import android.media.MediaCodecInfo.CodecProfileLevel;

import org.junit.Test;

public class HdrTest {
    @Test
    public void levelFitsSizeAndRate() {
        assertEquals(CodecProfileLevel.HEVCMainTierLevel4, Hdr.level(1920, 1080, 30));
        assertEquals(CodecProfileLevel.HEVCMainTierLevel41, Hdr.level(1920, 1080, 60));
        assertEquals(CodecProfileLevel.HEVCMainTierLevel5, Hdr.level(3840, 2160, 30));
        assertEquals(CodecProfileLevel.HEVCMainTierLevel51, Hdr.level(3840, 2160, 60));
        assertEquals(CodecProfileLevel.HEVCMainTierLevel52, Hdr.level(3840, 2160, 120));
        assertEquals(CodecProfileLevel.HEVCMainTierLevel6, Hdr.level(7680, 4320, 30));
        assertEquals(CodecProfileLevel.HEVCMainTierLevel4, Hdr.level(640, 480, 30)); // small clips: the lowest listed level
        assertEquals(-1, Hdr.level(15360, 8640, 30)); // past level 6.2
    }
}
