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

    @Test public void onlyDimPreviewsTradeIsoForExposure() {
        assertTrue(DarkSceneExposure.isDim(1700, 45));    // laptop by lamp light
        assertFalse(DarkSceneExposure.isDim(3080, 121));  // laundry by lamp light
        assertFalse(DarkSceneExposure.isDim(281, 45));    // enough light already
        assertFalse(DarkSceneExposure.isDim(1700, -1));   // preview unreadable
    }

    @Test public void dimExposureKeepsBrightnessAndNeverShortens() {
        final long steady = DarkSceneExposure.dimExposureNs(BASE, 1700, 0.02f, 1f);
        assertEquals(60_000_000L, steady);
        assertEquals(850, DarkSceneExposure.isoFor(1700, BASE, steady));
        assertEquals(BASE, DarkSceneExposure.dimExposureNs(BASE, 1700, 1f, 1f));
        final long limited = DarkSceneExposure.dimExposureNs(BASE, 1050, 0.02f, 1f);
        assertEquals(45_000_000L, limited, 10_000L);
        assertEquals(700, DarkSceneExposure.isoFor(1050, BASE, limited), 1);
    }

    @Test public void shakeZoomAndMissingGyroShortenIt() {
        assertEquals(54_000_000L, DarkSceneExposure.exposureNs(BASE, 400, 0.1f, 1f), 10_000L);
        assertEquals(BASE, DarkSceneExposure.exposureNs(BASE, 400, 1f, 1f));
        assertEquals(BASE, DarkSceneExposure.exposureNs(BASE, 400, 0.02f, 10f));
        assertEquals(60_000_000L, DarkSceneExposure.exposureNs(BASE, 400, 0f, 1f), 10_000L);
    }
}
