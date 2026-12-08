package net.sourceforge.opencamera.preview;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import androidx.annotation.RequiresApi;

import net.sourceforge.opencamera.MyDebug;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Direct MediaCodec + MediaMuxer video recorder for high-framerate (60fps+) and/or 10-bit HDR
 * (HLG10/HDR10) Camera2 recordings on Android 10+ (API 29+).
 *
 * Compared to MediaRecorder, direct MediaCodec configuration allows:
 * - KEY_MAX_B_FRAMES = 0 (eliminates B-frame reordering / decoder stalls on playback)
 * - KEY_OPERATING_RATE = fps & KEY_PRIORITY = 0 (locks hardware VPU clocks for realtime 60fps)
 * - Safe VBR bitrate ceiling aligned with hardware encoder/decoder limits (avoids >100 Mbps spikes)
 * - Explicit BT.709 / BT.2020 HLG / PQ color aspects in container metadata
 * - High-bitrate AAC audio (up to 288 kbps when supported) synced to monotonic video PTS
 */
@RequiresApi(api = Build.VERSION_CODES.Q)
public class ProMediaCodecVideoRecorder {
    private static final String TAG = "ProMediaCodecRecorder";

    public interface InfoListener {
        void onInfo(int what, int extra);
    }

    public interface ErrorListener {
        void onError(int what, int extra);
    }

    private static final int TIMEOUT_US = 10_000;
    private static final int MAX_PENDING_SAMPLES = 90;
    private static final int TARGET_AAC_HIGH_BITRATE = 288_000;

    private final VideoProfile profile;
    private final String dynamicRange; // "off", "hlg10", "hdr10"
    private String videoLogProfile = "off";

    private String outputFilePath;
    private FileDescriptor outputFd;
    private int orientationHint = 0;
    private boolean hasLocation = false;
    private float latitude = 0f;
    private float longitude = 0f;
    private long maxFileSizeBytes = 0;
    private long maxDurationMs = 0;
    private InfoListener infoListener;
    private ErrorListener errorListener;

    private MediaCodec videoCodec;
    private Surface inputSurface;
    private Surface encoderWindowSurface;
    private Surface persistentInputSurface;
    private VideoLogGlPipeline logGlPipeline;
    private MediaCodec audioCodec;
    private AudioRecord audioRecord;
    private MediaMuxer muxer;

    private final Object muxerLock = new Object();
    private int videoTrackIndex = -1;
    private int audioTrackIndex = -1;
    private boolean muxerStarted = false;
    private final Deque<PendingSample> pendingVideoSamples = new ArrayDeque<>();
    private final Deque<PendingSample> pendingAudioSamples = new ArrayDeque<>();

    private volatile boolean isRecording = false;
    private volatile boolean isPaused = false;
    private volatile boolean stopRequested = false;
    private volatile boolean maxDurationSignaled = false;
    private volatile boolean maxFileSizeSignaled = false;
    private volatile int lastMaxAmplitude = 0;

    private volatile long firstVideoRawPtsUs = -1;
    private volatile long firstVideoWallUs = -1;
    private long lastWrittenVideoPtsUs = -1;
    private long lastWrittenAudioPtsUs = -1;
    private long pauseStartVideoRawPtsUs = -1;
    private long totalPausedVideoUs = 0;
    private long bytesWritten = 0;
    private long startWallMs = 0;

    private Thread videoDrainThread;
    private Thread audioThread;

    private static final class PendingSample {
        final ByteBuffer data;
        final MediaCodec.BufferInfo info;

        PendingSample(ByteBuffer src, MediaCodec.BufferInfo srcInfo) {
            byte[] copy = new byte[srcInfo.size];
            src.position(srcInfo.offset);
            src.limit(srcInfo.offset + srcInfo.size);
            src.get(copy);
            this.data = ByteBuffer.wrap(copy);
            this.info = new MediaCodec.BufferInfo();
            this.info.set(0, srcInfo.size, srcInfo.presentationTimeUs, srcInfo.flags);
        }
    }

    public ProMediaCodecVideoRecorder(VideoProfile profile, String dynamicRange) {
        this.profile = profile;
        this.dynamicRange = dynamicRange == null ? "off" : dynamicRange;
    }

    public void setVideoLogProfile(String logProfile) {
        this.videoLogProfile = logProfile == null ? "off" : logProfile;
    }

