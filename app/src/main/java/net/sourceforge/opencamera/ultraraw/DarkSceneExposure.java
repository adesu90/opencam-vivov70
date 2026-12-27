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

    /** Dim scenes: preview median luma (0..255). Lit rooms, even at ISO 3080, sit far above this. */
    static final int DIM_MEDIAN = 75;
    static final int DIM_MIN_ISO = 1000;
    /** Below this ISO the rendering cleans shadows differently, so ISO is not traded further down. */
    static final int DIM_LOWEST_ISO = 700;

    private DarkSceneExposure() {
    }

    /** Whether a scene at this ISO may turn out dim, so hand rotation is worth measuring already. */
    public static boolean mayBeDim(int previewIso) {
        return previewIso >= DIM_MIN_ISO;
    }

    /** @param previewMedian median luma of the preview picture, negative if unknown */
    public static boolean isDim(int previewIso, int previewMedian) {
        return mayBeDim(previewIso) && previewMedian >= 0 && previewMedian <= DIM_MEDIAN;
    }

    /** Up to twice the exposure for dim scenes; pair it with {@link #isoFor} to keep the brightness. */
    public static long dimExposureNs(long baseNs, int baseIso, float radPerSec, float zoom) {
        final long isoLimitNs = (long) (baseNs * (baseIso / (double) DIM_LOWEST_ISO));
        return Math.max(baseNs, Math.min(isoLimitNs, exposureNs(baseNs, 200, radPerSec, zoom)));
    }

    /** ISO that keeps exposure times ISO unchanged. */
    public static int isoFor(int baseIso, long baseNs, long exposureNs) {
        return (int) Math.round(baseIso * (double) baseNs / exposureNs);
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
