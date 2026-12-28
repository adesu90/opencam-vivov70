package net.sourceforge.opencamera;

import android.media.MediaRecorder;
import android.os.Build;

import net.sourceforge.opencamera.cameracontroller.CameraController2;
import net.sourceforge.opencamera.preview.ProMediaCodecVideoRecorder;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Unit tests for Vivo V70 (V2538 / PD2529) hardware detection, OriginOS 6 (Android 16)
 * Camera2 defaults, and Qualcomm StreamBasedFPSTable 60fps extraction.
 */
public class VivoDeviceProfileTest {

    @Test
    public void detectsVivoV70ModelAndDeviceIdentifiers() {
        assertTrue(VivoDeviceProfile.isVivoV70("vivo", "V2538", "V2538"));
        assertTrue(VivoDeviceProfile.isVivoV70("vivo", "V2538", "PD2529PF_EX"));
        assertTrue(VivoDeviceProfile.isVivoV70("vivo", "V2538", "PD2592PF_EX"));
        assertTrue(VivoDeviceProfile.isVivoV70("vivo", "V2538A", "generic"));
        assertTrue(VivoDeviceProfile.isVivoV70("vivo", "vivo V70", "generic"));
        assertTrue(VivoDeviceProfile.isVivoV70("vivo", "V70 5G", "generic"));
        assertTrue(VivoDeviceProfile.isVivoV70("Vivo", "unknown", "PD2529"));
    }

    @Test
    public void doesNotFalseMatchUnrelatedModelsOrManufacturers() {
        assertFalse(VivoDeviceProfile.isVivoV70("vivo", "V700", "PD2100"));
        assertFalse(VivoDeviceProfile.isVivoV70("vivo", "V2700", "PD2700"));
        assertFalse(VivoDeviceProfile.isVivoV70("vivo", "V2304", "PD2304"));
        assertFalse(VivoDeviceProfile.isVivoV70("samsung", "V2538", "PD2592PF_EX"));
        assertFalse(VivoDeviceProfile.isVivoV70("Google", "Pixel 9", "tokay"));
        assertFalse(VivoDeviceProfile.isVivoV70(null, "V2538", null));
    }

    @Test
    public void defaultsToCamera2OnVivoV70AndOriginOS6() {
        // Vivo V70 on OriginOS 6 (Android 16 / API 36)
        assertTrue(VivoDeviceProfile.shouldDefaultToCamera2(
                "vivo", "V2538", "PD2592PF_EX", 36, true, true));
        // Still defaults to Camera2 on V70 even if a vendor auxiliary ID reports lower level
        assertTrue(VivoDeviceProfile.shouldDefaultToCamera2(
                "vivo", "V2538", "PD2592PF_EX", 36, true, false));
        // Never forces Camera2 if device reports no Camera2 support
        assertFalse(VivoDeviceProfile.shouldDefaultToCamera2(
                "vivo", "V2538", "PD2592PF_EX", 36, false, false));
        // Modern Vivo on Android 14+ with full HAL3 support
        assertTrue(VivoDeviceProfile.shouldDefaultToCamera2(
                "vivo", "V2400", "PD2400", 34, true, true));
        // Older Vivo on Android 11 does not change legacy behavior
        assertFalse(VivoDeviceProfile.shouldDefaultToCamera2(
                "vivo", "V2025", "PD2025", 30, true, true));
        // Non-Vivo devices are untouched
        assertFalse(VivoDeviceProfile.shouldDefaultToCamera2(
                "Google", "Pixel 9", "tokay", 36, true, true));
    }

    @Test
    public void hardwareDefaultsScopedToVivoV70AndOriginOS6() {
        assertTrue(VivoDeviceProfile.shouldApplyV70HardwareDefaults("vivo", "V2538", "V2538", 36));
        assertTrue(VivoDeviceProfile.shouldApplyV70HardwareDefaults("vivo", "X200 Pro", "PD2405", 36));
        assertFalse(VivoDeviceProfile.shouldApplyV70HardwareDefaults("vivo", "V2109", "PD2109", 33));
        assertFalse(VivoDeviceProfile.shouldApplyV70HardwareDefaults("samsung", "SM-S926B", "e2s", 36));
    }