    /**
     * Returns true when this direct MediaCodec recorder should be used for the given profile.
     * Scoped to Camera2 normal-speed MP4 HEVC/H.264 recordings at >30fps, 10-bit HDR, or GPU Log.
     */
    public static boolean shouldUseFor(boolean usingCamera2, boolean videoHighSpeed,
            boolean hasCaptureRateFactor, VideoProfile profile, String dynamicRange) {
        return shouldUseFor(usingCamera2, videoHighSpeed, hasCaptureRateFactor, profile, dynamicRange, "off");
    }

    public static boolean shouldUseFor(boolean usingCamera2, boolean videoHighSpeed,
            boolean hasCaptureRateFactor, VideoProfile profile, String dynamicRange, String videoLogProfile) {
        if (profile == null) {
            return false;
        }
        return shouldUseFor(Build.VERSION.SDK_INT, usingCamera2, videoHighSpeed, hasCaptureRateFactor,
                profile.fileFormat, profile.videoCodec, profile.videoFrameRate, dynamicRange, videoLogProfile);
    }

    public static boolean shouldUseFor(int sdkInt, boolean usingCamera2, boolean videoHighSpeed,
            boolean hasCaptureRateFactor, int fileFormat, int videoCodec, int videoFrameRate,
            String dynamicRange) {
        return shouldUseFor(sdkInt, usingCamera2, videoHighSpeed, hasCaptureRateFactor,
                fileFormat, videoCodec, videoFrameRate, dynamicRange, "off");
    }

    public static boolean shouldUseFor(int sdkInt, boolean usingCamera2, boolean videoHighSpeed,
            boolean hasCaptureRateFactor, int fileFormat, int videoCodec, int videoFrameRate,
            String dynamicRange, String videoLogProfile) {
        if (sdkInt < Build.VERSION_CODES.Q) {
            return false;
        }
        if (!usingCamera2 || videoHighSpeed || hasCaptureRateFactor) {
            return false;
        }
        if (fileFormat != MediaRecorder.OutputFormat.MPEG_4) {
            return false;
        }
        boolean supportedCodec = videoCodec == MediaRecorder.VideoEncoder.HEVC
                || videoCodec == MediaRecorder.VideoEncoder.H264;
        if (!supportedCodec) {
            return false;
        }
        boolean is10Bit = dynamicRange != null && !dynamicRange.equals("off");
        boolean isGpuLog = VideoLogGlPipeline.isLogProfile(videoLogProfile);
        return is10Bit || videoFrameRate > 30 || isGpuLog;
    }

    /**
     * Computes a safe VBR target bitrate so Qualcomm's ~25% VBR overshoot and 1-second peaks stay
     * within the hardware encoder/decoder ceiling (e.g. 100 Mbps on SM7750 -> 72 Mbps target,
     * resulting in ~90 Mbps average and <=100 Mbps peaks without triggering decoder stalls).
     */
    public static int computeSafeTargetBitrate(int requestedBitrate, int hwMaxBitrate) {
        if (requestedBitrate <= 0) {
            return hwMaxBitrate > 0 ? Math.min(50_000_000, hwMaxBitrate) : 50_000_000;
        }
        if (hwMaxBitrate <= 0) {
            return requestedBitrate;
        }
        // Reserve ~28% headroom below hardware max bitrate for VBR overshoot & 1s peaks so actual
        // bitrate stays <= hwMaxBitrate for both hardware encoder and decoder.
        int safeCeiling = (int) (hwMaxBitrate * 0.72);
        if (safeCeiling < 1_000_000) {
            safeCeiling = hwMaxBitrate;
        }
        return Math.min(requestedBitrate, safeCeiling);
    }

    public void setOutputFile(String path) {
        this.outputFilePath = path;
        this.outputFd = null;
    }

    public void setOutputFile(FileDescriptor fd) {
        this.outputFd = fd;
        this.outputFilePath = null;
    }

    public void setOrientationHint(int degrees) {
        this.orientationHint = degrees;
    }

    public void setLocation(float latitude, float longitude) {
        this.latitude = latitude;
        this.longitude = longitude;
        this.hasLocation = true;
    }

    public void setMaxFileSize(long maxBytes) {
        this.maxFileSizeBytes = Math.max(0, maxBytes);
    }

    public void setMaxDuration(int maxDurationMs) {
        this.maxDurationMs = Math.max(0, maxDurationMs);
    }

