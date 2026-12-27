package net.sourceforge.opencamera.ultraraw;

import static org.junit.Assert.*;

import org.junit.Test;

public class DarkSceneExposureTest {
    private static final long BASE = 30_000_000L;

    @Test public void scenesTheSensorCanExposeAreNotDark() {
        assertFalse(DarkSceneExposure.isDark(260, 100));   // bright bathroom
        assertFalse(DarkSceneExposure.isDark(3080, 100));  // laundry by lamp light
        assertFalse(DarkSceneExposure.isDark(3200, 100));
        assertFalse(DarkSceneExposure.isDark(3200, 199));
        assertTrue(DarkSceneExposure.isDark(3200, 400));
    }

    @Test public void steadyHandsGetTheLongExposure() {
        assertEquals(120_000_000L, DarkSceneExposure.exposureNs(BASE, 400, 0.02f, 1f));
        assertEquals(DarkSceneExposure.MAX_EXPOSURE_NS, DarkSceneExposure.exposureNs(40_000_000L, 400, 0.02f, 1f));
        assertEquals(60_000_000L, DarkSceneExposure.exposureNs(BASE, 200, 0.02f, 1f));
    }

    @Test public void shakeZoomAndMissingGyroShortenIt() {
        assertEquals(54_000_000L, DarkSceneExposure.exposureNs(BASE, 400, 0.1f, 1f), 10_000L);
        assertEquals(BASE, DarkSceneExposure.exposureNs(BASE, 400, 1f, 1f));
        assertEquals(BASE, DarkSceneExposure.exposureNs(BASE, 400, 0.02f, 10f));
        assertEquals(60_000_000L, DarkSceneExposure.exposureNs(BASE, 400, 0f, 1f), 10_000L);
    }
}
