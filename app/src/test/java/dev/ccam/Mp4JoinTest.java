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
}
