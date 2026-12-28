package net.sourceforge.opencamera;

import android.os.Build;

import java.util.Locale;

/**
 * Hardware profile and default setting recommendations for Vivo devices,
 * specifically tuned for the Vivo V70 5G (model V2538 / PD2592, Snapdragon 7 Gen 4,
 * ZEISS 50MP OIS Main + 50MP 3x OIS Telephoto + 8MP Ultra-Wide + 50MP AF Front,
 * 1.5K 120Hz AMOLED, OriginOS 6 / Android 16).
 *
 * Pure-Java overloads accept explicit Build fields so defaults can be unit-tested
 * on the host JVM without mocking android.os.Build.
 */
public final class VivoDeviceProfile {
    /** Recommended JPEG quality for Vivo V70's 50MP ZEISS sensors + UFS 4.1 storage. */
    public static final String VIVO_V70_DEFAULT_JPEG_QUALITY = "95";

    /** Recommended video format leveraging Snapdragon 7 Gen 4's hardware HEVC encoder. */
    public static final String VIVO_V70_DEFAULT_VIDEO_FORMAT = "preference_video_output_format_mpeg4_hevc";

    /** Camera2 API preference value. */
    public static final String CAMERA_API_CAMERA2 = "preference_camera_api_camera2";

    private VivoDeviceProfile() {
    }

    public static boolean isVivoDevice() {
        return isVivoDevice(Build.MANUFACTURER);
    }

    public static boolean isVivoDevice(String manufacturer) {
        if (manufacturer == null) {
            return false;
        }
        String m = manufacturer.toLowerCase(Locale.US);
        return m.contains("vivo") || m.contains("iqoo");
    }

    /** Number of ints per entry in the com.vivo.EisConfigs table. */
    private static final int EIS_CONFIG_STRIDE = 19;

    /**
     * Whether vivo's private EIS table (com.vivo.EisConfigs) lists a video mode. Each entry is
     * EIS_CONFIG_STRIDE ints: [id, width, height, ?, ?, fps, ...].
     */
    public static boolean eisConfigsSupport(int[] eisConfigs, int width, int height, int fps) {
        if (eisConfigs == null || eisConfigs.length % EIS_CONFIG_STRIDE != 0) {
            return false;
        }
        int tableFps = fps <= 30 ? 30 : fps; // the table has no separate entries for 24/25fps
        for (int i = 0; i < eisConfigs.length; i += EIS_CONFIG_STRIDE) {
            if (eisConfigs[i + 1] == width && eisConfigs[i + 2] == height && eisConfigs[i + 5] == tableFps) {
                return true;
            }
        }
        return false;
    }

    public static boolean isVivoV70() {
        return isVivoV70(Build.MANUFACTURER, Build.MODEL, Build.DEVICE);
    }

    public static boolean isVivoV70(String manufacturer, String model, String device) {
        if (!isVivoDevice(manufacturer)) {
            return false;
        }
        return matchesV70Identifier(model) || matchesV70Identifier(device);
    }

    private static boolean matchesV70Identifier(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String v = value.toUpperCase(Locale.US).trim();
        // Official Vivo V70 5G identifiers: model V2538 (e.g. V2538, V2538A),
        // firmware/board codes PD2529 / PD2592 (e.g. PD2529PF_EX), or marketing model string "V70".
        if (v.contains("V2538") || v.contains("PD2529") || v.contains("PD2592")) {
            return true;
        }
        // Match standalone "V70" token (e.g. "vivo V70", "V70 5G", "V70") without matching "V700".
        int idx = v.indexOf("V70");
        while (idx >= 0) {
            boolean leftOk = (idx == 0) || !Character.isLetterOrDigit(v.charAt(idx - 1));
            int after = idx + 3;
            boolean rightOk = (after == v.length()) || !Character.isDigit(v.charAt(after));
            if (leftOk && rightOk) {
                return true;
            }
            idx = v.indexOf("V70", idx + 1);
        }
        return false;
    }

    public static boolean isOriginOS6OrNewer() {
        return isOriginOS6OrNewer(Build.MANUFACTURER, Build.VERSION.SDK_INT);
    }

    public static boolean isOriginOS6OrNewer(String manufacturer, int sdkInt) {
        // OriginOS 6 is built on Android 16 (API 36).
        return isVivoDevice(manufacturer) && sdkInt >= 36;
    }

    /**
     * Whether this Vivo device should default to Camera2 API on first launch.
     * Vivo V70 (Snapdragon 7 Gen 4 / OriginOS 6) natively runs Camera2 HAL3 and
     * requires Camera2 for multi-lens access, OIS/EIS control, RAW, manual controls,
     * and OMT streaming without a forced restart.
     */
    public static boolean shouldDefaultToCamera2(
            String manufacturer,
            String model,
            String device,
            int sdkInt,
            boolean supportsCamera2,
            boolean allSupportsCamera2) {
        if (!supportsCamera2 || !isVivoDevice(manufacturer)) {
            return false;
        }
        if (isVivoV70(manufacturer, model, device)) {
            return true;
        }
        // Modern Vivo/iQOO devices on Android 14+ (OriginOS 4/5/6) with HAL3 cameras.
        return sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && (allSupportsCamera2 || sdkInt >= 36);
    }

    /**
     * Whether Vivo V70 hardware-tuned photo/video defaults should be applied on first launch
     * (or settings reset).
     */
    public static boolean shouldApplyV70HardwareDefaults(
            String manufacturer,
            String model,
            String device,
            int sdkInt) {
        return isVivoV70(manufacturer, model, device) || isOriginOS6OrNewer(manufacturer, sdkInt);
    }
}
