/*
 * Copyright (C) 2014 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.display;

import static com.android.internal.policy.TransitionAnimation.hasProtectedContent;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.BLASTBufferQueue;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManagerInternal;
import android.hardware.display.DisplayManagerInternal.DisplayTransactionListener;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.util.Slog;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.Surface;
import android.view.Surface.OutOfResourcesException;
import android.view.SurfaceControl;
import android.view.SurfaceControl.Transaction;
import android.window.ScreenCaptureInternal;

import com.android.internal.annotations.VisibleForTesting;
import com.android.server.LocalServices;
import com.android.server.display.feature.flags.Flags;
import com.android.server.display.utils.DebugUtils;
import com.android.server.policy.WindowManagerPolicy;

import libcore.io.Streams;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * <p>
 * Animates a screen transition from on to off or off to on by applying
 * some GL transformations to a screenshot.
 * </p><p>
 * This component must only be created or accessed by the {@link Looper} thread
 * that belongs to the {@link DisplayPowerController}.
 * </p>
 */
final class ColorFade {
    private static final String TAG = "ColorFade";

    // To enable these logs, run:
    // 'adb shell setprop persist.log.tag.ColorFade DEBUG && adb reboot'
    private static final boolean DEBUG = DebugUtils.isDebuggable(TAG);

    // The layer for the electron beam surface.
    // This is currently hardcoded to be one layer above the boot animation.
    private static final int COLOR_FADE_LAYER = WindowManagerPolicy.COLOR_FADE_LAYER;

    // Default number of frames to pre-draw if resource loading fails or is missing.
    private static final int DEFAULT_DEJANK_FRAMES = 3;

    private static final int EGL_GL_COLORSPACE_KHR = 0x309D;
    private static final int EGL_GL_COLORSPACE_DISPLAY_P3_PASSTHROUGH_EXT = 0x3490;
    private static final int EGL_PROTECTED_CONTENT_EXT = 0x32C0;

    private final int mDisplayId;

    // Set to true when the animation context has been fully prepared.
    private boolean mPrepared;
    private boolean mCreatedResources;
    private int mMode;

    private final DisplayManagerInternal mDisplayManagerInternal;
    private int mDisplayLayerStack; // layer stack associated with primary display
    private int mDisplayWidth;      // real width, not rotated
    private int mDisplayHeight;     // real height, not rotated
    private SurfaceControl mSurfaceControl;
    private Surface mSurface;
    private SurfaceControl mBLASTSurfaceControl;
    private BLASTBufferQueue mBLASTBufferQueue;
    private NaturalSurfaceLayout mSurfaceLayout;
    private EGLDisplay mEglDisplay;
    private EGLConfig mEglConfig;
    private EGLContext mEglContext;
    private EGLSurface mEglSurface;
    private boolean mSurfaceVisible;
    private float mSurfaceAlpha;
    private boolean mLastWasWideColor;
    private boolean mLastWasProtectedContent;

    // Texture names.  We only use one texture, which contains the screenshot.
    private final int[] mTexNames = new int[1];
    private boolean mTexNamesGenerated;
    private final float mTexMatrix[] = new float[16];
    private final float mProjMatrix[] = new float[16];
    private final int[] mGLBuffers = new int[2];
    private int mTexCoordLoc, mVertexLoc, mTexUnitLoc, mProjMatrixLoc, mTexMatrixLoc;
    private int mOpacityLoc, mGammaLoc;
    private int mLevelLoc, mYasModeLoc, mAspectLoc;
    private int mProgram;
    private boolean mUseCinemaShader;
    private float mLogicalAspect = 0.5f;

    // Vertex and corresponding texture coordinates.
    // We have 4 2D vertices, so 8 elements.  The vertices form a quad.
    private final FloatBuffer mVertexBuffer = createNativeFloatBuffer(8);
    private final FloatBuffer mTexCoordBuffer = createNativeFloatBuffer(8);

    private final Transaction mTransaction = new Transaction();

    /**
     * Animates an color fade warming up.
     */
    public static final int MODE_WARM_UP = 0;

    /**
     * Animates an color fade shutting off.
     */
    public static final int MODE_COOL_DOWN = 1;

    /**
     * Animates a simple dim layer to fade the contents of the screen in or out progressively.
     */
    public static final int MODE_FADE = 2;

    /** Yasvara: 120 Hz GPU silky horizontal phosphor beam collapse (GL_LINEAR + analytical bloom). */
    public static final int MODE_CRT_H = 3;

    /** Yasvara: 120 Hz GPU silky vertical phosphor beam collapse (GL_LINEAR + analytical bloom). */
    public static final int MODE_CRT_V = 4;

    /** Yasvara: 120 Hz GPU cinema scale-out with SDF rounded corners & soft fade. */
    public static final int MODE_SCALE = 5;

    /** Yasvara: 120 Hz GPU circular optical iris aperture with luminous rim. */
    public static final int MODE_IRIS = 6;

    /** Yasvara: 120 Hz GPU dual velvet cinema shutter closing smoothly. */
    public static final int MODE_SHUTTER = 7;

    /** Yasvara: 120 Hz GPU 5-tap optical soft-focus vignette fade. */
    public static final int MODE_BLUR_FADE = 8;

    private static boolean isCinemaMode(int mode) {
        return mode >= MODE_CRT_H && mode <= MODE_BLUR_FADE;
    }

