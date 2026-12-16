package dev.ccam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ExifGpsTest {
    @Test
    public void degreesMinutesSeconds() {
        assertEquals("37/1,25/1,19140/1000", NightCapture.dms(37.42198333)); // 37° 25' 19.14"
        assertEquals("122/1,5/1,2400/1000", NightCapture.dms(-122.0840)); // sign goes in the REF tag
        assertEquals("0/1,0/1,0/1000", NightCapture.dms(0));
        assertEquals("13/1,0/1,0/1000", NightCapture.dms(12.9999999)); // rounds up into the next degree, no 60"
    }
}