    @Test
    public void extracts60FpsFromQualcommStreamBasedFpsTable() {
        // Exact format observed on Vivo V70 (V2538) Camera 0 & Camera 1: [w, h, minFps, maxFps]
        int[] table = new int[] {
                3840, 2160, 30, 60,
                3840, 2160, 60, 60,
                1920, 1080, 30, 60,
                1920, 1080, 60, 60,
                1280, 720,  60, 60,
                // High-speed 120fps entry must stay ignored for normal-session path
                1920, 1080, 120, 120
        };

        assertEquals(60, CameraController2.getQualcommStreamBasedMaxFps(table, 3840, 2160));
        assertEquals(60, CameraController2.getQualcommStreamBasedMaxFps(table, 1920, 1080));
        assertEquals(60, CameraController2.getQualcommStreamBasedMaxFps(table, 1280, 720));
        assertEquals(0, CameraController2.getQualcommStreamBasedMaxFps(table, 4096, 3072));
        assertEquals(0, CameraController2.getQualcommStreamBasedMaxFps(null, 1920, 1080));

        List<int[]> aeRanges = new ArrayList<>();
        aeRanges.add(new int[] { 15, 30 });
        aeRanges.add(new int[] { 30, 30 });
        CameraController2.mergeQualcommStreamBasedFpsRanges(aeRanges, table);

        // Expect [15,30], [30,30], [30,60], [60,60] — deduplicated and excluding [120,120]
        assertEquals(4, aeRanges.size());
        assertArrayEquals(new int[] { 30, 60 }, aeRanges.get(2));
        assertArrayEquals(new int[] { 60, 60 }, aeRanges.get(3));
    }

    @Test
    public void finds60FpsSensorModeIndexFromQualcommSensorModeTable() {
        // Exact org.quic.camera2.sensormode.info.SensorModeTable from Vivo V70 Camera 0 (IMX766)
        int[] backTable = new int[] {
                12, 3,
                8192, 6144, 15,
                4096, 3072, 30,
                4096, 3072, 30,
                4096, 2304, 30,
                3840, 2160, 60,
                3840, 2160, 60,
                1920, 1080, 120,
                1920, 1080, 240,
                1920, 1440, 30,
                4096, 2304, 30,
                1920, 1080, 120,
                4096, 3072, 30
        };
        assertEquals(4, CameraController2.findQualcommSensorModeIndexForFps(backTable, 60));

        // Exact SensorModeTable from Vivo V70 Camera 1 (Front S5KJN1)
        int[] frontTable = new int[] {
                11, 3,
                8160, 6144, 10,
                4080, 3072, 30,
                4080, 2296, 30,
                3840, 2160, 60,
                4080, 2296, 30,
                2032, 1536, 30,
                2032, 1136, 30,
                3264, 2448, 30,
                3264, 1836, 30,
                4080, 2616, 30,
                4080, 2616, 30
        };
        assertEquals(3, CameraController2.findQualcommSensorModeIndexForFps(frontTable, 60));

        // Missing/malformed/no-60fps tables safely return -1
        assertEquals(-1, CameraController2.findQualcommSensorModeIndexForFps(null, 60));
        assertEquals(-1, CameraController2.findQualcommSensorModeIndexForFps(new int[] { 1, 3, 4096, 3072, 30 }, 60));
        assertEquals(-1, CameraController2.findQualcommSensorModeIndexForFps(new int[] { 5, 3, 3840, 2160, 60 }, 60));
    }