    private static final String YAS_CINEMA_VERT_SHADER =
            "uniform mat4 proj_matrix;\n"
            + "attribute vec2 position;\n"
            + "attribute vec2 uv;\n"
            + "varying vec2 vScreen;\n"
            + "void main() {\n"
            + "    vScreen = uv;\n"
            + "    gl_Position = proj_matrix * vec4(position.x, position.y, 0.0, 1.0);\n"
            + "}\n";

    private static final String YAS_CINEMA_FRAG_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform samplerExternalOES texUnit;\n"
            + "uniform mat4 tex_matrix;\n"
            + "uniform float level;\n"
            + "uniform float yasMode;\n"
            + "uniform float aspect;\n"
            + "varying vec2 vScreen;\n"
            + "vec2 mapUv(vec2 p) {\n"
            + "    vec4 t = tex_matrix * vec4(p.x, p.y, 1.0, 1.0);\n"
            + "    return t.st / t.q;\n"
            + "}\n"
            + "vec3 sampleTex(vec2 p) {\n"
            + "    return texture2D(texUnit, mapUv(clamp(p, 0.001, 0.999))).rgb;\n"
            + "}\n"
            + "void main() {\n"
            + "    float lv = clamp(level, 0.0, 1.0);\n"
            + "    if (lv >= 0.999) {\n"
            + "        gl_FragColor = vec4(sampleTex(vScreen), 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    if (lv <= 0.001) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float p = 1.0 - lv;\n"
            + "    vec3 outCol = vec3(0.0);\n"
            + "    if (yasMode < 4.5) {\n"
            + "        bool horiz = (yasMode < 3.5);\n"
            + "        vec2 centered = vScreen - vec2(0.5, 0.5);\n"
            + "        float perp = horiz ? centered.y : centered.x;\n"
            + "        float para = horiz ? centered.x : centered.y;\n"
            + "        if (p <= 0.62) {\n"
            + "            float t = p / 0.62;\n"
            + "            float e = 1.0 - pow(1.0 - t, 2.6);\n"
            + "            float halfPerp = mix(0.5, 0.0045, e);\n"
            + "            float halfPara = mix(0.5, 0.485, e);\n"
            + "            float normPerp = perp / halfPerp;\n"
            + "            float normPara = para / halfPara;\n"
            + "            float inPerp = 1.0 - smoothstep(0.92, 1.02, abs(normPerp));\n"
            + "            float inPara = 1.0 - smoothstep(0.96, 1.01, abs(normPara));\n"
            + "            float mask = inPerp * inPara;\n"
            + "            if (mask > 0.001) {\n"
            + "                vec2 u = horiz\n"
            + "                    ? vec2(0.5 + normPara * 0.5, 0.5 + normPerp * 0.5)\n"
            + "                    : vec2(0.5 + normPerp * 0.5, 0.5 + normPara * 0.5);\n"
            + "                vec3 img = sampleTex(u);\n"
            + "                vec3 hot = mix(img, vec3(0.92, 0.96, 1.0), e * e * 0.68);\n"
            + "                outCol = hot * mask;\n"
            + "            }\n"
            + "            float halo = exp(-abs(perp) * mix(95.0, 38.0, e)) * (1.0 - smoothstep(0.45, 0.51, abs(para)));\n"
            + "            outCol += vec3(0.76, 0.90, 1.0) * halo * (e * e * 0.72);\n"
            + "        } else {\n"
            + "            float t = (p - 0.62) / 0.38;\n"
            + "            float e = t * t * (3.0 - 2.0 * t);\n"
            + "            float halfPara = mix(0.485, 0.003, e);\n"
            + "            float fade = pow(1.0 - t, 1.35);\n"
            + "            float lineCore = exp(-abs(perp) * mix(220.0, 140.0, e));\n"
            + "            float lineGlow = exp(-abs(perp) * mix(42.0, 26.0, e)) * 0.48;\n"
            + "            float paraMask = 1.0 - smoothstep(halfPara * 0.85, halfPara + 0.012, abs(para));\n"
            + "            float distC = length(vec2(centered.x * aspect, centered.y));\n"
            + "            float spark = exp(-distC * 32.0) * sin(t * 3.14159) * 0.95;\n"
            + "            outCol = vec3(0.86, 0.94, 1.0) * ((lineCore + lineGlow) * paraMask + spark) * fade;\n"
            + "        }\n"
            + "    } else if (yasMode < 5.5) {\n"
            + "        float e = 1.0 - pow(1.0 - p, 2.2);\n"
            + "        float s = mix(1.0, 0.64, e);\n"
            + "        vec2 q = (vScreen - vec2(0.5, 0.5)) / s;\n"
            + "        vec2 halfBox = vec2(0.5, 0.5);\n"
            + "        float rad = mix(0.01, 0.075, e);\n"
            + "        vec2 dBox = abs(q) - (halfBox - vec2(rad, rad));\n"
            + "        float sdf = length(max(dBox, 0.0)) + min(max(dBox.x, dBox.y), 0.0) - rad;\n"
            + "        float mask = 1.0 - smoothstep(-0.006, 0.006, sdf);\n"
            + "        float fade = pow(lv, 1.35);\n"
            + "        if (mask > 0.001) {\n"
            + "            outCol = sampleTex(q + vec2(0.5, 0.5)) * mask * fade;\n"
            + "        }\n"
            + "    } else if (yasMode < 6.5) {\n"
            + "        vec2 dc = (vScreen - vec2(0.5, 0.5)) * vec2(aspect, 1.0);\n"
            + "        float d = length(dc);\n"
            + "        float maxR = length(vec2(aspect * 0.5, 0.5)) + 0.04;\n"
            + "        float r = maxR * pow(lv, 1.35);\n"
            + "        float mask = 1.0 - smoothstep(r - 0.020, r + 0.008, d);\n"
            + "        vec2 uZoom = vec2(0.5, 0.5) + (vScreen - vec2(0.5, 0.5)) * mix(0.92, 1.0, lv);\n"
            + "        vec3 img = sampleTex(uZoom) * mix(0.25, 1.0, lv);\n"
            + "        float rim = exp(-abs(d - r) * 58.0) * sin(lv * 3.14159) * 0.42;\n"
            + "        outCol = img * mask + vec3(0.76, 0.90, 1.0) * rim;\n"
            + "    } else if (yasMode < 7.5) {\n"
            + "        float openHalf = 0.5 * pow(lv, 1.45);\n"
            + "        float ay = abs(vScreen.y - 0.5);\n"
            + "        float mask = 1.0 - smoothstep(openHalf - 0.022, openHalf + 0.006, ay);\n"
            + "        float edgeGlow = exp(-abs(ay - openHalf) * 70.0) * sin(lv * 3.14159) * 0.28;\n"
            + "        outCol = sampleTex(vScreen) * mask * mix(0.32, 1.0, lv) + vec3(0.82, 0.92, 1.0) * edgeGlow;\n"
            + "    } else {\n"
            + "        float off = p * 0.009;\n"
            + "        vec3 c0 = sampleTex(vScreen);\n"
            + "        vec3 c1 = sampleTex(vScreen + vec2(off, off));\n"
            + "        vec3 c2 = sampleTex(vScreen + vec2(-off, off));\n"
            + "        vec3 c3 = sampleTex(vScreen + vec2(off, -off));\n"
            + "        vec3 c4 = sampleTex(vScreen + vec2(-off, -off));\n"
            + "        vec3 blurred = (c0 * 2.0 + c1 + c2 + c3 + c4) / 6.0;\n"
            + "        float vig = 1.0 - p * 0.55 * length(vScreen - vec2(0.5, 0.5));\n"
            + "        outCol = blurred * pow(lv, 1.4) * clamp(vig, 0.0, 1.0);\n"
            + "    }\n"
            + "    gl_FragColor = vec4(clamp(outCol, 0.0, 1.0), 1.0);\n"
            + "}\n";

