package dev.ccam;

import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaCodecList;
import android.media.MediaFormat;

import java.util.Arrays;

/** 10-bit HLG video: the HEVC Main10 level a clip needs and whether this phone's encoder can take it. */
final class Hdr {
    // H.265 table A.8, main tier from level 4 up: max luma picture size, max luma samples per second.
    // shortcut: size and rate only, not bitrate (100 Mbps 4K60 is over the 5.1 main tier cap, players
    // ignore that in practice); pick a high tier level if a player refuses the files.
    private static final long[][] LEVELS = {
            {CodecProfileLevel.HEVCMainTierLevel4, 2_228_224, 66_846_720L},
            {CodecProfileLevel.HEVCMainTierLevel41, 2_228_224, 133_693_440L},
            {CodecProfileLevel.HEVCMainTierLevel5, 8_912_896, 267_386_880L},
            {CodecProfileLevel.HEVCMainTierLevel51, 8_912_896, 534_773_760L},
            {CodecProfileLevel.HEVCMainTierLevel52, 8_912_896, 1_069_547_520L},
            {CodecProfileLevel.HEVCMainTierLevel6, 35_651_584, 1_069_547_520L},
            {CodecProfileLevel.HEVCMainTierLevel61, 35_651_584, 2_139_095_040L},
            {CodecProfileLevel.HEVCMainTierLevel62, 35_651_584, 4_278_190_080L},
    };

    /** Lowest HEVC level (a CodecProfileLevel constant) that holds w x h at fps, or -1 if none does. */
    static int level(int w, int h, int fps) {
        long ps = (long) w * h;
        for (long[] l : LEVELS) if (ps <= l[1] && ps * fps <= l[2]) return (int) l[0];
        return -1;
    }

    /** level() if an HEVC encoder on this phone does Main10 at that level, size and rate; else -1. */
    static int main10Level(int w, int h, int fps) {
        int want = level(w, h, fps);
        if (want < 0) return -1;
        String hevc = MediaFormat.MIMETYPE_VIDEO_HEVC;
        for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!ci.isEncoder() || !Arrays.asList(ci.getSupportedTypes()).contains(hevc)) continue;
            MediaCodecInfo.CodecCapabilities c = ci.getCapabilitiesForType(hevc);
            if (!c.getVideoCapabilities().areSizeAndRateSupported(w, h, fps)) continue;
            // Level constants grow with the level, and a high tier level covers the main tier one.
            for (CodecProfileLevel pl : c.profileLevels) {
                if (pl.profile == CodecProfileLevel.HEVCProfileMain10 && pl.level >= want) return want;
            }
        }
        return -1;
    }
}