    public void setOnInfoListener(InfoListener listener) {
        this.infoListener = listener;
    }

    public void setOnErrorListener(ErrorListener listener) {
        this.errorListener = listener;
    }

    public void setPersistentInputSurface(Surface surface) {
        this.persistentInputSurface = surface;
    }

    /**
     * Stamps the target video dimensions and USAGE_VIDEO_ENCODE onto a persistent input Surface
     * so Camera2 can include it in the preview CaptureSession before recording starts (preventing
     * session teardown and HAL FOV/zoom shift when the user taps Record).
     */
    public static boolean configurePersistentSurface(Surface surface, VideoProfile profile, String dynamicRange) {
        if (surface == null || !surface.isValid() || profile == null
                || profile.videoFrameWidth <= 0 || profile.videoFrameHeight <= 0) {
            return false;
        }
        final String videoMime = (profile.videoCodec == MediaRecorder.VideoEncoder.HEVC)
                ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;
        final int fps = profile.videoFrameRate > 0 ? profile.videoFrameRate : 30;
        final boolean is10Bit = "hlg10".equals(dynamicRange) || "hdr10".equals(dynamicRange);
        MediaCodec tempCodec = null;
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat(videoMime,
                    profile.videoFrameWidth, profile.videoFrameHeight);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE,
                    profile.videoBitRate > 0 ? profile.videoBitRate : 20_000_000);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            if (is10Bit && MediaFormat.MIMETYPE_VIDEO_HEVC.equals(videoMime)) {
                fmt.setInteger(MediaFormat.KEY_PROFILE,
                        "hdr10".equals(dynamicRange)
                                ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                                : MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
            }
            tempCodec = MediaCodec.createEncoderByType(videoMime);
            tempCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            tempCodec.setInputSurface(surface);
            return true;
        } catch (Throwable e) {
            if (MyDebug.LOG) {
                Log.w(TAG, "configurePersistentSurface failed: " + e.getMessage());
            }
            return false;
        } finally {
            if (tempCodec != null) {
                try {
                    tempCodec.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public Surface getSurface() {
        return inputSurface;
    }

    public int getMaxAmplitude() {
        return isRecording && !isPaused ? lastMaxAmplitude : 0;
    }

    private static int queryHardwareMaxBitrate(String mime) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) {
                    continue;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated()) {
                    continue;
                }
                for (String type : info.getSupportedTypes()) {
                    if (type.equalsIgnoreCase(mime)) {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                        if (caps != null && caps.getVideoCapabilities() != null) {
                            Range<Integer> range = caps.getVideoCapabilities().getBitrateRange();
                            if (range != null && range.getUpper() != null && range.getUpper() > 0) {
                                return range.getUpper();
                            }
                        }
                    }
                }
            }
        } catch (Throwable e) {
            if (MyDebug.LOG) {
                Log.w(TAG, "Unable to query hardware max bitrate for " + mime + ": " + e.getMessage());
            }
        }
        return 0;
    }

    @SuppressLint("MissingPermission")
    public void prepare() throws IOException {
        final String videoMime = (profile.videoCodec == MediaRecorder.VideoEncoder.HEVC)
                ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;
        final boolean isHevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(videoMime);
        final boolean useLogGl = VideoLogGlPipeline.isLogProfile(videoLogProfile);
        final boolean isLogDr = "log".equals(dynamicRange);
        final boolean isHdrDr = "hdr10".equals(dynamicRange) || "hlg10".equals(dynamicRange);
        // 10-bit for HDR (HLG/PQ) and for Log (10-bit SDR); 10-bit Log needs an HEVC Main10 encoder.
        final boolean is10Bit = isHdrDr || (isLogDr && isHevc);

        int hwMaxBitrate = queryHardwareMaxBitrate(videoMime);
        int targetBitrate = computeSafeTargetBitrate(profile.videoBitRate, hwMaxBitrate);
        int fps = Math.max(1, profile.videoFrameRate);

        if (MyDebug.LOG) {
            Log.d(TAG, "prepare: " + profile.videoFrameWidth + "x" + profile.videoFrameHeight
                    + " @" + fps + "fps mime=" + videoMime + " dr=" + dynamicRange
                    + " reqBitrate=" + profile.videoBitRate + " hwMax=" + hwMaxBitrate
                    + " targetBitrate=" + targetBitrate);
        }

        MediaFormat videoFormat = MediaFormat.createVideoFormat(
                videoMime, profile.videoFrameWidth, profile.videoFrameHeight);
        videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        videoFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
        videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        videoFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
        videoFormat.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime priority
        videoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        videoFormat.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); // zero B-frame reordering
        videoFormat.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

        if (isHevc && is10Bit) {
            if (isHdrDr) {
                int encProfile = dynamicRange.equals("hdr10")
                        ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                        : MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
                videoFormat.setInteger(MediaFormat.KEY_PROFILE, encProfile);
                // High Tier Level 5.1 covers 4K60 up to 160 Mbps cleanly without requiring Level 5.2
                videoFormat.setInteger(MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel51);
                videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                videoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER,
                        dynamicRange.equals("hdr10")
                                ? MediaFormat.COLOR_TRANSFER_ST2084
                                : MediaFormat.COLOR_TRANSFER_HLG);
                videoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            } else {
                // 10-bit SDR Log: HEVC Main10 but SDR (BT.709) transfer — flat, NOT HDR, easy to grade.
                videoFormat.setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
                videoFormat.setInteger(MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel51);
                videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                videoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                videoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            }
        } else {
            // Explicit BT.709 color aspects for 4K/1080p SDR (avoids BT.601 fallback tag)
            videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            videoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            videoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        }

        try {
            videoCodec = MediaCodec.createEncoderByType(videoMime);
            try {
                videoCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (RuntimeException e) {
                // Retry without KEY_LEVEL / KEY_BITRATE_MODE in case a device HAL rejects one hint
                if (MyDebug.LOG) {
                    Log.w(TAG, "Primary videoCodec.configure failed, retrying fallback format: " + e.getMessage());
                }
                videoFormat.removeKey(MediaFormat.KEY_LEVEL);
                videoFormat.removeKey(MediaFormat.KEY_BITRATE_MODE);
                videoCodec.reset();
                videoCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            if (useLogGl) {
                encoderWindowSurface = videoCodec.createInputSurface();
                logGlPipeline = new VideoLogGlPipeline(
                        encoderWindowSurface, profile.videoFrameWidth, profile.videoFrameHeight, videoLogProfile);
                logGlPipeline.prepare();
                inputSurface = logGlPipeline.getCameraInputSurface();
            } else if (persistentInputSurface != null && persistentInputSurface.isValid()) {
                videoCodec.setInputSurface(persistentInputSurface);
                inputSurface = persistentInputSurface;
            } else {
                inputSurface = videoCodec.createInputSurface();
            }

            if (profile.record_audio) {
                prepareAudio();
            }

            if (outputFd != null) {
                muxer = new MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } else if (outputFilePath != null) {
                muxer = new MediaMuxer(outputFilePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } else {
                throw new IOException("No output file or FileDescriptor provided");
            }
            muxer.setOrientationHint(orientationHint);
            if (hasLocation) {
                muxer.setLocation(latitude, longitude);
            }
        } catch (IOException | RuntimeException e) {
            release();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("Failed to prepare ProMediaCodecVideoRecorder: " + e.getMessage(), e);
        }
    }

    @SuppressLint("MissingPermission")
    private void prepareAudio() throws IOException {
        int sampleRate = profile.audioSampleRate > 0 ? profile.audioSampleRate : 48_000;
        int channels = profile.audioChannels == 1 ? 1 : 2;
        int channelConfig = (channels == 1) ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
        int audioBitRate = profile.audioBitRate > 0 ? profile.audioBitRate : 256_000;
        if (sampleRate >= 48_000 && audioBitRate >= 256_000 && audioBitRate < TARGET_AAC_HIGH_BITRATE) {
            audioBitRate = TARGET_AAC_HIGH_BITRATE;
        }

        int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            throw new IOException("AudioRecord.getMinBufferSize failed: " + minBuf);
        }
        int bufSize = Math.max(minBuf * 4, sampleRate * channels * 2 / 5); // ~200ms safety ring

        audioRecord = new AudioRecord(
                profile.audioSource,
                sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize);
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IOException("AudioRecord failed to initialize for source " + profile.audioSource);
        }

        MediaFormat audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels);
        audioFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        audioFormat.setInteger(MediaFormat.KEY_BIT_RATE, audioBitRate);
        audioFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(16384, minBuf * 2));

        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audioCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    public void start() {
        stopRequested = false;
        isPaused = false;
        isRecording = true;
        startWallMs = SystemClock.elapsedRealtime();

        videoCodec.start();
        if (audioCodec != null && audioRecord != null) {
            audioCodec.start();
            audioRecord.startRecording();
        }

        videoDrainThread = new Thread(this::drainVideoLoop, "ProVideoDrain");
        videoDrainThread.setPriority(Thread.MAX_PRIORITY);
        videoDrainThread.start();

        if (audioCodec != null && audioRecord != null) {
            audioThread = new Thread(this::audioRecordAndDrainLoop, "ProAudioEncode");
            audioThread.setPriority(Thread.NORM_PRIORITY + 1);
            audioThread.start();
        }
    }

    public void pause() {
        if (!isRecording || isPaused) {
            return;
        }
        isPaused = true;
        pauseStartVideoRawPtsUs = -1;
    }

    public void resume() {
        if (!isRecording || !isPaused) {
            return;
        }
        isPaused = false;
        try {
            if (videoCodec != null) {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                videoCodec.setParameters(params);
            }
        } catch (Throwable ignored) {
        }
    }

    public void stop() {
        if (!isRecording) {
            return;
        }
        isRecording = false;
        stopRequested = true;

        if (logGlPipeline != null) {
            logGlPipeline.stopRendering();
        }

        try {
            if (videoCodec != null) {
                videoCodec.signalEndOfInputStream();
            }
        } catch (Throwable e) {
            if (MyDebug.LOG) {
                Log.w(TAG, "signalEndOfInputStream error: " + e.getMessage());
            }
        }

        if (audioRecord != null) {
            try {
                audioRecord.stop();
            } catch (Throwable ignored) {
            }
        }

        joinQuietly(videoDrainThread, 4000);
        joinQuietly(audioThread, 3000);

        boolean wroteValidVideo = false;
        synchronized (muxerLock) {
            if (muxerStarted && muxer != null) {
                try {
                    muxer.stop();
                    wroteValidVideo = lastWrittenVideoPtsUs >= 0;
                } catch (RuntimeException e) {
                    if (MyDebug.LOG) {
                        Log.w(TAG, "muxer.stop failed: " + e.getMessage());
                    }
                    release();
                    throw e;
                }
            }
        }
        release();
        if (!wroteValidVideo) {
            throw new RuntimeException("No video frames written before stop()");
        }
    }

    public void release() {
        isRecording = false;
        stopRequested = true;

        if (audioRecord != null) {
            try {
                audioRecord.release();
            } catch (Throwable ignored) {
            }
            audioRecord = null;
        }
        if (audioCodec != null) {
            try {
                audioCodec.stop();
            } catch (Throwable ignored) {
            }
            try {
                audioCodec.release();
            } catch (Throwable ignored) {
            }
            audioCodec = null;
        }
        boolean inputOwnedByGl = false;
        if (logGlPipeline != null) {
            inputOwnedByGl = (inputSurface != null && inputSurface == logGlPipeline.getCameraInputSurface());
            try {
                logGlPipeline.release();
            } catch (Throwable ignored) {
            }
            logGlPipeline = null;
        }
        if (encoderWindowSurface != null) {
            try {
                encoderWindowSurface.release();
            } catch (Throwable ignored) {
            }
            encoderWindowSurface = null;
        }
        if (videoCodec != null) {
            try {
                videoCodec.stop();
            } catch (Throwable ignored) {
            }
            try {
                videoCodec.release();
            } catch (Throwable ignored) {
            }
            videoCodec = null;
        }
        if (inputSurface != null) {
            if (!inputOwnedByGl && inputSurface != persistentInputSurface) {
                try {
                    inputSurface.release();
                } catch (Throwable ignored) {
                }
            }
            inputSurface = null;
        }
        synchronized (muxerLock) {
            pendingVideoSamples.clear();
            pendingAudioSamples.clear();
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
                muxer = null;
            }
            muxerStarted = false;
            videoTrackIndex = -1;
            audioTrackIndex = -1;
        }
    }

    private void joinQuietly(Thread t, long timeoutMs) {
        if (t == null) {
            return;
        }
        try {
            t.join(timeoutMs);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void tryStartMuxerLocked() {
        if (muxerStarted || muxer == null) {
            return;
        }
        boolean audioReady = (audioCodec == null) || (audioTrackIndex >= 0);
        if (videoTrackIndex >= 0 && audioReady) {
            muxer.start();
            muxerStarted = true;
            if (MyDebug.LOG) {
                Log.d(TAG, "MediaMuxer started (videoTrack=" + videoTrackIndex + ", audioTrack=" + audioTrackIndex + ")");
            }
            boolean seenVideoKey = false;
            while (!pendingVideoSamples.isEmpty()) {
                PendingSample s = pendingVideoSamples.poll();
                if (s == null) continue;
                if (!seenVideoKey) {
                    if ((s.info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                        continue;
                    }
                    seenVideoKey = true;
                }
                writeSampleLocked(videoTrackIndex, s.data, s.info, true);
            }
            while (!pendingAudioSamples.isEmpty()) {
                PendingSample s = pendingAudioSamples.poll();
                if (s == null) continue;
                writeSampleLocked(audioTrackIndex, s.data, s.info, false);
            }
        }
    }

    private void writeSampleLocked(int trackIndex, ByteBuffer data, MediaCodec.BufferInfo info, boolean isVideo) {
        if (!muxerStarted || muxer == null || info.size <= 0) {
            return;
        }
        if (isVideo) {
            if (info.presentationTimeUs <= lastWrittenVideoPtsUs) {
                info.presentationTimeUs = lastWrittenVideoPtsUs + 1;
            }
            lastWrittenVideoPtsUs = info.presentationTimeUs;
        } else {
            if (info.presentationTimeUs <= lastWrittenAudioPtsUs) {
                info.presentationTimeUs = lastWrittenAudioPtsUs + 1;
            }
            lastWrittenAudioPtsUs = info.presentationTimeUs;
        }
        data.position(info.offset);
        data.limit(info.offset + info.size);
        muxer.writeSampleData(trackIndex, data, info);
        bytesWritten += info.size;
        checkLimits();
    }

    private void checkLimits() {
        if (!maxDurationSignaled && maxDurationMs > 0
                && SystemClock.elapsedRealtime() - startWallMs >= maxDurationMs) {
            maxDurationSignaled = true;
            InfoListener l = infoListener;
            if (l != null) {
                l.onInfo(MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED, 0);
            }
        }
        if (!maxFileSizeSignaled && maxFileSizeBytes > 0 && bytesWritten >= maxFileSizeBytes) {
            maxFileSizeSignaled = true;
            InfoListener l = infoListener;
            if (l != null) {
                l.onInfo(MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED, 0);
            }
        }
    }

    private boolean isHevcOutput() {
        return profile.videoCodec == MediaRecorder.VideoEncoder.HEVC;
    }

    // ISO/IEC 23091-2 code points matching the container colour aspects set in prepare()
    private int vuiPrimaries() {
        return ("hdr10".equals(dynamicRange) || "hlg10".equals(dynamicRange)) ? 9 : 1;
    }

    private int vuiTransfer() {
        return "hdr10".equals(dynamicRange) ? 16 : ("hlg10".equals(dynamicRange) ? 18 : 1);
    }

    private int vuiMatrix() {
        return ("hdr10".equals(dynamicRange) || "hlg10".equals(dynamicRange)) ? 9 : 1;
    }

    private void drainVideoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long stopDeadlineMs = 0;
        try {
            while (true) {
                int outIndex = videoCodec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (stopRequested) {
                        if (stopDeadlineMs == 0) {
                            stopDeadlineMs = SystemClock.elapsedRealtime() + 1500;
                        } else if (SystemClock.elapsedRealtime() >= stopDeadlineMs) {
                            break;
                        }
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = videoCodec.getOutputFormat();
                    // Many hardware encoders ignore KEY_COLOR_STANDARD and write no/601 VUI, so the
                    // container colour tags can end up inconsistent (BT.601 matrix on a BT.709
                    // encode -> colour shift in players). Force a complete, correct colour
                    // description onto the muxer track format so the MP4 'colr' box is right.
                    final boolean hdrOut = "hdr10".equals(dynamicRange) || "hlg10".equals(dynamicRange);
                    outFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD,
                            hdrOut ? MediaFormat.COLOR_STANDARD_BT2020 : MediaFormat.COLOR_STANDARD_BT709);
                    outFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER,
                            "hdr10".equals(dynamicRange) ? MediaFormat.COLOR_TRANSFER_ST2084
                            : ("hlg10".equals(dynamicRange) ? MediaFormat.COLOR_TRANSFER_HLG
                            : MediaFormat.COLOR_TRANSFER_SDR_VIDEO));
                    outFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                    // The encoder still writes its own (BT.601) colour description into the SPS VUI;
                    // thumbnailers read that one, so rewrite it to match the container.
                    final ByteBuffer csd0 = outFormat.getByteBuffer("csd-0");
                    if (csd0 != null) {
                        ByteBuffer fixed = VideoColorVuiPatcher.patchAnnexB(csd0, isHevcOutput(),
                                vuiPrimaries(), vuiTransfer(), vuiMatrix());
                        if (fixed != csd0) {
                            outFormat.setByteBuffer("csd-0", fixed);
                            Log.d(TAG, "VUI colour description patched in csd-0");
                        }
                    }
                    if (MyDebug.LOG) {
                        Log.d(TAG, "Video output format changed: " + outFormat);
                    }
                    synchronized (muxerLock) {
                        if (videoTrackIndex < 0 && muxer != null) {
                            videoTrackIndex = muxer.addTrack(outFormat);
                            tryStartMuxerLocked();
                        }
                    }
                } else if (outIndex >= 0) {
                    ByteBuffer outBuf = videoCodec.getOutputBuffer(outIndex);
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    boolean codecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;

                    if (outBuf != null && info.size > 0 && !codecConfig
                            && (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            && VideoColorVuiPatcher.containsSps(outBuf, info.offset, info.size, isHevcOutput())) {
                        // in-band parameter sets on sync frames: patch them the same way
                        byte[] a = new byte[info.size];
                        ByteBuffer d = outBuf.duplicate();
                        d.position(info.offset);
                        d.get(a);
                        byte[] p = VideoColorVuiPatcher.patchAnnexB(a, isHevcOutput(),
                                vuiPrimaries(), vuiTransfer(), vuiMatrix());
                        if (p != a) {
                            outBuf = ByteBuffer.wrap(p);
                            info.set(0, p.length, info.presentationTimeUs, info.flags);
                        }
                    }
                    if (outBuf != null && info.size > 0 && !codecConfig) {
                        long rawPtsUs = info.presentationTimeUs;
                        if (isPaused) {
                            if (pauseStartVideoRawPtsUs < 0) {
                                pauseStartVideoRawPtsUs = rawPtsUs;
                            }
                        } else {
                            if (pauseStartVideoRawPtsUs >= 0) {
                                totalPausedVideoUs += Math.max(0, rawPtsUs - pauseStartVideoRawPtsUs);
                                pauseStartVideoRawPtsUs = -1;
                            }
                            if (firstVideoRawPtsUs < 0) {
                                firstVideoRawPtsUs = rawPtsUs;
                                firstVideoWallUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                            }
                            long normPtsUs = Math.max(0, rawPtsUs - firstVideoRawPtsUs - totalPausedVideoUs);
                            info.presentationTimeUs = normPtsUs;

                            synchronized (muxerLock) {
                                if (muxerStarted) {
                                    writeSampleLocked(videoTrackIndex, outBuf, info, true);
                                } else if (pendingVideoSamples.size() < MAX_PENDING_SAMPLES) {
                                    pendingVideoSamples.add(new PendingSample(outBuf, info));
                                }
                            }
                        }
                    }

                    videoCodec.releaseOutputBuffer(outIndex, false);
                    if (eos) {
                        break;
                    }
                }
            }
        } catch (Throwable e) {
            if (!stopRequested) {
                Log.e(TAG, "Video drain error", e);
                ErrorListener l = errorListener;
                if (l != null) {
                    l.onError(MediaRecorder.MEDIA_RECORDER_ERROR_UNKNOWN, 0);
                }
            }
        }
    }

    private void audioRecordAndDrainLoop() {
        final int sampleRate = profile.audioSampleRate > 0 ? profile.audioSampleRate : 48_000;
        final int channels = profile.audioChannels == 1 ? 1 : 2;
        final int bytesPerFrame = channels * 2; // PCM 16-bit
        final byte[] pcmBuf = new byte[4096];
        final MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();

        long totalSamplesEncoded = 0;
        long audioStartOffsetUs = Long.MIN_VALUE;
        boolean eosSent = false;
        long stopDeadlineMs = 0;

        try {
            while (!eosSent) {
                if (stopRequested) {
                    if (stopDeadlineMs == 0) {
                        stopDeadlineMs = SystemClock.elapsedRealtime() + 2000;
                    } else if (SystemClock.elapsedRealtime() >= stopDeadlineMs) {
                        break;
                    }
                    int inIdx = audioCodec.dequeueInputBuffer(TIMEOUT_US);
                    if (inIdx >= 0) {
                        long ptsUs = (audioStartOffsetUs == Long.MIN_VALUE ? 0 : audioStartOffsetUs)
                                + (totalSamplesEncoded * 1_000_000L) / sampleRate;
                        audioCodec.queueInputBuffer(inIdx, 0, 0, Math.max(0, ptsUs),
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosSent = true;
                    }
                } else {
                    int read = audioRecord.read(pcmBuf, 0, pcmBuf.length);
                    if (read > 0) {
                        updateAmplitude(pcmBuf, read);
                        // Wait until video frame 0 sets the shared timeline anchor so audio & video align cleanly
                        if (!isPaused && firstVideoWallUs >= 0) {
                            if (audioStartOffsetUs == Long.MIN_VALUE) {
                                long nowUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                                long bufferDurUs = ((long) (read / bytesPerFrame) * 1_000_000L) / sampleRate;
                                audioStartOffsetUs = Math.max(0, (nowUs - bufferDurUs) - firstVideoWallUs);
                            }
                            int offset = 0;
                            while (offset < read && !stopRequested) {
                                int inIdx = audioCodec.dequeueInputBuffer(TIMEOUT_US);
                                if (inIdx < 0) {
                                    drainAudioOutput(outInfo, false);
                                    continue;
                                }
                                ByteBuffer inBuf = audioCodec.getInputBuffer(inIdx);
                                if (inBuf == null) {
                                    audioCodec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                                    break;
                                }
                                inBuf.clear();
                                int toCopy = Math.min(read - offset, inBuf.remaining());
                                inBuf.put(pcmBuf, offset, toCopy);
                                long ptsUs = audioStartOffsetUs + (totalSamplesEncoded * 1_000_000L) / sampleRate;
                                audioCodec.queueInputBuffer(inIdx, 0, toCopy, ptsUs, 0);
                                totalSamplesEncoded += (toCopy / bytesPerFrame);
                                offset += toCopy;
                            }
                        }
                    }
                }
                drainAudioOutput(outInfo, false);
            }
            // Flush remaining encoded AAC frames until EOS
            drainAudioOutput(outInfo, true);
        } catch (Throwable e) {
            if (!stopRequested) {
                Log.e(TAG, "Audio encode error", e);
            }
        }
    }

    private void updateAmplitude(byte[] pcm, int len) {
        int peak = 0;
        for (int i = 0; i + 1 < len; i += 2) {
            int sample = (pcm[i + 1] << 8) | (pcm[i] & 0xFF);
            int abs = Math.abs(sample);
            if (abs > peak) {
                peak = abs;
            }
        }
        lastMaxAmplitude = peak;
    }

    private void drainAudioOutput(MediaCodec.BufferInfo info, boolean waitForEos) {
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (true) {
            int outIdx = audioCodec.dequeueOutputBuffer(info, waitForEos ? TIMEOUT_US : 0);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!waitForEos || SystemClock.elapsedRealtime() > deadline) {
                    break;
                }
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat outFormat = audioCodec.getOutputFormat();
                if (MyDebug.LOG) {
                    Log.d(TAG, "Audio output format changed: " + outFormat);
                }
                synchronized (muxerLock) {
                    if (audioTrackIndex < 0 && muxer != null) {
                        audioTrackIndex = muxer.addTrack(outFormat);
                        tryStartMuxerLocked();
                    }
                }
            } else if (outIdx >= 0) {
                ByteBuffer outBuf = audioCodec.getOutputBuffer(outIdx);
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                boolean codecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (outBuf != null && info.size > 0 && !codecConfig) {
                    synchronized (muxerLock) {
                        if (muxerStarted) {
                            writeSampleLocked(audioTrackIndex, outBuf, info, false);
                        } else if (pendingAudioSamples.size() < MAX_PENDING_SAMPLES) {
                            pendingAudioSamples.add(new PendingSample(outBuf, info));
                        }
                    }
                }
                audioCodec.releaseOutputBuffer(outIdx, false);
                if (eos) {
                    break;
                }
            }
        }
    }
}