    private final int mDejankFrames;

    ColorFade(int displayId, Context context) {
        this(displayId, context, LocalServices.getService(DisplayManagerInternal.class));
    }

    @VisibleForTesting
    ColorFade(int displayId, Context context, DisplayManagerInternal displayManagerInternal) {
        mDisplayId = displayId;
        mDisplayManagerInternal = displayManagerInternal;
        mDejankFrames = loadDejankFrames(context);
    }

    /**
     * Warms up the color fade in preparation for turning on or off.
     * This method prepares a GL context, and captures a screen shot.
     *
     * @param mode The desired mode for the upcoming animation.
     * @return True if the color fade is ready, false if it is uncontrollable.
     */
    public boolean prepare(Context context, int mode) {
        if (Flags.colorFadeLeakFix()) {
            try (ScreenCaptureInternal.ScreenshotHardwareBuffer hardwareBuffer = captureScreen()) {
                return prepareInternal(context, mode, hardwareBuffer);
            }
        } else {
            return prepareInternal(context, mode, captureScreen());
        }
    }

    // this method can be inlined with color_fade_leak_fix flag removal
    private boolean prepareInternal(Context context, int mode,
            ScreenCaptureInternal.ScreenshotHardwareBuffer hardwareBuffer) {
        if (DEBUG) {
            Slog.d(TAG, "prepare: mode=" + mode);
        }
        mMode = mode;

        DisplayInfo displayInfo = mDisplayManagerInternal.getDisplayInfo(mDisplayId);
        if (displayInfo == null) {
            // displayInfo can be null if the associated display has been removed. There
            // is a delay between the display being removed and ColorFade being dismissed.
            return false;
        }

        // Get the display size and layer stack.
        // This is not expected to change while the color fade surface is showing.
        mDisplayLayerStack = displayInfo.layerStack;
        mDisplayWidth = displayInfo.getNaturalWidth();
        mDisplayHeight = displayInfo.getNaturalHeight();
        mLogicalAspect = (float) Math.max(1, displayInfo.logicalWidth)
                / (float) Math.max(1, displayInfo.logicalHeight);
        mUseCinemaShader = isCinemaMode(mode);

        // Set mPrepared here so if initialization fails, resources can be cleaned up.
        mPrepared = true;

        if (hardwareBuffer == null) {
            dismiss();
            return false;
        }
        final boolean isWideColor = displayInfo.colorMode == Display.COLOR_MODE_DISPLAY_P3;
        final boolean isProtected = hasProtectedContent(hardwareBuffer.getHardwareBuffer());
        if (!createSurfaceControl(hardwareBuffer.containsSecureLayers())) {
            dismiss();
            return false;
        }

        // MODE_FADE use ColorLayer to implement.
        if (mMode == MODE_FADE) {
            return true;
        }

        if (!(createEglContext(isProtected) && createEglSurface(isProtected, isWideColor)
                && setScreenshotTextureAndSetViewport(hardwareBuffer, displayInfo.rotation))) {
            dismiss();
            return false;
        }

        // Init GL
        if (!attachEglContext()) {
            return false;
        }
        try {
            if (!initGLShaders(context) || !initGLBuffers() || checkGlErrors("prepare")) {
                detachEglContext();
                dismiss();
                return false;
            }
        } finally {
            detachEglContext();
        }

        // Done.
        mCreatedResources = true;
        mLastWasProtectedContent = isProtected;
        mLastWasWideColor = isWideColor;

        // Dejanking optimization.
        // Some GL drivers can introduce a lot of lag in the first few frames as they
        // initialize their state and allocate graphics buffers for rendering.
        // Work around this problem by rendering the first frame of the animation a few
        // times.  The rest of the animation should run smoothly thereafter.
        // The frames we draw here aren't visible because we are essentially just
        // painting the screenshot as-is.
        if (mode == MODE_COOL_DOWN || isCinemaMode(mode)) {
            drawDejankFrames();
        }
        return true;
    }

