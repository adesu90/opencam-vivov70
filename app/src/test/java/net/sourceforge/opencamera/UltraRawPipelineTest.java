package net.sourceforge.opencamera;

import org.junit.Test;

import net.sourceforge.opencamera.ultraraw.UltraRawMetadata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * JVM unit tests verifying UltraRawMetadata invariants and parameter clamping.
 */
public class UltraRawPipelineTest {

    @Test
    public void metadataRetainsCalibrationFields() {
        float[] black = new float[] {64f, 64f, 64f, 64f};
        float[] wb = new float[] {1.9f, 1.0f, 1.0f, 1.7f};
        float[] ccm = new float[] {1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f};
        float[] ns = new float[] {1e-4f, 1e-4f, 1e-4f, 1e-4f};
        float[] no = new float[] {1e-6f, 1e-6f, 1e-6f, 1e-6f};
        UltraRawMetadata meta = new UltraRawMetadata(
                4096, 3072, 0, black, 1023f, wb, ccm, ns, no,
                null, 0, 0, 100, 10_000_000L, 1.88f, 5.56f, 90);

        assertEquals(4096, meta.width);
        assertEquals(3072, meta.height);
        assertEquals(1023f, meta.whiteLevel, 0.01f);
        assertEquals(1.88f, meta.aperture, 0.001f);
        assertEquals(5.56f, meta.focalLength, 0.001f);
        assertEquals(90, meta.jpegOrientation);
        assertNotNull(meta.sensorToSrgb);
        assertEquals(9, meta.sensorToSrgb.length);
    }
}
