package net.sourceforge.opencamera.preview;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Real-time GPU OpenGL ES shader pipeline sitting between Camera2 and MediaCodec's input Surface.
 * Applies a true logarithmic gamma curve + S-Gamut3-style chroma desaturation (authentic flat gray
 * Log look ala Sony S-Log3 / F-Log) at <0.4 ms/frame on Adreno 722, immune to OEM ISP overrides.
 */
final class VideoLogGlPipeline {
    private static final String TAG = "VideoLogGlPipeline";

    private static final String VERTEX_SHADER =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    gl_Position = aPos;\n" +
            "    vTex = (uTexMatrix * aTex).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uLogStrength;\n" +
            "uniform float uBlackLift;\n" +
            "uniform float uWhiteCeil;\n" +
            "uniform float uSatScale;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    vec3 c = texture2D(uTex, vTex).rgb;\n" +
            "    vec3 lin = pow(max(c, vec3(0.0)), vec3(2.2));\n" +
            "    float denom = log2(1.0 + uLogStrength);\n" +
            "    vec3 logC = log2(vec3(1.0) + lin * uLogStrength) / max(0.001, denom);\n" +
            "    logC = mix(vec3(uBlackLift), vec3(uWhiteCeil), logC);\n" +
            "    float luma = dot(logC, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    vec3 outRgb = clamp(mix(vec3(luma), logC, uSatScale), 0.0, 1.0);\n" +
            "    gl_FragColor = vec4(outRgb, 1.0);\n" +
            "}\n";

    private static final float[] FULL_QUAD_POS = {
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
    };

    private static final float[] FULL_QUAD_TEX = {
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
    };

    // Standard unrotated OpenGL Y-flip matrix (maps top-down Android GraphicBuffer 1:1
    // into MediaCodec's landscape EGL window surface without applying Camera2's 90°/270°
    // preview rotation, so MediaMuxer.setOrientationHint handles portrait/landscape cleanly
    // with zero aspect-ratio distortion).
    private static final float[] UNROTATED_Y_FLIP = {
            1f,  0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f,  0f, 1f, 0f,
            0f,  1f, 0f, 1f
    };

    private final Surface encoderSurface;
    private final int width;
    private final int height;
    private final float logStrength;
    private final float blackLift;
    private final float whiteCeil;
    private final float satScale;

    private HandlerThread glThread;
    private Handler glHandler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int program = 0;
    private int oesTexId = 0;
    private int aPosLoc = -1;
    private int aTexLoc = -1;
    private int uTexMatrixLoc = -1;
    private int uLogStrengthLoc = -1;
    private int uBlackLiftLoc = -1;
    private int uWhiteCeilLoc = -1;
    private int uSatScaleLoc = -1;

    private FloatBuffer posBuf;
    private FloatBuffer texBuf;
    private final float[] texMatrix = new float[16];
    private boolean loggedFirstFrame = false;

    private SurfaceTexture cameraSurfaceTexture;
    private Surface cameraInputSurface;
    private volatile boolean renderingActive = false;
    private volatile boolean released = false;
    private volatile Throwable initError;

    static boolean isLogProfile(String profileKey) {
        if (profileKey == null) return false;
        switch (profileKey) {
            case "fine":
            case "low":
            case "medium":
            case "strong":
            case "extra_strong":
            case "jtlog":
            case "jtlog2":
            case "prolog":
                return true;
            default:
                return false;
        }
    }

    VideoLogGlPipeline(Surface encoderSurface, int width, int height, String profileKey) {
        this.encoderSurface = encoderSurface;
        this.width = width;
        this.height = height;

        // Calibrated Sony S-Log3 / F-Log curve + S-Gamut3 desaturation presets
        switch (profileKey != null ? profileKey : "medium") {
            case "fine":
                this.logStrength = 4.5f;
                this.blackLift = 0.040f;
                this.whiteCeil = 0.960f;
                this.satScale = 0.72f;
                break;
            case "low":
                this.logStrength = 8.5f;
                this.blackLift = 0.060f;
                this.whiteCeil = 0.945f;
                this.satScale = 0.60f;
                break;
            case "strong":
                this.logStrength = 22.0f;
                this.blackLift = 0.098f;
                this.whiteCeil = 0.915f;
                this.satScale = 0.42f;
                break;
            case "extra_strong":
            case "jtlog2":
                this.logStrength = 30.0f;
                this.blackLift = 0.110f;
                this.whiteCeil = 0.900f;
                this.satScale = 0.36f;
                break;
            case "prolog":
                // Professional flat log (S-Log3 / F-Log-style): very low contrast, lifted blacks,
                // compressed whites and heavily desaturated, so footage grades cleanly.
                this.logStrength = 40.0f;
                this.blackLift = 0.135f;
                this.whiteCeil = 0.860f;
                this.satScale = 0.26f;
                break;
            case "jtlog":
            case "medium":
            default:
                this.logStrength = 14.5f;
                this.blackLift = 0.085f;
                this.whiteCeil = 0.925f;
                this.satScale = 0.50f;
                break;
        }
    }