    private int compileShaderSource(String source, int type) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Slog.e(TAG, "Could not compile cinema shader " + type + ":");
            Slog.e(TAG, GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    @VisibleForTesting
    void drawDejankFrames() {
        for (int i = 0; i < mDejankFrames; i++) {
            draw(1.0f);
        }
    }

    private static int loadDejankFrames(Context context) {
        try {
            return context.getResources().getInteger(
                    com.android.internal.R.integer.config_colorFadeDejankFrames);
        } catch (Resources.NotFoundException e) {
            Slog.e(TAG, "config_colorFadeDejankFrames not found, using default ("
                    + DEFAULT_DEJANK_FRAMES + ")", e);
            return DEFAULT_DEJANK_FRAMES;
        }
    }

    private String readFile(Context context, int resourceId) {
        try{
            InputStream stream = context.getResources().openRawResource(resourceId);
            return new String(Streams.readFully(new InputStreamReader(stream)));
        }
        catch (IOException e) {
            Slog.e(TAG, "Unrecognized shader " + Integer.toString(resourceId));
            throw new RuntimeException(e);
        }
    }

    private int loadShader(Context context, int resourceId, int type) {
        String source = readFile(context, resourceId);

        int shader = GLES20.glCreateShader(type);

        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);

        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Slog.e(TAG, "Could not compile shader " + shader + ", " + type + ":");
            Slog.e(TAG, GLES20.glGetShaderSource(shader));
            Slog.e(TAG, GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            shader = 0;
        }

        return shader;
    }

    private boolean initGLShaders(Context context) {
        int vshader;
        int fshader;
        if (mUseCinemaShader) {
            vshader = compileShaderSource(YAS_CINEMA_VERT_SHADER, GLES20.GL_VERTEX_SHADER);
            fshader = compileShaderSource(YAS_CINEMA_FRAG_SHADER, GLES20.GL_FRAGMENT_SHADER);
            if (vshader == 0 || fshader == 0) {
                if (vshader != 0) GLES20.glDeleteShader(vshader);
                if (fshader != 0) GLES20.glDeleteShader(fshader);
                mUseCinemaShader = false;
                vshader = loadShader(context, com.android.internal.R.raw.color_fade_vert,
                        GLES20.GL_VERTEX_SHADER);
                fshader = loadShader(context, com.android.internal.R.raw.color_fade_frag,
                        GLES20.GL_FRAGMENT_SHADER);
            }
        } else {
            vshader = loadShader(context, com.android.internal.R.raw.color_fade_vert,
                    GLES20.GL_VERTEX_SHADER);
            fshader = loadShader(context, com.android.internal.R.raw.color_fade_frag,
                    GLES20.GL_FRAGMENT_SHADER);
        }
        GLES20.glReleaseShaderCompiler();
        if (vshader == 0 || fshader == 0) return false;

        mProgram = GLES20.glCreateProgram();

        GLES20.glAttachShader(mProgram, vshader);
        GLES20.glAttachShader(mProgram, fshader);
        GLES20.glDeleteShader(vshader);
        GLES20.glDeleteShader(fshader);

        GLES20.glLinkProgram(mProgram);

        mVertexLoc = GLES20.glGetAttribLocation(mProgram, "position");
        mTexCoordLoc = GLES20.glGetAttribLocation(mProgram, "uv");

        mProjMatrixLoc = GLES20.glGetUniformLocation(mProgram, "proj_matrix");
        mTexMatrixLoc = GLES20.glGetUniformLocation(mProgram, "tex_matrix");

        mOpacityLoc = GLES20.glGetUniformLocation(mProgram, "opacity");
        mGammaLoc = GLES20.glGetUniformLocation(mProgram, "gamma");
        mLevelLoc = GLES20.glGetUniformLocation(mProgram, "level");
        mYasModeLoc = GLES20.glGetUniformLocation(mProgram, "yasMode");
        mAspectLoc = GLES20.glGetUniformLocation(mProgram, "aspect");
        mTexUnitLoc = GLES20.glGetUniformLocation(mProgram, "texUnit");

        GLES20.glUseProgram(mProgram);
        GLES20.glUniform1i(mTexUnitLoc, 0);
        GLES20.glUseProgram(0);

        return true;
    }

    private void destroyGLShaders() {
        GLES20.glDeleteProgram(mProgram);
        checkGlErrors("glDeleteProgram");
    }

    private boolean initGLBuffers() {
        //Fill vertices
        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);

