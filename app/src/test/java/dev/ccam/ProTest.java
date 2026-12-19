package dev.ccam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ProTest {
    private static final float[] ID = {1, 0, 0, 0, 1, 0, 0, 0, 1};

    @Test
    public void warmerSettingMeansMoreBlueGain() {
        // With an identity XYZ-to-camera matrix the gains are the inverse of the light's XYZ white.
        float[] warm = Pro.kelvinGains(2500, ID, 6504, ID, 2856), cool = Pro.kelvinGains(7500, ID, 6504, ID, 2856);
        assertTrue(warm[1] > cool[1]); // a tungsten setting boosts blue
        assertTrue(warm[0] < cool[0]); // and cuts red
        float[] d65 = Pro.kelvinGains(6504, ID, 6504, ID, 2856); // D65 white is about X 0.95, Z 1.09
        assertEquals(1 / 0.95f, d65[0], 0.05f);
        assertEquals(1 / 1.09f, d65[1], 0.05f);
    }

    @Test
    public void interpolatesBetweenIlluminants() {
        float[] twice = {2, 0, 0, 0, 1, 0, 0, 0, 1}; // red reads double under illuminant 2
        float[] atA = Pro.kelvinGains(2856, ID, 6504, twice, 2856), atD65 = Pro.kelvinGains(6504, ID, 6504, twice, 2856);
        float[] plainA = Pro.kelvinGains(2856, ID, 6504, ID, 2856);
        assertEquals(plainA[0] / 2, atA[0], 0.01f); // all illuminant 2 at its own temperature
        assertEquals(Pro.kelvinGains(6504, ID, 6504, ID, 2856)[0], atD65[0], 0.01f); // all illuminant 1 at its own
    }
}