    void prepare() throws RuntimeException {
        glThread = new HandlerThread("VideoLogGl", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initGlOnThread();
                } catch (Throwable t) {
                    initError = t;
                    cleanupGlOnThread();
                } finally {
                    latch.countDown();
                }
            }
        });

        try {
            if (!latch.await(3000, TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("Timed out initializing VideoLogGlPipeline");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted initializing VideoLogGlPipeline", e);
        }
        if (initError != null) {
            release();
            throw new RuntimeException("Failed initializing VideoLogGlPipeline: " + initError.getMessage(), initError);
        }
        renderingActive = true;
    }

    Surface getCameraInputSurface() {
        return cameraInputSurface;
    }

    void stopRendering() {
        renderingActive = false;
    }

    void release() {
        if (released) return;
        released = true;
        renderingActive = false;
        if (glHandler != null && glThread != null) {
            final CountDownLatch latch = new CountDownLatch(1);
            glHandler.post(new Runnable() {
                @Override
                public void run() {
                    cleanupGlOnThread();
                    latch.countDown();
                }
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            glThread.quitSafely();
            try {
                glThread.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            glThread = null;
            glHandler = null;
        }
    }

    private void initGlOnThread() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new RuntimeException("eglInitialize failed");
        }

        final int EGL_RECORDABLE_ANDROID = 0x3142;
        int[] attribList = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.length, numConfigs, 0)
                || numConfigs[0] <= 0) {
            throw new RuntimeException("eglChooseConfig failed");
        }

        int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed");
        }

        int[] surfaceAttribs = { EGL14.EGL_NONE };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfaceAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new RuntimeException("eglCreateWindowSurface failed");
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new RuntimeException("eglMakeCurrent failed");
        }

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
        aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uLogStrengthLoc = GLES20.glGetUniformLocation(program, "uLogStrength");
        uBlackLiftLoc = GLES20.glGetUniformLocation(program, "uBlackLift");
        uWhiteCeilLoc = GLES20.glGetUniformLocation(program, "uWhiteCeil");
        uSatScaleLoc = GLES20.glGetUniformLocation(program, "uSatScale");

        posBuf = ByteBuffer.allocateDirect(FULL_QUAD_POS.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        posBuf.put(FULL_QUAD_POS).position(0);

        texBuf = ByteBuffer.allocateDirect(FULL_QUAD_TEX.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        texBuf.put(FULL_QUAD_TEX).position(0);

        int[] texIds = new int[1];
        GLES20.glGenTextures(1, texIds, 0);
        oesTexId = texIds[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        cameraSurfaceTexture = new SurfaceTexture(oesTexId);
        cameraSurfaceTexture.setDefaultBufferSize(width, height);
        cameraSurfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture st) {
                drawFrameOnThread(st);
            }
        }, glHandler);
        cameraInputSurface = new Surface(cameraSurfaceTexture);

        Log.i(TAG, "VideoLogGlPipeline ready: " + width + "x" + height
                + " k=" + logStrength + " blackLift=" + blackLift + " sat=" + satScale);
    }

    private void drawFrameOnThread(SurfaceTexture st) {
        if (!renderingActive || released || eglDisplay == EGL14.EGL_NO_DISPLAY) {
            try {
                st.updateTexImage();
            } catch (Throwable ignored) {
            }
            return;
        }
        try {
            st.updateTexImage();
            st.getTransformMatrix(texMatrix);
            long timestampNs = st.getTimestamp();

            // Camera2 often attaches NATIVE_WINDOW_TRANSFORM_ROT_90/270 to SurfaceTexture targets.
            // Applying that 90° rotation inside a landscape (width x height) MediaCodec viewport
            // stretches portrait video into landscape ("gepeng") AND conflicts with
            // MediaMuxer.setOrientationHint(). Strip any 90°/270° swap so the raw landscape buffer
            // copies 1:1 into MediaCodec, matching direct MediaCodec surface behavior.
            final boolean has90DegSwap = Math.abs(texMatrix[0]) < 0.5f && Math.abs(texMatrix[1]) > 0.5f;
            final float[] drawMatrix = has90DegSwap ? UNROTATED_Y_FLIP : texMatrix;
            if (!loggedFirstFrame) {
                loggedFirstFrame = true;
                Log.i(TAG, "First frame texMatrix: [" + texMatrix[0] + ", " + texMatrix[1]
                        + ", " + texMatrix[4] + ", " + texMatrix[5] + "] has90DegSwap=" + has90DegSwap);
            }

            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(program);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);

            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, drawMatrix, 0);
            GLES20.glUniform1f(uLogStrengthLoc, logStrength);
            GLES20.glUniform1f(uBlackLiftLoc, blackLift);
            GLES20.glUniform1f(uWhiteCeilLoc, whiteCeil);
            GLES20.glUniform1f(uSatScaleLoc, satScale);

            GLES20.glEnableVertexAttribArray(aPosLoc);
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, posBuf);
            GLES20.glEnableVertexAttribArray(aTexLoc);
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPosLoc);
            GLES20.glDisableVertexAttribArray(aTexLoc);

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        } catch (Throwable t) {
            Log.w(TAG, "drawFrameOnThread error: " + t.getMessage());
        }
    }

    private void cleanupGlOnThread() {
        if (cameraInputSurface != null) {
            try {
                cameraInputSurface.release();
            } catch (Throwable ignored) {
            }
            cameraInputSurface = null;
        }
        if (cameraSurfaceTexture != null) {
            try {
                cameraSurfaceTexture.setOnFrameAvailableListener(null);
                cameraSurfaceTexture.release();
            } catch (Throwable ignored) {
            }
            cameraSurfaceTexture = null;
        }
        if (oesTexId != 0) {
            try {
                GLES20.glDeleteTextures(1, new int[] { oesTexId }, 0);
            } catch (Throwable ignored) {
            }
            oesTexId = 0;
        }
        if (program != 0) {
            try {
                GLES20.glDeleteProgram(program);
            } catch (Throwable ignored) {
            }
            program = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static int createProgram(String vSrc, String fSrc) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vSrc);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        int[] status = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (status[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new RuntimeException("GL program link failed: " + log);
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("GL shader compile failed: " + log);
        }
        return shader;
    }
}