        // Setup GL Textures — GL_LINEAR gives silky bilinear filtering with zero moire/glitch
        final int filter = mUseCinemaShader ? GLES20.GL_LINEAR : GLES20.GL_NEAREST;
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER,
                filter);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER,
                filter);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);

        // Setup GL Buffers
        GLES20.glGenBuffers(2, mGLBuffers, 0);

        // fill vertex buffer
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGLBuffers[0]);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, mVertexBuffer.capacity() * 4,
                            mVertexBuffer, GLES20.GL_STATIC_DRAW);

        // fill tex buffer
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGLBuffers[1]);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, mTexCoordBuffer.capacity() * 4,
                            mTexCoordBuffer, GLES20.GL_STATIC_DRAW);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);

        return true;
    }

    private void destroyGLBuffers() {
        GLES20.glDeleteBuffers(2, mGLBuffers, 0);
        checkGlErrors("glDeleteBuffers");
    }

    private static void setQuad(FloatBuffer vtx, float x, float y, float w, float h) {
        if (DEBUG) {
            Slog.d(TAG, "setQuad: x=" + x + ", y=" + y + ", w=" + w + ", h=" + h);
        }
        vtx.put(0, x);
        vtx.put(1, y);
        vtx.put(2, x);
        vtx.put(3, y + h);
        vtx.put(4, x + w);
        vtx.put(5, y + h);
        vtx.put(6, x + w);
        vtx.put(7, y);
    }

    /**
     * Dismisses the color fade animation resources.
     *
     * This function destroys the resources that are created for the color fade
     * animation but does not clean up the surface.
     */
    public void dismissResources() {
        if (DEBUG) {
            Slog.d(TAG, "dismissResources");
        }

        if (mCreatedResources) {
            attachEglContext();
            try {
                destroyScreenshotTexture();
                destroyGLShaders();
                destroyGLBuffers();
                destroyEglSurface();
            } finally {
                detachEglContext();
            }
            // This is being called with no active context so shouldn't be
            // needed but is safer to not change for now.
            GLES20.glFlush();
            mCreatedResources = false;
        }
    }

    /**
     * Dismisses the color fade animation surface and cleans up.
     *
     * To prevent stray photons from leaking out after the color fade has been
     * turned off, it is a good idea to defer dismissing the animation until the
     * color fade has been turned back on fully.
     */
    public void dismiss() {
        if (DEBUG) {
            Slog.d(TAG, "dismiss");
        }

        if (mPrepared) {
            dismissResources();
            destroyEglSurface();
            destroySurface();
            mPrepared = false;
        }
    }

    /**
     * Destroys ColorFade animation and its resources
     *
     * This method should be called when the ColorFade is no longer in use; i.e. when
     * the {@link #mDisplayId display} has been removed.
     */
    public void destroy() {
        if (DEBUG) {
            Slog.d(TAG, "destroy");
        }
        if (Flags.colorFadeLeakFix() || mPrepared) {
            if (mCreatedResources) {
                if (attachEglContext()) {
                    try {
                        destroyScreenshotTexture();
                        destroyGLShaders();
                        destroyGLBuffers();
                    } finally {
                        detachEglContext();
                    }
                }
            }
            // destroyEglContext() destroys the context (and associated GL resources).
            // To prevent EGL surface leaks, we must also explicitly destroy the EGL surface
            // regardless of the mCreatedResources flag.
            destroyEglSurface();
            destroyEglContext();
            destroySurface();
        }
    }

    /**
     * Draws an animation frame showing the color fade activated at the
     * specified level.
     *
     * @param level The color fade level.
     * @return True if successful.
     */
    public boolean draw(float level) {
        if (DEBUG) {
            Slog.d(TAG, "drawFrame: level=" + level);
        }

        if (!mPrepared) {
            return false;
        }

        if (mMode == MODE_FADE) {
            return showSurface(1.0f - level);
        }

        if (!attachEglContext()) {
            return false;
        }
        try {
            // Clear frame to solid black.
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            if (mUseCinemaShader && isCinemaMode(mMode)) {
                drawCinemaFrame(level);
            } else {
                // Draw the standard cool-down / warm-up frame.
                double one_minus_level = 1 - level;
                double cos = Math.cos(Math.PI * one_minus_level);
                double sign = cos < 0 ? -1 : 1;
                float opacity = (float) -Math.pow(one_minus_level, 2) + 1;
                float gamma = (float) ((0.5d * sign * Math.pow(cos, 2) + 0.5d) * 0.9d + 0.1d);
                drawFaded(opacity, 1.f / gamma);
            }
            if (checkGlErrors("drawFrame")) {
                return false;
            }

            EGL14.eglSwapBuffers(mEglDisplay, mEglSurface);
        } finally {
            detachEglContext();
        }
        return showSurface(1.0f);
    }

    /** 120 Hz OpenGL ES fragment-shader cinema screen-off renderer (zero glitch, GL_LINEAR). */
    private void drawCinemaFrame(float level) {
        GLES20.glUseProgram(mProgram);
        GLES20.glUniformMatrix4fv(mProjMatrixLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniformMatrix4fv(mTexMatrixLoc, 1, false, mTexMatrix, 0);
        GLES20.glUniform1f(mLevelLoc, Math.max(0f, Math.min(1f, level)));
        GLES20.glUniform1f(mYasModeLoc, (float) mMode);
        GLES20.glUniform1f(mAspectLoc, mLogicalAspect);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGLBuffers[0]);
        GLES20.glEnableVertexAttribArray(mVertexLoc);
        GLES20.glVertexAttribPointer(mVertexLoc, 2, GLES20.GL_FLOAT, false, 0, 0);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGLBuffers[1]);
        GLES20.glEnableVertexAttribArray(mTexCoordLoc);
        GLES20.glVertexAttribPointer(mTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, 0);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
    }

    private void drawFaded(float opacity, float gamma) {
        if (DEBUG) {
            Slog.d(TAG, "drawFaded: opacity=" + opacity + ", gamma=" + gamma);
        }
        // Use shaders
        GLES20.glUseProgram(mProgram);

        // Set Uniforms
        GLES20.glUniformMatrix4fv(mProjMatrixLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniformMatrix4fv(mTexMatrixLoc, 1, false, mTexMatrix, 0);
        GLES20.glUniform1f(mOpacityLoc, opacity);
        GLES20.glUniform1f(mGammaLoc, gamma);

        // Use textures
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        // draw the plane
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGLBuffers[0]);
        GLES20.glEnableVertexAttribArray(mVertexLoc);
        GLES20.glVertexAttribPointer(mVertexLoc, 2, GLES20.GL_FLOAT, false, 0, 0);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGLBuffers[1]);
        GLES20.glEnableVertexAttribArray(mTexCoordLoc);
        GLES20.glVertexAttribPointer(mTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, 0);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        // clean up
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
    }

    private void ortho(float left, float right, float bottom, float top, float znear, float zfar) {
        mProjMatrix[0] = 2f / (right - left);
        mProjMatrix[1] = 0;
        mProjMatrix[2] = 0;
        mProjMatrix[3] = 0;
        mProjMatrix[4] = 0;
        mProjMatrix[5] = 2f / (top - bottom);
        mProjMatrix[6] = 0;
        mProjMatrix[7] = 0;
        mProjMatrix[8] = 0;
        mProjMatrix[9] = 0;
        mProjMatrix[10] = -2f / (zfar - znear);
        mProjMatrix[11] = 0;
        mProjMatrix[12] = -(right + left) / (right - left);
        mProjMatrix[13] = -(top + bottom) / (top - bottom);
        mProjMatrix[14] = -(zfar + znear) / (zfar - znear);
        mProjMatrix[15] = 1f;
    }

    private boolean setScreenshotTextureAndSetViewport(
            ScreenCaptureInternal.ScreenshotHardwareBuffer screenshotBuffer,
            @Surface.Rotation int rotation) {
        if (!attachEglContext()) {
            return false;
        }
        try {
            if (!mTexNamesGenerated) {
                GLES20.glGenTextures(1, mTexNames, 0);
                if (checkGlErrors("glGenTextures")) {
                    return false;
                }
                mTexNamesGenerated = true;
            }

            final SurfaceTexture st = new SurfaceTexture(mTexNames[0]);
            final Surface s = new Surface(st);
            try {
                s.attachAndQueueBufferWithColorSpace(screenshotBuffer.getHardwareBuffer(),
                        screenshotBuffer.getColorSpace());

                st.updateTexImage();
                st.getTransformMatrix(mTexMatrix);
            } finally {
                s.release();
                st.release();
            }
            // if screen is rotated, map texture starting different corner
            int indexDelta = (rotation == Surface.ROTATION_90) ? 2
                            : (rotation == Surface.ROTATION_180) ? 4
                            : (rotation == Surface.ROTATION_270) ? 6 : 0;

            // Set up texture coordinates for a quad.
            // We might need to change this if the texture ends up being
            // a different size from the display for some reason.
            mTexCoordBuffer.put(indexDelta, 0f);
            mTexCoordBuffer.put(indexDelta + 1, 0f);
            mTexCoordBuffer.put((indexDelta + 2) % 8, 0f);
            mTexCoordBuffer.put((indexDelta + 3) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 4) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 5) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 6) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 7) % 8, 0f);

            // Set up our viewport.
            GLES20.glViewport(0, 0, mDisplayWidth, mDisplayHeight);
            ortho(0, mDisplayWidth, 0, mDisplayHeight, -1, 1);
        } finally {
            detachEglContext();
        }
        return true;
    }

    private void destroyScreenshotTexture() {
        if (mTexNamesGenerated) {
            mTexNamesGenerated = false;
            GLES20.glDeleteTextures(1, mTexNames, 0);
            checkGlErrors("glDeleteTextures");
        }
    }

    private ScreenCaptureInternal.ScreenshotHardwareBuffer captureScreen() {
        ScreenCaptureInternal.ScreenshotHardwareBuffer screenshotBuffer =
                mDisplayManagerInternal.systemScreenshot(mDisplayId);
        if (screenshotBuffer == null) {
            Slog.e(TAG, "Failed to take screenshot. Buffer is null");
            return null;
        }
        return screenshotBuffer;
    }

    private boolean createSurfaceControl(boolean isSecure) {
        if (mSurfaceControl != null) {
            mTransaction.setSecure(mSurfaceControl, isSecure).apply();
            return true;
        }

        try {
            final SurfaceControl.Builder builder = new SurfaceControl.Builder()
                    .setName("ColorFade")
                    .setSecure(isSecure)
                    .setCallsite("ColorFade.createSurface");
            if (mMode == MODE_FADE) {
                builder.setColorLayer();
            } else {
                builder.setContainerLayer();
            }
            mSurfaceControl = builder.build();
        } catch (OutOfResourcesException ex) {
            Slog.e(TAG, "Unable to create surface.", ex);
            return false;
        }

        mTransaction.setLayerStack(mSurfaceControl, mDisplayLayerStack);
        mTransaction.setWindowCrop(mSurfaceControl, mDisplayWidth, mDisplayHeight);
        mSurfaceLayout = new NaturalSurfaceLayout(mDisplayManagerInternal, mDisplayId,
                mSurfaceControl);
        mSurfaceLayout.onDisplayTransaction(mTransaction);
        mTransaction.apply();

        if (mMode != MODE_FADE) {
            final SurfaceControl.Builder b = new SurfaceControl.Builder()
                    .setName("ColorFade BLAST")
                    .setParent(mSurfaceControl)
                    .setHidden(false)
                    .setSecure(isSecure)
                    .setBLASTLayer();
            mBLASTSurfaceControl = b.build();
            mBLASTBufferQueue = new BLASTBufferQueue("ColorFade", /*updateDestinationFrame*/ true);
            mBLASTBufferQueue.update(mBLASTSurfaceControl, mDisplayWidth, mDisplayHeight,
                    PixelFormat.TRANSLUCENT);
            mSurface = mBLASTBufferQueue.createSurface();
        }
        return true;
    }

    private boolean createEglContext(boolean isProtected) {
        if (mEglDisplay == null) {
            mEglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (mEglDisplay == EGL14.EGL_NO_DISPLAY) {
                logEglError("eglGetDisplay");
                return false;
            }

            int[] version = new int[2];
            if (!EGL14.eglInitialize(mEglDisplay, version, 0, version, 1)) {
                mEglDisplay = null;
                logEglError("eglInitialize");
                return false;
            }
        }

        if (mEglConfig == null) {
            int[] eglConfigAttribList = new int[] {
                    EGL14.EGL_RENDERABLE_TYPE,
                    EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
            };
            int[] numEglConfigs = new int[1];
            EGLConfig[] eglConfigs = new EGLConfig[1];
            if (!EGL14.eglChooseConfig(mEglDisplay, eglConfigAttribList, 0,
                    eglConfigs, 0, eglConfigs.length, numEglConfigs, 0)) {
                logEglError("eglChooseConfig");
                return false;
            }
            if (numEglConfigs[0] <= 0) {
                Slog.e(TAG, "no valid config found");
                return false;
            }

            mEglConfig = eglConfigs[0];
        }

        // The old context needs to be destroyed if the protected flag has changed. The context will
        // be recreated based on the protected flag
        if (mEglContext != null && isProtected != mLastWasProtectedContent) {
            EGL14.eglDestroyContext(mEglDisplay, mEglContext);
            mEglContext = null;
        }

        if (mEglContext == null) {
            int[] eglContextAttribList = new int[] {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE, EGL14.EGL_NONE,
                    EGL14.EGL_NONE
            };
            if (isProtected) {
                eglContextAttribList[2] = EGL_PROTECTED_CONTENT_EXT;
                eglContextAttribList[3] = EGL14.EGL_TRUE;
            }
            mEglContext = EGL14.eglCreateContext(mEglDisplay, mEglConfig, EGL14.EGL_NO_CONTEXT,
                    eglContextAttribList, 0);
            if (mEglContext == null) {
                logEglError("eglCreateContext");
                return false;
            }
        }
        return true;
    }

    private boolean createEglSurface(boolean isProtected, boolean isWideColor) {
        // The old surface needs to be destroyed if either the protected flag or wide color flag has
        // changed. The surface will be recreated based on the new flags.
        boolean didContentAttributesChange =
                isProtected != mLastWasProtectedContent || isWideColor != mLastWasWideColor;
        if (mEglSurface != null && didContentAttributesChange) {
            EGL14.eglDestroySurface(mEglDisplay, mEglSurface);
            mEglSurface = null;
        }

        if (mEglSurface == null) {
            int[] eglSurfaceAttribList = new int[] {
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE
            };

            int index = 0;
            // If the current display is in wide color, then so is the screenshot.
            if (isWideColor) {
                eglSurfaceAttribList[index++] = EGL_GL_COLORSPACE_KHR;
                eglSurfaceAttribList[index++] = EGL_GL_COLORSPACE_DISPLAY_P3_PASSTHROUGH_EXT;
            }
            if (isProtected) {
                eglSurfaceAttribList[index++] = EGL_PROTECTED_CONTENT_EXT;
                eglSurfaceAttribList[index] = EGL14.EGL_TRUE;
            }
            // turn our SurfaceControl into a Surface
            mEglSurface = EGL14.eglCreateWindowSurface(mEglDisplay, mEglConfig, mSurface,
                    eglSurfaceAttribList, 0);
            if (mEglSurface == null) {
                logEglError("eglCreateWindowSurface");
                return false;
            }
        }
        return true;
    }

    private void destroyEglSurface() {
        if (mEglDisplay != null && mEglSurface != null) {
            if (!EGL14.eglDestroySurface(mEglDisplay, mEglSurface)) {
                logEglError("eglDestroySurface");
            }
            mEglSurface = null;
        }
    }

    private void destroySurface() {
        if (mSurfaceControl != null) {
            mSurfaceLayout.dispose();
            mSurfaceLayout = null;
            mTransaction.remove(mSurfaceControl).apply();
            if (mSurface != null) {
                mSurface.release();
                mSurface = null;
            }

            if (mBLASTSurfaceControl != null) {
                mBLASTSurfaceControl.release();
                mBLASTSurfaceControl = null;
                mBLASTBufferQueue.destroy();
                mBLASTBufferQueue = null;
            }

            mSurfaceControl = null;
            mSurfaceVisible = false;
            mSurfaceAlpha = 0f;
        }
    }

    private boolean showSurface(float alpha) {
        if (!mSurfaceVisible || mSurfaceAlpha != alpha) {
            mTransaction.setLayer(mSurfaceControl, COLOR_FADE_LAYER)
                    .setAlpha(mSurfaceControl, alpha)
                    .show(mSurfaceControl)
                    .apply();
            mSurfaceVisible = true;
            mSurfaceAlpha = alpha;
        }
        return true;
    }

    private boolean attachEglContext() {
        if (mEglSurface == null) {
            return false;
        }
        if (!EGL14.eglMakeCurrent(mEglDisplay, mEglSurface, mEglSurface, mEglContext)) {
            logEglError("eglMakeCurrent");
            return false;
        }
        return true;
    }

    private void detachEglContext() {
        if (mEglDisplay != null) {
            EGL14.eglMakeCurrent(mEglDisplay,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        }
    }

    private void destroyEglContext() {
        if (mEglDisplay != null && mEglContext != null) {
            EGL14.eglMakeCurrent(mEglDisplay,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (!EGL14.eglDestroyContext(mEglDisplay, mEglContext)) {
                logEglError("eglDestroyContext");
            }
            mEglContext = null;
        }
    }

    private static FloatBuffer createNativeFloatBuffer(int size) {
        ByteBuffer bb = ByteBuffer.allocateDirect(size * 4);
        bb.order(ByteOrder.nativeOrder());
        return bb.asFloatBuffer();
    }

    private static void logEglError(String func) {
        Slog.e(TAG, func + " failed: error " + EGL14.eglGetError(), new Throwable());
    }

    private static boolean checkGlErrors(String func) {
        return checkGlErrors(func, true);
    }

    private static boolean checkGlErrors(String func, boolean log) {
        boolean hadError = false;
        int error;
        while ((error = GLES20.glGetError()) != GLES20.GL_NO_ERROR) {
            if (log) {
                Slog.e(TAG, func + " failed: error " + error, new Throwable());
            }
            hadError = true;
        }
        return hadError;
    }

    public void dump(PrintWriter pw) {
        pw.println();
        pw.println("Color Fade State:");
        pw.println("  mPrepared=" + mPrepared);
        pw.println("  mMode=" + mMode);
        pw.println("  mDisplayLayerStack=" + mDisplayLayerStack);
        pw.println("  mDisplayWidth=" + mDisplayWidth);
        pw.println("  mDisplayHeight=" + mDisplayHeight);
        pw.println("  mSurfaceVisible=" + mSurfaceVisible);
        pw.println("  mSurfaceAlpha=" + mSurfaceAlpha);
    }

    /**
     * Keeps a surface aligned with the natural orientation of the device.
     * Updates the position and transformation of the matrix whenever the display
     * is rotated.  This is a little tricky because the display transaction
     * callback can be invoked on any thread, not necessarily the thread that
     * owns the color fade.
     */
    private static final class NaturalSurfaceLayout implements DisplayTransactionListener {
        private final DisplayManagerInternal mDisplayManagerInternal;
        private final int mDisplayId;
        private SurfaceControl mSurfaceControl;

        public NaturalSurfaceLayout(DisplayManagerInternal displayManagerInternal,
                int displayId, SurfaceControl surfaceControl) {
            mDisplayManagerInternal = displayManagerInternal;
            mDisplayId = displayId;
            mSurfaceControl = surfaceControl;
            mDisplayManagerInternal.registerDisplayTransactionListener(this);
        }

        public void dispose() {
            synchronized (this) {
                mSurfaceControl = null;
            }
            mDisplayManagerInternal.unregisterDisplayTransactionListener(this);
        }

        @Override
        public void onDisplayTransaction(Transaction t) {
            synchronized (this) {
                if (mSurfaceControl == null) {
                    return;
                }

                DisplayInfo displayInfo = mDisplayManagerInternal.getDisplayInfo(mDisplayId);
                if (displayInfo == null) {
                    // displayInfo can be null if the associated display has been removed. There
                    // is a delay between the display being removed and ColorFade being dismissed.
                    return;
                }

                switch (displayInfo.rotation) {
                    case Surface.ROTATION_0:
                        t.setPosition(mSurfaceControl, 0, 0);
                        t.setMatrix(mSurfaceControl, 1, 0, 0, 1);
                        break;
                    case Surface.ROTATION_90:
                        t.setPosition(mSurfaceControl, 0, displayInfo.logicalHeight);
                        t.setMatrix(mSurfaceControl, 0, -1, 1, 0);
                        break;
                    case Surface.ROTATION_180:
                        t.setPosition(mSurfaceControl, displayInfo.logicalWidth,
                                displayInfo.logicalHeight);
                        t.setMatrix(mSurfaceControl, -1, 0, 0, -1);
                        break;
                    case Surface.ROTATION_270:
                        t.setPosition(mSurfaceControl, displayInfo.logicalWidth, 0);
                        t.setMatrix(mSurfaceControl, 0, 1, -1, 0);
                        break;
                }
            }
        }
    }
}
