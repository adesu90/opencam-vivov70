package net.sourceforge.opencamera.ultraraw;

/**
 * Longer Ultra Detail base exposure for scenes the preview auto exposure cannot reach with the
 * sensor alone. The trigger is the preview's post-RAW boost, not ISO: a lamp-lit room can sit at
 * ISO 3080 while still being correctly exposed (boost 100), and must be left untouched.
 */
public final class DarkSceneExposure {
    /** Preview boost (100 = none) from which the sensor is at least one stop short of light. */
    static final int MIN_BOOST = 200;
    static final int SENSOR_LIMIT_ISO = 3200;
    static final long MAX_EXPOSURE_NS = 125_000_000L;
    /** Hand rotation (rad/s) times seconds that OIS still keeps acceptably sharp at 1x. */
    static final float MAX_ROTATION_RAD = 0.0054f;
    /** Assumed hand rotation when the gyroscope has not reported anything yet. */
    static final float UNKNOWN_ROTATION = 0.09f;

    private DarkSceneExposure() {
    }

    public static boolean isDark(int previewIso, int previewBoost) {
        return previewIso >= SENSOR_LIMIT_ISO && previewBoost >= MIN_BOOST;
    }

    /**
     * @param baseNs   exposure Ultra Detail would normally use; never shortened
     * @param radPerSec recent hand rotation, <= 0 if unknown
     * @param zoom     zoom ratio, blur grows with it
     */
    public static long exposureNs(long baseNs, int previewBoost, float radPerSec, float zoom) {
        final float rotation = (radPerSec > 0.0f ? radPerSec : UNKNOWN_ROTATION) * Math.max(1.0f, zoom);
        final double steadyNs = MAX_ROTATION_RAD / rotation * 1e9;
        final double wantedNs = baseNs * (previewBoost / 100.0);
        return Math.max(baseNs, (long) Math.min(MAX_EXPOSURE_NS, Math.min(steadyNs, wantedNs)));
    }
}