    @Test
    public void computesSafeVbrTargetBitrateWithinHardwareCeiling() {
        // SM7750 HEVC encoder/decoder ceiling is 100 Mbps -> 72% safe target leaves ~28% VBR peak headroom
        assertEquals(72_000_000, ProMediaCodecVideoRecorder.computeSafeTargetBitrate(100_000_000, 100_000_000));
        assertEquals(72_000_000, ProMediaCodecVideoRecorder.computeSafeTargetBitrate(200_000_000, 100_000_000));
        // Requests already below the 72% safe ceiling remain untouched
        assertEquals(50_000_000, ProMediaCodecVideoRecorder.computeSafeTargetBitrate(50_000_000, 100_000_000));
        assertEquals(72_000_000, ProMediaCodecVideoRecorder.computeSafeTargetBitrate(72_000_000, 100_000_000));
        // Unknown hardware max passes through the requested bitrate
        assertEquals(100_000_000, ProMediaCodecVideoRecorder.computeSafeTargetBitrate(100_000_000, 0));
    }

    @Test
    public void selectsProMediaCodecRecorderFor60FpsAnd10BitOnly() {
        final int mp4 = MediaRecorder.OutputFormat.MPEG_4;
        final int hevc = MediaRecorder.VideoEncoder.HEVC;
        final int h264 = MediaRecorder.VideoEncoder.H264;

        // Enabled on API 29+ Camera2 normal-speed MP4 for 60fps or 10-bit HDR
        assertTrue(ProMediaCodecVideoRecorder.shouldUseFor(
                Build.VERSION_CODES.Q, true, false, false, mp4, hevc, 60, "hlg10"));
        assertTrue(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, false, false, mp4, hevc, 60, "off"));
        assertTrue(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, false, false, mp4, hevc, 30, "hlg10"));
        assertTrue(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, false, false, mp4, h264, 60, "off"));

        // Disabled for 30fps SDR, high-speed 120fps, time-lapse, Camera1, older Android, or 3GPP
        assertFalse(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, false, false, mp4, hevc, 30, "off"));
        assertFalse(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, true, false, mp4, hevc, 120, "off"));
        assertFalse(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, false, true, mp4, hevc, 60, "hlg10"));
        assertFalse(ProMediaCodecVideoRecorder.shouldUseFor(
                36, false, false, false, mp4, hevc, 60, "hlg10"));
        assertFalse(ProMediaCodecVideoRecorder.shouldUseFor(
                Build.VERSION_CODES.P, true, false, false, mp4, hevc, 60, "hlg10"));
        assertFalse(ProMediaCodecVideoRecorder.shouldUseFor(
                36, true, false, false, MediaRecorder.OutputFormat.THREE_GPP, hevc, 60, "off"));
    }

    @Test
    public void eisTableOnlyMatchesListedVideoModes() {
        // entries as reported by the V70 main camera
        int[] table = {
                12, 1920, 1080, 1, 1, 30, 3, 1, -1, 0, 0, 0, 3, 0, 0, 8, 0, 0, 0,
                12, 3840, 2160, 1, 1, 30, 3, 0, -1, 0, 0, 0, 0, 0, 0, 8, 0, 0, 0,
                12, 3840, 2160, 1, 1, 60, 3, 0, -1, 0, 0, 0, 0, 0, 0, 8, 1, 0, 0};
        assertTrue(VivoDeviceProfile.eisConfigsSupport(table, 3840, 2160, 60));
        assertTrue(VivoDeviceProfile.eisConfigsSupport(table, 3840, 2160, 24));
        assertTrue(VivoDeviceProfile.eisConfigsSupport(table, 1920, 1080, 30));
        assertFalse(VivoDeviceProfile.eisConfigsSupport(table, 1920, 1080, 60));
        assertFalse(VivoDeviceProfile.eisConfigsSupport(table, 2560, 1440, 30));
        assertFalse(VivoDeviceProfile.eisConfigsSupport(table, 3840, 2160, 120));
        assertFalse(VivoDeviceProfile.eisConfigsSupport(null, 3840, 2160, 30));
        assertFalse(VivoDeviceProfile.eisConfigsSupport(new int[]{12, 3840, 2160}, 3840, 2160, 30));
    }
}
