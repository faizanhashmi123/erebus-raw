/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig as Egl14Config
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.view.Surface
import com.erebus.raw.camera.NativeCamera
import com.erebus.raw.cinema.CropPreset
import com.erebus.raw.cinema.LogProfileMath
import com.erebus.raw.cinema.NormRectF
import com.erebus.raw.cinema.PreviewCurve
import com.erebus.raw.logging.ErebusLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay as Egl10Display
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

class ErebusRecordableEglConfigChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: Egl10Display): EGLConfig {
        val attrsList = listOf(
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL10.EGL_NONE
            ),
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 0x0040,
                EGL10.EGL_NONE
            ),
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_NONE
            )
        )
        val numConfigs = IntArray(1)
        val configs = arrayOfNulls<EGLConfig>(1)
        for (attrs in attrsList) {
            if (egl.eglChooseConfig(display, attrs, configs, 1, numConfigs) && numConfigs[0] > 0 && configs[0] != null) {
                return configs[0]!!
            }
        }
        throw IllegalStateException("No compatible ES3/RGBA8 EGLConfig available")
    }
}

data class EncoderSurfaceSink(
    val surface: Surface,
    val width: Int,
    val height: Int,
    val rotationDeg: Int,
    val startMonoNs: Long,
    val targetFps: Double,
    val bitDepth: Int = 8,
    val codecName: String? = null,
    val onSurfaceSetupFailed: ((String) -> Unit)? = null,
    val onFrameEncoded: (Long) -> Unit
)

/**
 * Immutable GPU monitoring parameters consumed lock-free on each GL draw pass.
 */
data class GlMonitoringConfig(
    val previewCurve: PreviewCurve = PreviewCurve.DEFAULT_LOG,
    val monitorAsRec709: Boolean = false,
    val lutEnabled: Boolean = false,
    val manualWb: Boolean = false,
    val manualWbGains: FloatArray = floatArrayOf(1f, 1f, 1f),
    val falseColourEnabled: Boolean = false,
    val zebraThresholdPct: Int = 0,
    val focusPeakingLevel: Int = 0, // 0=OFF, 1=LOW, 2=HIGH
    val histogramEnabled: Boolean = false,
    val waveformEnabled: Boolean = false,
    val magnifyEnabled: Boolean = false,
    val focusPivotX: Float = 0.5f,
    val focusPivotY: Float = 0.5f,
    val displayRotationDeg: Int = 90,
    val isFakeCamera: Boolean = true,
    val isFrontCamera: Boolean = false,
    val cropPreset: CropPreset = CropPreset.FULL,
    val cropNormRect: NormRectF = NormRectF(0f, 0f, 1f, 1f),
    val burnCropIntoExport: Boolean = false,
    val oesManualWbDelta: FloatArray = floatArrayOf(1f, 1f, 1f),
    val customRec709ToTarget: FloatArray? = null,
    val colorChroma: Float = 1.0f,
    val colorShadow: Float = 0.0f,
    val zoomRatio: Float = 1.0f,
    val bakeLutInEncoder: Boolean = false,
    val appleModeEnabled: Boolean = false,
    val appleHdrHlg: Boolean = false,
    val appleExpCompGain: Float = 1.0f,
    val appleFaceValid: Boolean = false,
    val appleFaceRect: FloatArray = floatArrayOf(0.5f, 0.5f, 0.1f, 0.1f),
    val appleFaceGain: Float = 1.0f
)

/**
 * OpenGL ES 3.0 renderer consuming packed RAW10/RAW12/RAW16 sensor buffers directly on GPU.
 * Performs unpacking, black/white normalization, Bayer demosaic, WB gains, 3x3 CCM,
 * Log/Rec709/Linear curves, optional 3D .cube LUT, zebras, Sobel focus peaking,
 * false colour, 2x magnify zoom, and GPU-downsampled FBO scopes without CPU demosaicing.
 */
class ErebusRawGlRenderer(
    private val scopeCallback: (rgba: ByteBuffer, w: Int, h: Int) -> Unit
) : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "ErebusRawGlRenderer"
        const val SCOPE_WIDTH = 160
        const val SCOPE_HEIGHT = 90
        const val LTM_WIDTH = 240
        const val LTM_HEIGHT = 135

        private val FULLSCREEN_QUAD = floatArrayOf(
            // x, y, u, v
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )

        internal const val VERTEX_SHADER = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        internal const val SHARED_UNIFORMS_AND_MATH_GLSL = """
uniform sampler3D uLutTex;

uniform ivec2 uImageSize;
uniform int uRowStride;
uniform int uPixelFormat;   // 0=RAW10, 1=RAW12, 2=RAW16
uniform int uCfaPattern;    // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
uniform int uRotationDeg;   // 0, 90, 180, 270
uniform int uAspectRotationDeg; // 0, 90, 180, 270 for display/crop aspect
uniform int uOesInvertY;    // 1 = invert top-down Y before uOesTexMatrix (standard SurfaceTexture), 0 = no invert
uniform int uMirrorX;       // 1 = horizontal mirror for front/selfie preview
uniform float uViewportAspect;
uniform int uScopeMode;     // 0=display, 1=scope FBO (no overlays/zoom)

uniform vec4 uBlackLevel;
uniform float uWhiteLevel;
uniform vec3 uWbGains;
uniform mat3 uCamToSrgb;
uniform mat3 uRec709ToTarget;
uniform mat3 uTargetToRec709;

uniform int uCurveMode;     // 0..11 matching PreviewCurve.id
uniform int uMonitorRec709; // 1 = apply Target->Rec.709 display transform on screen preview only
uniform int uLutEnabled;
uniform int uLutSize;
uniform vec3 uLutDomainMin;
uniform vec3 uLutDomainMax;

uniform int uFalseColour;
uniform float uZebraThreshold;
uniform int uPeakingLevel;
uniform float uMagnifyScale;
uniform vec2 uFocusPivot;
uniform int uBurnCrop;
uniform vec4 uCropBounds;   // (left, top, right, bottom) in top-down display UV
uniform float uColorChroma;
uniform float uColorShadow;

uniform sampler2D uLtmBlurTex;
uniform int uAppleMode;
uniform int uAppleHdrHlg;
uniform int uAppleHlgToSdrPreview;
uniform int uLtmPass;
uniform int uLtmFloat;
uniform float uAppleExpComp;
uniform sampler3D uAppleLutTex;
uniform int uAppleLutSize;
uniform int uAppleFaceValid;
uniform vec4 uAppleFaceRect;
uniform float uAppleFaceGain;

float encodeRec709(float x) {
    float c = clamp(x, 0.0, 1.0);
    return (c < 0.018) ? (4.5 * c) : clamp(1.099 * pow(max(c, 1e-6), 0.45) - 0.099, 0.0, 1.0);
}

float decodeRec709(float y) {
    float c = clamp(y, 0.0, 1.0);
    return (c < 0.081) ? (c / 4.5) : pow(max((c + 0.099) / 1.099, 1e-6), 1.0 / 0.45);
}

float encodeCurveScalar(float xIn, int mode) {
    float x = (mode == 9) ? xIn : max(xIn, 0.0);
    float outVal = 0.0;
    if (mode == 0) {
        outVal = encodeRec709(x);
    } else if (mode == 1) {
        outVal = clamp(x, 0.0, 1.0);
    } else if (mode == 2) {
        outVal = (x < 0.005)
            ? (8.28360593 * x + 0.09246575)
            : (0.08692876 * log(max(x + 0.00549407, 1e-6)) + 0.53001334);
    } else if (mode == 3) {
        outVal = (x <= 0.010591)
            ? (5.367655 * x + 0.092809)
            : (0.247190 * (log(max(5.555556 * x + 0.052272, 1e-6)) * 0.4342944819) + 0.385537);
    } else if (mode == 4) {
        outVal = (x < 0.01125)
            ? ((x * (171.2102947 - 95.0) / 0.01125 + 95.0) / 1023.0)
            : ((420.0 + (log(max((x + 0.01) / 0.19, 1e-6)) * 0.4342944819) * 261.5) / 1023.0);
    } else if (mode == 5) {
        outVal = (x < 0.01)
            ? (5.6 * x + 0.125)
            : (0.241514 * (log(max(x + 0.00873, 1e-6)) * 0.4342944819) + 0.598206);
    } else if (mode == 6) {
        float t = x / 0.9;
        outVal = (t <= 0.014)
            ? (1.9754798 * t + 0.12512219)
            : (0.36726845 * (log(max(14.98325 * t + 1.0, 1e-6)) * 0.4342944819) + 0.12240537);
    } else if (mode == 7) {
        outVal = (x < 0.000889)
            ? (8.799461 * x + 0.092864)
            : (0.245281 * (log(max(5.555556 * x + 0.064829, 1e-6)) * 0.4342944819) + 0.384316);
    } else if (mode == 8) {
        outVal = (x <= 0.00262409)
            ? (x * 10.44426855)
            : ((log2(max(x + 0.0075, 1e-6)) + 7.0) * 0.07329248);
    } else if (mode == 9) {
        float r0 = -0.05641088;
        if (x < r0) {
            outVal = 0.0;
        } else if (x < 0.01) {
            float d = x - r0;
            outVal = 47.28711236 * d * d;
        } else {
            outVal = 0.08550479 * log2(max(x + 0.00964052, 1e-6)) + 0.69336945;
        }
    } else if (mode == 10) {
        outVal = (x <= 0.0078125)
            ? (10.54023774 * x + 0.07290553)
            : ((log2(max(x, 1e-6)) + 9.72) / 17.52);
    } else {
        float c = clamp(x, 0.0, 1.0);
        outVal = (c <= 0.08333333)
            ? sqrt(max(3.0 * c, 0.0))
            : (0.17883277 * log(max(12.0 * c - 0.28466892, 1e-6)) + 0.55991073);
    }
    return clamp(outVal, 0.0, 1.0);
}

float decodeCurveScalar(float yIn, int mode) {
    float y = clamp(yIn, 0.0, 1.0);
    if (mode == 0) return decodeRec709(y);
    if (mode == 1) return y;
    if (mode == 2) {
        return (y < 0.13388378)
            ? (y - 0.09246575) / 8.28360593
            : (exp(clamp((y - 0.53001334) / 0.08692876, -15.0, 8.0)) - 0.00549407);
    }
    if (mode == 3) {
        return (y <= 0.14965783)
            ? (y - 0.092809) / 5.367655
            : ((pow(10.0, clamp((y - 0.385537) / 0.247190, -10.0, 4.0)) - 0.052272) / 5.555556);
    }
    if (mode == 4) {
        return (y < (171.2102947 / 1023.0))
            ? ((y * 1023.0 - 95.0) * 0.01125 / (171.2102947 - 95.0))
            : (pow(10.0, clamp((y * 1023.0 - 420.0) / 261.5, -10.0, 4.0)) * 0.19 - 0.01);
    }
    if (mode == 5) {
        return (y < 0.181)
            ? (y - 0.125) / 5.6
            : (pow(10.0, clamp((y - 0.598206) / 0.241514, -10.0, 4.0)) - 0.00873);
    }
    if (mode == 6) {
        float t = (y <= 0.15277891)
            ? ((y - 0.12512219) / 1.9754798)
            : ((pow(10.0, clamp((y - 0.12240537) / 0.36726845, -10.0, 4.0)) - 1.0) / 14.98325);
        return t * 0.9;
    }
    if (mode == 7) {
        return (y < 0.10068669)
            ? (y - 0.092864) / 8.799461
            : ((pow(10.0, clamp((y - 0.384316) / 0.245281, -10.0, 4.0)) - 0.064829) / 5.555556);
    }
    if (mode == 8) {
        return (y <= 0.02740668)
            ? (y / 10.44426855)
            : (exp2(clamp(y / 0.07329248 - 7.0, -20.0, 10.0)) - 0.0075);
    }
    if (mode == 9) {
        float r0 = -0.05641088;
        if (y <= 0.0) return r0;
        if (y < 0.20813634) return r0 + sqrt(max(y / 47.28711236, 0.0));
        return exp2(clamp((y - 0.69336945) / 0.08550479, -20.0, 10.0)) - 0.00964052;
    }
    if (mode == 10) {
        return (y <= 0.15525114)
            ? ((y - 0.07290553) / 10.54023774)
            : exp2(clamp(y * 17.52 - 9.72, -20.0, 10.0));
    }
    return (y <= 0.5)
        ? ((y * y) / 3.0)
        : ((exp(clamp((y - 0.55991073) / 0.17883277, -15.0, 10.0)) + 0.28466892) / 12.0);
}

vec3 applyCurve(vec3 lin) {
    vec3 c = (uCurveMode == 9) ? lin : max(lin, vec3(0.0));
    return vec3(
        encodeCurveScalar(c.r, uCurveMode),
        encodeCurveScalar(c.g, uCurveMode),
        encodeCurveScalar(c.b, uCurveMode)
    );
}

vec3 applyMonitorRec709(vec3 encodedLog) {
    vec3 targetLin = vec3(
        decodeCurveScalar(encodedLog.r, uCurveMode),
        decodeCurveScalar(encodedLog.g, uCurveMode),
        decodeCurveScalar(encodedLog.b, uCurveMode)
    );
    vec3 rec709Lin = max(vec3(0.0), uTargetToRec709 * targetLin);
    return vec3(encodeRec709(rec709Lin.r), encodeRec709(rec709Lin.g), encodeRec709(rec709Lin.b));
}

vec3 mapFalseColour(float v) {
    if (v < 0.02) return vec3(0.42, 0.12, 0.72);
    if (v < 0.14) return vec3(0.12, 0.35, 0.88);
    if (v < 0.36) return vec3(0.16, 0.65, 0.65);
    if (v < 0.44) return vec3(0.18, 0.74, 0.36);
    if (v < 0.54) return vec3(0.88, 0.48, 0.62);
    if (v < 0.70) return vec3(v * 0.85);
    if (v < 0.88) return vec3(0.90, 0.72, 0.08);
    if (v < 0.98) return vec3(0.92, 0.42, 0.10);
    return vec3(0.88, 0.14, 0.14);
}

vec2 rotateScreenUv(vec2 uv, int deg) {
    if (deg == 90)  return vec2(uv.y, 1.0 - uv.x);
    if (deg == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (deg == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

bool computeSensorUv(out vec2 outSensorUv) {
    if (uImageSize.x <= 1 || uImageSize.y <= 1) {
        return false;
    }
    vec2 uv = vUv;
    vec2 cropSpan = (uBurnCrop == 1) ? max(vec2(0.01), uCropBounds.zw - uCropBounds.xy) : vec2(1.0);
    if (uScopeMode == 0) {
        float baseImgW = (uAspectRotationDeg == 90 || uAspectRotationDeg == 270) ? float(uImageSize.y) : float(uImageSize.x);
        float baseImgH = (uAspectRotationDeg == 90 || uAspectRotationDeg == 270) ? float(uImageSize.x) : float(uImageSize.y);
        float imgW = baseImgW * cropSpan.x;
        float imgH = baseImgH * cropSpan.y;
        float imgAspect = imgW / max(1.0, imgH);
        vec2 fitUv = uv;
        if (uViewportAspect > imgAspect) {
            float scale = uViewportAspect / imgAspect;
            fitUv.x = (uv.x - 0.5) * scale + 0.5;
        } else {
            float scale = imgAspect / uViewportAspect;
            fitUv.y = (uv.y - 0.5) * scale + 0.5;
        }
        vec2 glPivot = vec2(uFocusPivot.x, 1.0 - uFocusPivot.y);
        fitUv = (fitUv - glPivot) / max(1.0, uMagnifyScale) + glPivot;
        if (fitUv.x < 0.0 || fitUv.x > 1.0 || fitUv.y < 0.0 || fitUv.y > 1.0) {
            return false;
        }
        uv = fitUv;
    }
    vec2 topDownUv = vec2(uv.x, 1.0 - uv.y);
    if (uMirrorX == 1) {
        topDownUv.x = 1.0 - topDownUv.x;
    }
    if (uBurnCrop == 1) {
        topDownUv = uCropBounds.xy + topDownUv * cropSpan;
    }
    outSensorUv = clamp(rotateScreenUv(topDownUv, uRotationDeg), 0.0, 0.9999);
    return true;
}

const mat3 AGX_MAT = mat3(
    0.842479062253094,  0.0423282422610123, 0.0423756549057051,
    0.0784335999999992, 0.878468636469772,  0.0784336,
    0.0792237451477643, 0.0791661274605434, 0.879142973793104
);

const mat3 AGX_MAT_INV = mat3(
    1.19687900512017,   -0.0528968517574562, -0.0529716355144438,
   -0.0980208811401368,  1.15190312990417,   -0.0980434501171241,
   -0.0990297440797205, -0.0989611768448433,  1.15107367264116
);

vec3 agxDefaultContrastApprox(vec3 x) {
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    vec3 x6 = x4 * x2;
    return -17.86 * x6 * x
           + 78.01 * x6
           - 126.7 * x4 * x
           + 92.06 * x4
           - 28.72 * x2 * x
           + 4.361 * x2
           - 0.1718 * x
           + 0.002857;
}

vec3 applyAgxSdr(vec3 linRec709) {
    const float MIN_EV = -12.47393;
    const float MAX_EV =  4.026069;
    vec3 v = AGX_MAT * max(linRec709, vec3(0.0));
    v = clamp(log2(max(v, vec3(1e-6))), MIN_EV, MAX_EV);
    v = (v - MIN_EV) / (MAX_EV - MIN_EV);
    v = agxDefaultContrastApprox(v);
    v = AGX_MAT_INV * v;
    return clamp(v, 0.0, 1.0);
}

const mat3 REC709_TO_REC2020 = mat3(
    0.6274039, 0.0690973, 0.0163914,
    0.3292830, 0.9195404, 0.0880133,
    0.0433131, 0.0113623, 0.8955953
);

const mat3 REC2020_TO_REC709 = mat3(
    1.6604910, -0.1245505, -0.0181507,
   -0.5876411,  1.1328999, -0.1005789,
   -0.0728499, -0.0083494,  1.1187296
);

float hlgInvOetfChannel(float ep) {
    const float A = 0.17883277;
    const float B = 0.28466892;
    const float C = 0.55991073;
    float c = clamp(ep, 0.0, 1.0);
    if (c <= 0.5) return (c * c) / 3.0;
    return (exp((c - C) / A) + B) / 12.0;
}

float encodeSrgbChannel(float l) {
    float c = clamp(l, 0.0, 1.0);
    return (c <= 0.0031308) ? (12.92 * c) : (1.055 * pow(max(c, 1e-6), 1.0 / 2.4) - 0.055);
}

float hlgOetfChannel(float E) {
    const float A = 0.17883277;
    const float B = 0.28466892;
    const float C = 0.55991073;
    float e = clamp(E, 0.0, 1.0);
    if (e <= (1.0 / 12.0)) {
        return sqrt(3.0 * e);
    }
    return A * log(12.0 * e - B) + C;
}

vec3 applyHlgHdr(vec3 linRec709) {
    vec3 lin2020 = max(REC709_TO_REC2020 * max(linRec709, vec3(0.0)), vec3(0.0));
    vec3 x = lin2020 * 0.265;
    vec3 e = x;
    if (max(x.r, max(x.g, x.b)) > 0.70) {
        vec3 shoulder = vec3(0.70) + vec3(0.30) * tanh(max(x - vec3(0.70), vec3(0.0)) / 0.30);
        e = mix(x, shoulder, step(vec3(0.70), x));
    }
    float y2020 = dot(e, vec3(0.2627, 0.6780, 0.0593));
    float hiDesat = smoothstep(0.55, 0.98, y2020) * 0.65;
    e = mix(e, vec3(y2020), hiDesat);
    return vec3(hlgOetfChannel(e.r), hlgOetfChannel(e.g), hlgOetfChannel(e.b));
}

vec3 appleRgbToHsv(vec3 rgb) {
    vec3 c = clamp(rgb, 0.0, 1.0);
    float maxC = max(c.r, max(c.g, c.b));
    float minC = min(c.r, min(c.g, c.b));
    float d = maxC - minC;
    float s = (maxC > 1e-6) ? (d / maxC) : 0.0;
    float h = 0.0;
    if (d > 1e-6) {
        if (maxC == c.r) {
            h = 60.0 * mod((c.g - c.b) / d, 6.0);
        } else if (maxC == c.g) {
            h = 60.0 * (((c.b - c.r) / d) + 2.0);
        } else {
            h = 60.0 * (((c.r - c.g) / d) + 4.0);
        }
        if (h < 0.0) h += 360.0;
    }
    return vec3(h, s, maxC);
}

vec3 appleHsvToRgb(vec3 hsv) {
    float h = mod(hsv.x + 360.0, 360.0);
    float s = clamp(hsv.y, 0.0, 1.0);
    float v = clamp(hsv.z, 0.0, 1.0);
    float c = v * s;
    float x = c * (1.0 - abs(mod(h / 60.0, 2.0) - 1.0));
    float m = v - c;
    vec3 rgb1;
    if (h < 60.0) rgb1 = vec3(c, x, 0.0);
    else if (h < 120.0) rgb1 = vec3(x, c, 0.0);
    else if (h < 180.0) rgb1 = vec3(0.0, c, x);
    else if (h < 240.0) rgb1 = vec3(0.0, x, c);
    else if (h < 300.0) rgb1 = vec3(x, 0.0, c);
    else rgb1 = vec3(c, 0.0, x);
    return clamp(rgb1 + vec3(m), 0.0, 1.0);
}

float appleAngDist(float a, float b) {
    float d = mod(abs(a - b), 360.0);
    return min(d, 360.0 - d);
}

float appleHueWeight(float h, float center, float halfWidth) {
    float t = clamp(appleAngDist(h, center) / halfWidth, 0.0, 1.0);
    return 0.5 + 0.5 * cos(3.14159265 * t);
}

vec3 applyMemoryColorSculpting(vec3 displayRgb) {
    vec3 hsv = appleRgbToHsv(displayRgb);
    float H = hsv.x;
    float S = hsv.y;
    float V = hsv.z;
    // Fast exact early-out: chromaGate is 0.0 in neutral greys, deep shadows, and clipped highlights.
    if (S <= 0.05 || V <= 0.06 || V >= 0.98) {
        return clamp(displayRgb, 0.0, 1.0);
    }
    float chromaGate = smoothstep(0.05, 0.18, S) *
        smoothstep(0.06, 0.18, V) *
        (1.0 - smoothstep(0.88, 0.98, V));
    float wSkin = appleHueWeight(H, 26.0, 18.0);
    float wFol = appleHueWeight(H, 95.0, 35.0);
    float wSky = appleHueWeight(H, 212.0, 32.0);
    float dH = wSkin * 1.5 + wFol * 9.0 + wSky * (-2.0);
    float dS = wSkin * (-0.04 * S) + wFol * (-0.12 * S) + wSky * (0.08 * S * (1.0 - S));
    float dV = wSkin * (0.02 * (1.0 - V)) + wFol * (-0.05 * V) + wSky * (-0.08 * V * smoothstep(0.40, 0.85, V));
    float hOut = mod(H + chromaGate * dH + 360.0, 360.0);
    float sOut = clamp(S + chromaGate * dS, 0.0, 1.0);
    float vOut = clamp(V + chromaGate * dV, 0.0, 1.0);
    vec3 rgb = appleHsvToRgb(vec3(hOut, sOut, vOut));
    return clamp(rgb, 0.0, 1.0);
}

// Creative "Punchy" display look separated from technical AgX/HLG transforms (0 texture fetches).
// Tunes black point toe, white point shoulder, and shadow-protected chroma when no custom LUT is active.
vec3 applyAppleLookPunch(vec3 rgb, bool isHlg) {
    vec3 base = clamp(rgb, 0.0, 1.0);
    float pivot = isHlg ? 0.14 : 0.18;
    float slope = isHlg ? 1.26 : 1.15;
    float gain = isHlg ? 1.10 : 1.06;
    float sat = isHlg ? 1.58 : 1.42;
    vec3 g = (base - vec3(pivot)) * slope + vec3(pivot);
    // Soft toe floor prevents crushing deep SDR shadow detail into flat black.
    g = max(g, base * (isHlg ? 0.72 : 0.65));
    if (max(g.r, max(g.g, g.b)) > 0.78) {
        vec3 sh = vec3(0.78) + vec3(0.22) * tanh(max(g - vec3(0.78), vec3(0.0)) / 0.22);
        g = mix(g, sh, step(vec3(0.78), g));
    }
    vec3 x = clamp(g * gain, 0.0, 1.0);
    vec3 lw = isHlg ? vec3(0.2627, 0.6780, 0.0593) : vec3(0.2126, 0.7152, 0.0722);
    float lum = dot(x, lw);
    float shGate = isHlg ? smoothstep(0.10, 0.24, lum) : smoothstep(0.15, 0.30, lum);
    float hiGate = 1.0 - smoothstep(0.84, 0.98, lum);
    float mx = max(x.r, max(x.g, x.b));
    float mn = min(x.r, min(x.g, x.b));
    float curS = (mx - mn) / max(mx, 1e-5);
    float effSat = 1.0 + (sat - 1.0) * shGate * hiGate * (1.15 - 0.35 * curS);
    return clamp(vec3(lum) + (x - vec3(lum)) * effSat, 0.0, 1.0);
}

vec4 finishMonitoringPass(vec3 linearRec709, float peakGrad, vec2 sensorUv) {
    vec3 adjustedLinear = max(vec3(0.0), linearRec709);
    vec3 graded;
    if (uAppleMode == 1) {
        adjustedLinear *= uAppleExpComp;
        float yLin = dot(adjustedLinear, vec3(0.2126, 0.7152, 0.0722));
        float logY = log2(max(yLin, 1e-4));
        float rawBlur = texture(uLtmBlurTex, clamp(sensorUv, 0.0, 1.0)).r;
        float logBase = (uLtmFloat == 1) ? rawBlur : mix(-14.0, 6.0, rawBlur);
        float logDetail = logY - logBase;
        // Balanced local tone mapping: gently open shadows without amplifying sensor noise floor.
        float ltmStrength = 0.42;
        float targetLogBase = mix(logBase, logBase * 0.62 + (-2.25) * 0.38, ltmStrength);
        float deltaLog = (targetLogBase + logDetail) - logY;
        float hiGuard = 1.0 - smoothstep(0.45, 1.25, yLin);
        float dampedDelta = (deltaLog > 0.0) ? (deltaLog * hiGuard) : deltaLog;
        float gain = clamp(exp2(dampedDelta), 0.70, 2.25);
        if (uAppleFaceValid == 1) {
            vec2 d = (sensorUv - uAppleFaceRect.xy) / max(uAppleFaceRect.zw, vec2(0.02));
            float wFace = exp(-0.5 * dot(d, d));
            float hiAtten = 1.0 - smoothstep(0.55, 0.78, yLin);
            float faceBoost = mix(1.0, uAppleFaceGain, wFace * hiAtten);
            gain = min(gain * faceBoost, 2.40);
        }
        vec3 ltmRgb = adjustedLinear * gain;
        // Shadow chroma roll-off: eliminates purple/magenta R/B noise floor in dark shadows while keeping midtones rich.
        float ltmLum = dot(ltmRgb, vec3(0.2126, 0.7152, 0.0722));
        float shadowDeMag = smoothstep(0.008, 0.065, ltmLum);
        ltmRgb = mix(vec3(ltmLum), ltmRgb, mix(0.25, 1.0, shadowDeMag));
        // Subtle SDR Standard midtone lift (AgX compresses midtones by design); leave custom LUTs & HLG anchored.
        if (uAppleHdrHlg == 0 && uAppleLutSize < 2) {
            ltmRgb *= 1.22;
            ltmLum *= 1.22;
        }
        // Luma-preserving vividness lift ONLY above shadows (kept off when a custom SDR LUT is active).
        float midSatTarget = (uAppleHdrHlg == 1) ? 1.12 : ((uAppleLutSize >= 2) ? 1.00 : 1.12);
        float midSat = mix(1.0, midSatTarget, shadowDeMag);
        ltmRgb = max(vec3(0.0), vec3(ltmLum) + (ltmRgb - vec3(ltmLum)) * midSat);
        vec3 staged = (uAppleHdrHlg == 1) ? applyHlgHdr(ltmRgb) : applyAgxSdr(ltmRgb);
        graded = applyMemoryColorSculpting(staged);
        if (uAppleHdrHlg == 0 && uAppleLutSize >= 2) {
            float fs = float(uAppleLutSize);
            vec3 uv = clamp(graded, 0.0, 1.0) * ((fs - 1.0) / fs) + vec3(0.5 / fs);
            graded = clamp(texture(uAppleLutTex, uv).rgb, 0.0, 1.0);
        } else {
            graded = applyAppleLookPunch(graded, uAppleHdrHlg == 1);
        }
    } else {
        if (abs(uColorShadow) > 0.0001) {
            float lum = dot(adjustedLinear, vec3(0.2126, 0.7152, 0.0722));
            float shadowMask = exp(-lum * 8.0);
            adjustedLinear = max(vec3(0.0), adjustedLinear + vec3(uColorShadow * 0.08 * shadowMask));
        }
        if (abs(uColorChroma - 1.0) > 0.0001) {
            float lum = dot(adjustedLinear, vec3(0.2126, 0.7152, 0.0722));
            adjustedLinear = max(vec3(0.0), vec3(lum) + (adjustedLinear - vec3(lum)) * uColorChroma);
        }
        vec3 targetLinear = uRec709ToTarget * adjustedLinear;
        graded = applyCurve(targetLinear);

        if (uLutEnabled == 1 && uLutSize >= 2) {
            vec3 span = max(vec3(1e-4), uLutDomainMax - uLutDomainMin);
            vec3 lutCoord = clamp((graded - uLutDomainMin) / span, 0.0, 1.0);
            float fSize = float(uLutSize);
            vec3 uvLut = lutCoord * ((fSize - 1.0) / fSize) + vec3(0.5 / fSize);
            graded = clamp(texture(uLutTex, uvLut).rgb, 0.0, 1.0);
            if (uMonitorRec709 == 1 && uCurveMode != 0) {
                graded = applyMonitorRec709(graded);
            }
        } else if (uMonitorRec709 == 1 && uCurveMode != 0) {
            graded = applyMonitorRec709(graded);
        }
    }

    if (uScopeMode == 1) {
        return vec4(graded, 1.0);
    }

    float ire = dot(graded, vec3(0.2126, 0.7152, 0.0722));
    vec3 displayRgb = graded;

    if (uFalseColour == 1) {
        displayRgb = mapFalseColour(ire);
    }

    if (uZebraThreshold > 0.0 && ire * 100.0 >= uZebraThreshold) {
        float stripe = mod(floor(gl_FragCoord.x + gl_FragCoord.y), 8.0);
        displayRgb = (stripe < 3.0) ? vec3(0.90) : vec3(0.07);
    }

    if (uPeakingLevel > 0) {
        float thresh = (uPeakingLevel == 2) ? 0.075 : 0.14;
        if (peakGrad > thresh) {
            displayRgb = mix(displayRgb, vec3(0.208, 0.816, 0.498), 0.90);
        }
    }

    return vec4(displayRgb, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;
precision highp sampler3D;
precision highp sampler2D;

in vec2 vUv;
out vec4 fragColor;

uniform usampler2D uRawTex;
uniform sampler2D uQuadTex;   // half-res RGBA16F: Bayer quads already unpacked + CFA-sorted
uniform int uQuadPrepass;     // 1 = this draw only builds uQuadTex
uniform int uUseQuadTex;      // 1 = demosaic by one bilinear fetch of uQuadTex
""" + SHARED_UNIFORMS_AND_MATH_GLSL + """

float readNormBayer(int x, int y) {
    int cx = clamp(x, 0, uImageSize.x - 1);
    int cy = clamp(y, 0, uImageSize.y - 1);
    uint rawVal = 0u;

    if (uPixelFormat == 0) {
        // MIPI RAW10: 4 pixels in 5 bytes
        int group = cx >> 2;
        int lane = cx & 3;
        int byteX = group * 5;
        uint hi = texelFetch(uRawTex, ivec2(byteX + lane, cy), 0).r;
        uint lsb = texelFetch(uRawTex, ivec2(byteX + 4, cy), 0).r;
        rawVal = (hi << 2u) | ((lsb >> uint(lane * 2)) & 3u);
    } else if (uPixelFormat == 1) {
        // MIPI RAW12: 2 pixels in 3 bytes
        int pair = cx >> 1;
        int lane = cx & 1;
        int byteX = pair * 3;
        uint hi = texelFetch(uRawTex, ivec2(byteX + lane, cy), 0).r;
        uint lsb = texelFetch(uRawTex, ivec2(byteX + 2, cy), 0).r;
        rawVal = (hi << 4u) | ((lsb >> uint(lane * 4)) & 15u);
    } else {
        // RAW16 little-endian: 1 pixel in 2 bytes
        int byteX = cx * 2;
        uint lo = texelFetch(uRawTex, ivec2(byteX, cy), 0).r;
        uint hi = texelFetch(uRawTex, ivec2(byteX + 1, cy), 0).r;
        rawVal = (hi << 8u) | lo;
    }

    int idx = (cy & 1) * 2 + (cx & 1);
    float bl = (idx == 0) ? uBlackLevel.x : (idx == 1) ? uBlackLevel.y : (idx == 2) ? uBlackLevel.z : uBlackLevel.w;
    float denom = max(1.0, uWhiteLevel - bl);
    return clamp((float(rawVal) - bl) / denom, 0.0, 1.0);
}

vec3 sampleQuad(int ex, int ey) {
    float p00 = readNormBayer(ex,     ey);
    float p10 = readNormBayer(ex + 1, ey);
    float p01 = readNormBayer(ex,     ey + 1);
    float p11 = readNormBayer(ex + 1, ey + 1);

    if (uCfaPattern == 0) {
        return vec3(p00, 0.5 * (p10 + p01), p11);
    } else if (uCfaPattern == 1) {
        return vec3(p10, 0.5 * (p00 + p11), p01);
    } else if (uCfaPattern == 2) {
        return vec3(p01, 0.5 * (p00 + p11), p10);
    }
    return vec3(p11, 0.5 * (p10 + p01), p00);
}

vec3 demosaicBilinear(vec2 pxCoord) {
    if (uUseQuadTex == 1) {
        // Same maths as the 4x sampleQuad() below (bilinear between quad centres), but 1 fetch instead of 32.
        return texture(uQuadTex, pxCoord / vec2(uImageSize)).rgb;
    }
    vec2 quadPos = pxCoord * 0.5 - vec2(0.5);
    vec2 base = floor(quadPos);
    vec2 f = clamp(quadPos - base, 0.0, 1.0);
    int ex = int(base.x) * 2;
    int ey = int(base.y) * 2;

    vec3 c00 = sampleQuad(ex,     ey);
    vec3 c10 = sampleQuad(ex + 2, ey);
    vec3 c01 = sampleQuad(ex,     ey + 2);
    vec3 c11 = sampleQuad(ex + 2, ey + 2);
    return mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
}

void main() {
    if (uQuadPrepass == 1) {
        ivec2 qc = ivec2(gl_FragCoord.xy);
        fragColor = vec4(sampleQuad(qc.x * 2, qc.y * 2), 1.0);
        return;
    }
    vec2 sensorUv;
    if (uLtmPass == 1) {
        sensorUv = clamp(vUv, 0.0, 0.9999);
    } else if (!computeSensorUv(sensorUv)) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    vec2 pxCoord = sensorUv * vec2(uImageSize);
    vec3 camRgb = demosaicBilinear(pxCoord);
    // Green clips first but red/blue get white-balance gain, so clipped highlights go magenta.
    // Where the sensor is nearly full, blend to neutral at the brightest channel.
    vec3 camWb = camRgb * uWbGains;
    float clipAmt = smoothstep(0.90, 0.99, max(camRgb.r, max(camRgb.g, camRgb.b)));
    camWb = mix(camWb, vec3(max(camWb.r, max(camWb.g, camWb.b))), clipAmt);
    vec3 linearRec709 = max(vec3(0.0), uCamToSrgb * camWb);
    if (uLtmPass == 1) {
        float y = dot(max(linearRec709 * uAppleExpComp, vec3(0.0)), vec3(0.2126, 0.7152, 0.0722));
        float logY = log2(max(y, 1e-4));
        fragColor = (uLtmFloat == 1)
            ? vec4(logY, 0.0, 0.0, 1.0)
            : vec4(clamp((logY + 14.0) / 20.0, 0.0, 1.0), 0.0, 0.0, 1.0);
        return;
    }

    float peakGrad = 0.0;
    if (uPeakingLevel > 0) {
        float cL, cR, cU, cD;
        if (uUseQuadTex == 1) {
            vec2 stepUv = 2.0 / vec2(uImageSize);
            const vec3 lumaW = vec3(0.299, 0.587, 0.114);
            cL = dot(texture(uQuadTex, sensorUv - vec2(stepUv.x, 0.0)).rgb, lumaW);
            cR = dot(texture(uQuadTex, sensorUv + vec2(stepUv.x, 0.0)).rgb, lumaW);
            cU = dot(texture(uQuadTex, sensorUv - vec2(0.0, stepUv.y)).rgb, lumaW);
            cD = dot(texture(uQuadTex, sensorUv + vec2(0.0, stepUv.y)).rgb, lumaW);
        } else {
            int ex = clamp(int(pxCoord.x) & ~1, 2, uImageSize.x - 4);
            int ey = clamp(int(pxCoord.y) & ~1, 2, uImageSize.y - 4);
            cL = dot(sampleQuad(ex - 2, ey), vec3(0.299, 0.587, 0.114));
            cR = dot(sampleQuad(ex + 2, ey), vec3(0.299, 0.587, 0.114));
            cU = dot(sampleQuad(ex, ey - 2), vec3(0.299, 0.587, 0.114));
            cD = dot(sampleQuad(ex, ey + 2), vec3(0.299, 0.587, 0.114));
        }
        peakGrad = abs(cR - cL) + abs(cD - cU);
    }

    fragColor = finishMonitoringPass(linearRec709, peakGrad, sensorUv);
}
"""

        private const val OES_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;
precision highp sampler3D;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uOesTex;
uniform mat4 uOesTexMatrix;
uniform vec3 uOesWbDelta;
""" + SHARED_UNIFORMS_AND_MATH_GLSL + """
vec2 mapOesUv(vec2 sensorUv) {
    float y = (uOesInvertY == 0) ? sensorUv.y : (1.0 - sensorUv.y);
    vec4 t = uOesTexMatrix * vec4(sensorUv.x, y, 0.0, 1.0);
    return clamp(t.xy, 0.0, 1.0);
}

// Calibrated BT.709 YCbCr skin-tone refinement matching iPhone's natural golden-peach I-line (~49.5 deg).
// Works consistently across Fitzpatrick I-VI (fair, olive, brown, deep dark) without washing out
// melanin-rich skin, over-saturating fair skin, or shifting non-skin colors (reds/yellows/sky/foliage).
vec3 appleSkinToneRefine(vec3 srgbIn, out float skinMaskOut) {
    skinMaskOut = 0.0;
    float y  =  0.2126 * srgbIn.r + 0.7152 * srgbIn.g + 0.0722 * srgbIn.b;
    float cb = -0.114572 * srgbIn.r - 0.385428 * srgbIn.g + 0.500000 * srgbIn.b;
    float cr =  0.500000 * srgbIn.r - 0.454153 * srgbIn.g - 0.045847 * srgbIn.b;
    float c = sqrt(cb * cb + cr * cr);
    if (c < 0.015 || y < 0.06 || y > 0.96 || cr <= 0.0 || cb >= 0.005) {
        return srgbIn;
    }
    float ang = atan(cr, -cb);
    float target = 0.86393798; // 49.5 deg in radians
    float diff = ang - target;
    // Asymmetric envelope catches Android/OnePlus pink-magenta casts (up to ~76 deg) & sickly green (~30 deg)
    // while isolating saturated reds (~84 deg) and yellows (~13 deg).
    float sigma = (diff > 0.0) ? 0.34906585 : 0.22689280; // 20 deg / 13 deg
    float wHue = exp(-0.5 * (diff / sigma) * (diff / sigma));
    float cMin = 0.018 + 0.015 * y;
    float wChroma = smoothstep(cMin, cMin + 0.025, c) * (1.0 - smoothstep(0.155, 0.215, c));
    float wLuma = smoothstep(0.06, 0.14, y) * (1.0 - smoothstep(0.90, 0.97, y));
    float m = wHue * wChroma * wLuma;
    skinMaskOut = m;
    if (m <= 0.001) {
        return srgbIn;
    }
    // Partial pull preserves individual cool/neutral/warm/olive undertones (never stamps orange).
    float shift = clamp(-diff * 0.55, -0.19198622, 0.17453293) * m; // -11 deg .. +10 deg
    float angOut = ang + shift;
    float darkW = 1.0 - smoothstep(0.22, 0.58, y);
    float lightW = smoothstep(0.66, 0.88, y);
    float cOut = c * (1.0 + m * (0.10 * darkW - 0.03 * lightW));
    float yOut = clamp(y + m * 0.014 * darkW, 0.0, 1.0);
    float cbOut = -cOut * cos(angOut);
    float crOut =  cOut * sin(angOut);
    return clamp(vec3(
        yOut + 1.5748 * crOut,
        yOut - 0.187324 * cbOut - 0.468124 * crOut,
        yOut + 1.8556 * cbOut
    ), 0.0, 1.0);
}

void main() {
    vec2 sensorUv;
    if (uLtmPass == 1) {
        sensorUv = clamp(vUv, 0.0, 0.9999);
    } else if (!computeSensorUv(sensorUv)) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    vec3 srgb = texture(uOesTex, mapOesUv(sensorUv)).rgb;
    vec3 linearRec709 = vec3(decodeRec709(srgb.r), decodeRec709(srgb.g), decodeRec709(srgb.b)) * uOesWbDelta;
    if (uLtmPass == 1) {
        float y = dot(max(linearRec709 * uAppleExpComp, vec3(0.0)), vec3(0.2126, 0.7152, 0.0722));
        float logY = log2(max(y, 1e-4));
        fragColor = (uLtmFloat == 1)
            ? vec4(logY, 0.0, 0.0, 1.0)
            : vec4(clamp((logY + 14.0) / 20.0, 0.0, 1.0), 0.0, 0.0, 1.0);
        return;
    }

    // Calibrated single-pass Apple-style ISP finishing for Quick Share (APPLE):
    // BT.709 YCbCr multi-tone skin refinement -> anchored black point -> subtle warm WB -> filmic
    // S-curve + soft highlight shoulder -> shadow/highlight-gated vibrance with accurate skin protection.
    if (uAppleMode == 1 && uScopeMode == 0 && uFalseColour == 0 && uZebraThreshold <= 0.0 && uPeakingLevel == 0) {
        vec3 baseRgb;
        bool isHlg = (uAppleHdrHlg == 1);
        float skinMask = 0.0;
        vec3 srgbWb = clamp(srgb * uOesWbDelta, 0.0, 1.0);
        if (isHlg) {
            // TODO(hlg10-stream): Currently unreachable unless a device truly advertises API 33+
            // DynamicRangeProfiles.HLG10 + non-OMX Codec2 HEVC Main10. Once real HLG10 camera
            // capture is wired via OutputConfiguration.setDynamicRangeProfile(HLG10), skip the
            // Rec.709 -> Rec.2020 -> hlgOetfChannel() conversion below to avoid double-encoding.
            vec3 skinSrgb = appleSkinToneRefine(srgbWb, skinMask);
            vec3 linSkin = vec3(decodeRec709(skinSrgb.r), decodeRec709(skinSrgb.g), decodeRec709(skinSrgb.b));
            vec3 lin2020 = max(REC709_TO_REC2020 * max(linSkin, vec3(0.0)), vec3(0.0));
            vec3 e = clamp(lin2020 * 0.56, 0.0, 1.0);
            baseRgb = vec3(hlgOetfChannel(e.r), hlgOetfChannel(e.g), hlgOetfChannel(e.b));
        } else {
            baseRgb = srgbWb;
        }

        if (!isHlg && uAppleLutSize >= 2) {
            float fs = float(uAppleLutSize);
            vec3 uv = baseRgb * ((fs - 1.0) / fs) + vec3(0.5 / fs);
            fragColor = vec4(clamp(texture(uAppleLutTex, uv).rgb, 0.0, 1.0), 1.0);
            return;
        }

        // 1. Anchored black point (clears milky HLG floor without crushing shadow texture)
        float bl = isHlg ? 0.035 : 0.012;
        vec3 x = clamp((baseRgb - vec3(bl)) / (1.0 - bl), 0.0, 1.0);
        // 2. Subtle warm neutral WB bias (flatters skin & avoids sterile cyan/green cast)
        x = clamp(x * (isHlg ? vec3(1.015, 1.00, 0.985) : vec3(1.012, 1.00, 0.990)), 0.0, 1.0);
        // 3. Filmic S-curve around pivot + soft toe + soft tanh highlight shoulder
        float piv = isHlg ? 0.44 : 0.46;
        float slope = isHlg ? 1.18 : 1.08;
        float toeKeep = isHlg ? 0.55 : 0.72;
        float shStart = isHlg ? 0.80 : 0.84;
        vec3 g = max((x - vec3(piv)) * slope + vec3(piv), x * toeKeep);
        if (max(g.r, max(g.g, g.b)) > shStart) {
            float span = 1.0 - shStart;
            vec3 roll = vec3(shStart) + vec3(span) * tanh(max(g - vec3(shStart), vec3(0.0)) / span);
            g = mix(g, roll, step(vec3(shStart), g));
        }
        x = clamp(g, 0.0, 1.0);
        // 4. Multi-tone skin refinement on final SDR display values (Fitzpatrick I-VI)
        if (!isHlg) {
            x = appleSkinToneRefine(x, skinMask);
        }
        // 5. Shadow/highlight-gated vibrance + accurate skin-tone protection (clean blacks, natural faces)
        vec3 lw = isHlg ? vec3(0.2627, 0.6780, 0.0593) : vec3(0.2126, 0.7152, 0.0722);
        float lum = dot(x, lw);
        float shGate = smoothstep(0.12, 0.28, lum);
        float hiGate = 1.0 - smoothstep(0.82, 0.98, lum);
        float skinProt = 1.0 - 0.55 * skinMask;
        float mx = max(x.r, max(x.g, x.b));
        float mn = min(x.r, min(x.g, x.b));
        float curS = (mx - mn) / max(mx, 1e-5);
        float satAmt = isHlg ? 0.30 : 0.10;
        float effSat = 1.0 + satAmt * shGate * hiGate * skinProt * (1.10 - 0.35 * curS);
        vec3 ispOut = clamp(vec3(lum) + (x - vec3(lum)) * effSat, 0.0, 1.0);
        // For SDR preview surfaces while recording HDR HLG, convert the EXACT final BT.2020 HLG frame
        // to display Rec.709 sRGB using ITU-R BT.2100 inverse HLG OETF + OOTF so preview matches playback.
        if (isHlg && uAppleHlgToSdrPreview == 1) {
            vec3 eScene = vec3(hlgInvOetfChannel(ispOut.r), hlgInvOetfChannel(ispOut.g), hlgInvOetfChannel(ispOut.b));
            vec3 lin709 = max(REC2020_TO_REC709 * eScene, vec3(0.0));
            vec3 dispLin = pow(max(lin709 / 0.56, vec3(0.0)), vec3(1.15));
            if (max(dispLin.r, max(dispLin.g, dispLin.b)) > 0.90) {
                vec3 hi = vec3(0.90) + vec3(0.10) * tanh(max(dispLin - vec3(0.90), vec3(0.0)) / 0.10);
                dispLin = mix(dispLin, hi, step(vec3(0.90), dispLin));
            }
            ispOut = vec3(encodeSrgbChannel(dispLin.r), encodeSrgbChannel(dispLin.g), encodeSrgbChannel(dispLin.b));
        }
        fragColor = vec4(ispOut, 1.0);
        return;
    }

    float peakGrad = 0.0;
    if (uPeakingLevel > 0) {
        vec2 stepUv = 2.0 / max(vec2(16.0), vec2(uImageSize));
        float cL = dot(texture(uOesTex, mapOesUv(sensorUv - vec2(stepUv.x, 0.0))).rgb, vec3(0.299, 0.587, 0.114));
        float cR = dot(texture(uOesTex, mapOesUv(sensorUv + vec2(stepUv.x, 0.0))).rgb, vec3(0.299, 0.587, 0.114));
        float cU = dot(texture(uOesTex, mapOesUv(sensorUv - vec2(0.0, stepUv.y))).rgb, vec3(0.299, 0.587, 0.114));
        float cD = dot(texture(uOesTex, mapOesUv(sensorUv + vec2(0.0, stepUv.y))).rgb, vec3(0.299, 0.587, 0.114));
        peakGrad = abs(cR - cL) + abs(cD - cU);
    }

    fragColor = finishMonitoringPass(linearRec709, peakGrad, sensorUv);
}
"""
        private const val LTM_BLUR_FRAGMENT_SHADER = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uBlurSrcTex;
uniform vec2 uBlurStep;
const float G5[5] = float[5](0.06136, 0.24477, 0.38774, 0.24477, 0.06136);
void main() {
    float acc = 0.0;
    for (int i = -2; i <= 2; i++) {
        acc += texture(uBlurSrcTex, clamp(vUv + float(i) * uBlurStep, 0.0, 1.0)).r * G5[i + 2];
    }
    fragColor = vec4(acc, 0.0, 0.0, 1.0);
}
"""
        /**
         * Decomposes SurfaceTexture.getTransformMatrix(m) into:
         * - oesInvertY (1 when standard bottom-up GL->top-down buffer flip is baked into m, 0 if identity/unflipped)
         * - remaining uvRotationDeg so (rotateScreenUv + oesTexMatrix) yields [effectiveRot] without
         *   double-rotating or inverting aspect ratio on Camera2 HALs that bake rotation into mTransform.
         */
        internal fun resolveOesRotationAndFlip(effectiveRot: Int, m: FloatArray): Pair<Int, Int> {
            if (m.size < 6) return effectiveRot to 1
            // Linear map with invertY = 1 (passes (x, 1-y)):
            // tx = m0*x - m4*y, ty = m1*x - m5*y
            var a = m[0]
            var b = -m[4]
            var c = m[1]
            var d = -m[5]
            var invertY = 1
            val det = a * d - b * c
            if (det < 0f) {
                // OES matrix lacked standard Y-flip (e.g. identity) or included mirror flip;
                // drop the pre-invert so determinant is positive and image stays upright.
                b = m[4]
                d = m[5]
                invertY = 0
            }
            val halRotDeg = if (kotlin.math.abs(a) >= kotlin.math.abs(c) && kotlin.math.abs(d) >= kotlin.math.abs(b)) {
                if (a >= 0f && d >= 0f) 0 else 180
            } else {
                if (b > 0f && c < 0f) 90 else 270
            }
            val uvRotDeg = ((effectiveRot - halRotDeg) % 360 + 360) % 360
            return uvRotDeg to invertY
        }

        internal fun compileProgramShared(vsSrc: String, fsSrc: String): Int {
            val vs = compileShaderShared(GLES30.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShaderShared(GLES30.GL_FRAGMENT_SHADER, fsSrc)
            if (vs == 0 || fs == 0) return 0
            val prog = GLES30.glCreateProgram()
            GLES30.glAttachShader(prog, vs)
            GLES30.glAttachShader(prog, fs)
            GLES30.glLinkProgram(prog)
            val status = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                ErebusLogger.e(TAG, "GL program link error: ${GLES30.glGetProgramInfoLog(prog)}")
                GLES30.glDeleteProgram(prog)
                return 0
            }
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
            return prog
        }

        private fun compileShaderShared(type: Int, src: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, src)
            GLES30.glCompileShader(id)
            val status = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                ErebusLogger.e(TAG, "GL shader compile error ($type): ${GLES30.glGetShaderInfoLog(id)}")
                GLES30.glDeleteShader(id)
                return 0
            }
            return id
        }
    }

    private class ProgramUniforms(prog: Int) {
        val uSourceTexLoc = GLES30.glGetUniformLocation(prog, if (GLES30.glGetUniformLocation(prog, "uRawTex") >= 0) "uRawTex" else "uOesTex")
        val uOesTexMatrixLoc = GLES30.glGetUniformLocation(prog, "uOesTexMatrix")
        val uOesWbDeltaLoc = GLES30.glGetUniformLocation(prog, "uOesWbDelta")
        val uLutTexLoc = GLES30.glGetUniformLocation(prog, "uLutTex")
        val uImageSizeLoc = GLES30.glGetUniformLocation(prog, "uImageSize")
        val uRowStrideLoc = GLES30.glGetUniformLocation(prog, "uRowStride")
        val uPixelFormatLoc = GLES30.glGetUniformLocation(prog, "uPixelFormat")
        val uCfaPatternLoc = GLES30.glGetUniformLocation(prog, "uCfaPattern")
        val uRotationDegLoc = GLES30.glGetUniformLocation(prog, "uRotationDeg")
        val uAspectRotationDegLoc = GLES30.glGetUniformLocation(prog, "uAspectRotationDeg")
        val uOesInvertYLoc = GLES30.glGetUniformLocation(prog, "uOesInvertY")
        val uMirrorXLoc = GLES30.glGetUniformLocation(prog, "uMirrorX")
        val uViewportAspectLoc = GLES30.glGetUniformLocation(prog, "uViewportAspect")
        val uScopeModeLoc = GLES30.glGetUniformLocation(prog, "uScopeMode")
        val uBlackLevelLoc = GLES30.glGetUniformLocation(prog, "uBlackLevel")
        val uWhiteLevelLoc = GLES30.glGetUniformLocation(prog, "uWhiteLevel")
        val uWbGainsLoc = GLES30.glGetUniformLocation(prog, "uWbGains")
        val uCamToSrgbLoc = GLES30.glGetUniformLocation(prog, "uCamToSrgb")
        val uRec709ToTargetLoc = GLES30.glGetUniformLocation(prog, "uRec709ToTarget")
        val uTargetToRec709Loc = GLES30.glGetUniformLocation(prog, "uTargetToRec709")
        val uCurveModeLoc = GLES30.glGetUniformLocation(prog, "uCurveMode")
        val uMonitorRec709Loc = GLES30.glGetUniformLocation(prog, "uMonitorRec709")
        val uLutEnabledLoc = GLES30.glGetUniformLocation(prog, "uLutEnabled")
        val uLutSizeLoc = GLES30.glGetUniformLocation(prog, "uLutSize")
        val uLutDomainMinLoc = GLES30.glGetUniformLocation(prog, "uLutDomainMin")
        val uLutDomainMaxLoc = GLES30.glGetUniformLocation(prog, "uLutDomainMax")
        val uFalseColourLoc = GLES30.glGetUniformLocation(prog, "uFalseColour")
        val uZebraThresholdLoc = GLES30.glGetUniformLocation(prog, "uZebraThreshold")
        val uPeakingLevelLoc = GLES30.glGetUniformLocation(prog, "uPeakingLevel")
        val uMagnifyScaleLoc = GLES30.glGetUniformLocation(prog, "uMagnifyScale")
        val uFocusPivotLoc = GLES30.glGetUniformLocation(prog, "uFocusPivot")
        val uBurnCropLoc = GLES30.glGetUniformLocation(prog, "uBurnCrop")
        val uCropBoundsLoc = GLES30.glGetUniformLocation(prog, "uCropBounds")
        val uColorChromaLoc = GLES30.glGetUniformLocation(prog, "uColorChroma")
        val uColorShadowLoc = GLES30.glGetUniformLocation(prog, "uColorShadow")
        val uLtmBlurTexLoc = GLES30.glGetUniformLocation(prog, "uLtmBlurTex")
        val uAppleModeLoc = GLES30.glGetUniformLocation(prog, "uAppleMode")
        val uAppleHdrHlgLoc = GLES30.glGetUniformLocation(prog, "uAppleHdrHlg")
        val uAppleHlgToSdrPreviewLoc = GLES30.glGetUniformLocation(prog, "uAppleHlgToSdrPreview")
        val uLtmPassLoc = GLES30.glGetUniformLocation(prog, "uLtmPass")
        val uLtmFloatLoc = GLES30.glGetUniformLocation(prog, "uLtmFloat")
        val uAppleExpCompLoc = GLES30.glGetUniformLocation(prog, "uAppleExpComp")
        val uAppleLutTexLoc = GLES30.glGetUniformLocation(prog, "uAppleLutTex")
        val uAppleLutSizeLoc = GLES30.glGetUniformLocation(prog, "uAppleLutSize")
        val uAppleFaceValidLoc = GLES30.glGetUniformLocation(prog, "uAppleFaceValid")
        val uAppleFaceRectLoc = GLES30.glGetUniformLocation(prog, "uAppleFaceRect")
        val uAppleFaceGainLoc = GLES30.glGetUniformLocation(prog, "uAppleFaceGain")
        val uQuadTexLoc = GLES30.glGetUniformLocation(prog, "uQuadTex")
        val uQuadPrepassLoc = GLES30.glGetUniformLocation(prog, "uQuadPrepass")
        val uUseQuadTexLoc = GLES30.glGetUniformLocation(prog, "uUseQuadTex")
    }

    private val configRef = AtomicReference(GlMonitoringConfig())
    private val pendingLutRef = AtomicReference<CubeLut3D?>(null)
    private val lutDirty = AtomicBoolean(false)
    private val pendingAppleLutRef = AtomicReference<CubeLut3D?>(null)
    private val appleLutDirty = AtomicBoolean(false)
    private val pendingEncoderSinkRef = AtomicReference<EncoderSurfaceSink?>(null)
    private val encoderDirty = AtomicBoolean(false)
    private val firstFrameNotified = AtomicBoolean(false)
    private val captureLookSample = AtomicBoolean(false)
    @Volatile
    var onFirstFrameListener: (() -> Unit)? = null
    @Volatile
    var onLookSampleListener: ((ByteArray, Int, Int) -> Unit)? = null
    private val lookSampleCopyBuf = ByteArray(SCOPE_WIDTH * SCOPE_HEIGHT * 4)
    private var activeEncoderSink: EncoderSurfaceSink? = null
    private var encoderEglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var encoderEglContextPrewarmed = false
    private var prewarmedEncoderCtx10: EGLContext = EGL14.EGL_NO_CONTEXT
    private var prewarmedPbufferSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prewarmedDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private val prewarmEncoderPending = AtomicBoolean(false)
    private val releasePrewarmPending = AtomicBoolean(false)
    @Volatile private var prewarmWant10Bit = false
    @Volatile private var firstEncoderDrawMarked = false
    @Volatile private var firstSensorFrameMarked = false
    @Volatile private var adpfSession: Any? = null
    @Volatile private var adpfTargetNs: Long = 33_333_333L

    fun requestPrewarmEncoderGl(want10Bit: Boolean) {
        if (!com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled) {
            requestReleasePrewarmedEncoderGl()
            return
        }
        prewarmWant10Bit = want10Bit
        prewarmEncoderPending.set(true)
    }

    fun requestReleasePrewarmedEncoderGl() {
        releasePrewarmPending.set(true)
    }

    fun attachAdpfSession(session: Any?, targetPeriodNs: Long) {
        adpfSession = session
        adpfTargetNs = targetPeriodNs.coerceAtLeast(8_000_000L)
    }
    private var firstEncoderSensorTsNs: Long = 0L
    private var lastEncoderPtsNs: Long = 0L
    private var encodedFrameCounter: Long = 0L
    private var ltmHasValidBlur: Boolean = false
    private var ltmFrameCounter: Int = 0
    private var quadTexId: Int = 0
    private var quadFboId: Int = 0
    private var quadW: Int = 0
    private var quadH: Int = 0
    private var quadHasFrame: Boolean = false
    private var quadFailed: Boolean = false
    private var quadActive: Boolean = false
    private var perfWindowStartNs: Long = 0L
    private var perfDrawCount: Long = 0L
    private var perfNewFrameCount: Long = 0L
    private var perfEncodedCount: Long = 0L
    private var perfDrawCpuNsSum: Long = 0L
    private var perfEncRenderSwapNsSum: Long = 0L

    @Volatile
    private var nativeCamera: NativeCamera? = null

    private var programId = 0
    private var rawUniforms: ProgramUniforms? = null
    private var oesProgramId = 0
    private var oesUniforms: ProgramUniforms? = null
    private var rawTexId = 0
    private var oesTexId = 0
    private var lutTexId = 0
    private var lutUploaded = false
    private var appleLutTexId = 0
    private var appleLutUploaded = false
    private var currentAppleLutSize = 0
    private var scopeFboId = 0
    private val scopePboIds = IntArray(2)
    private var scopePboIndex = 0
    private var scopePboPrimed = false
    private var scopeFrameCounter = 0
    private var scopeColorTexId = 0
    private var ltmBlurProgramId = 0
    private var ltmBlurSrcLoc = -1
    private var ltmBlurStepLoc = -1
    private var ltmLumaFboId = 0
    private var ltmBlurTempFboId = 0
    private var ltmBlurFboId = 0
    private var ltmLumaTexId = 0
    private var ltmBlurTempTexId = 0
    private var ltmBlurTexId = 0
    private var ltmUseFloatFbo = false
    private var quadVboId = 0

    private data class PendingOesRequest(
        val width: Int,
        val height: Int,
        val sensorOrientDeg: Int,
        val hwFps: Double,
        val targetFps: Double,
        val glView: GLSurfaceView,
        val onSurfaceReady: (SurfaceTexture) -> Unit
    )

    @Volatile
    private var externalOesActive = false
    @Volatile
    private var externalSurfaceTexture: SurfaceTexture? = null
    @Volatile
    private var pendingOesRequest: PendingOesRequest? = null
    private var externalOesWidth = 1920
    private var externalOesHeight = 1080
    private var externalOesSensorOrientDeg = 90
    private var externalOesHwFps = 120.0
    private var externalOesTargetFps = 60.0
    private var lastOesEncoderSrcTsNs = 0L
    private val oesTexMatrix = FloatArray(16) { idx -> if (idx % 5 == 0) 1f else 0f }

    private var rawTextureStride = 0
    private var rawTextureHeight = 0

    // Pre-allocated zero-allocation working buffers
    private var stagingBuffer: ByteBuffer = ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())
    private val scopeReadBuffer: ByteBuffer = ByteBuffer.allocateDirect(SCOPE_WIDTH * SCOPE_HEIGHT * 4).order(ByteOrder.nativeOrder())
    private val frameInts = IntArray(8)
    private val frameFloats = FloatArray(17)
    private val frameLongs = LongArray(3)
    @Volatile
    private var haveValidFrame = false
    private var lastFrameSequence = -1L

    private var viewportW = 1
    private var viewportH = 1

    private var currentLutSize = 0
    private var currentLutDomainMin = floatArrayOf(0f, 0f, 0f)
    private var currentLutDomainMax = floatArrayOf(1f, 1f, 1f)

    fun hasValidFrame(): Boolean = haveValidFrame

    fun setNativeCamera(camera: NativeCamera?) {
        nativeCamera = camera
        haveValidFrame = false
        lastFrameSequence = -1L
        firstFrameNotified.set(false)
    }

    private fun fulfillPendingOesRequestOnGlThread() {
        if (oesTexId == 0 || oesProgramId == 0) return
        val req = pendingOesRequest ?: return
        pendingOesRequest = null
        externalOesWidth = req.width
        externalOesHeight = req.height
        externalOesSensorOrientDeg = req.sensorOrientDeg
        externalOesHwFps = req.hwFps
        externalOesTargetFps = req.targetFps
        runCatching { externalSurfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { externalSurfaceTexture?.release() }
        val st = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(externalOesWidth, externalOesHeight)
            setOnFrameAvailableListener { req.glView.requestRender() }
        }
        externalSurfaceTexture = st
        externalOesActive = true
        frameInts[0] = externalOesWidth
        frameInts[1] = externalOesHeight
        frameInts[5] = externalOesSensorOrientDeg
        req.onSurfaceReady(st)
    }

    fun enableExternalOesSource(
        width: Int,
        height: Int,
        sensorOrientDeg: Int,
        hwFps: Double,
        targetFps: Double,
        glView: GLSurfaceView?,
        onSurfaceReady: (SurfaceTexture) -> Unit
    ) {
        externalOesWidth = width.coerceAtLeast(16)
        externalOesHeight = height.coerceAtLeast(16)
        externalOesSensorOrientDeg = sensorOrientDeg
        externalOesHwFps = hwFps.coerceAtLeast(30.0)
        externalOesTargetFps = targetFps.coerceAtLeast(24.0)
        lastOesEncoderSrcTsNs = 0L
        haveValidFrame = false
        firstFrameNotified.set(false)
        if (glView == null) return
        pendingOesRequest = PendingOesRequest(
            width = externalOesWidth,
            height = externalOesHeight,
            sensorOrientDeg = externalOesSensorOrientDeg,
            hwFps = externalOesHwFps,
            targetFps = externalOesTargetFps,
            glView = glView,
            onSurfaceReady = onSurfaceReady
        )
        glView.queueEvent {
            // If GL textures aren't created yet (cold launch before onSurfaceCreated),
            // keep pendingOesRequest so onSurfaceCreated() creates SurfaceTexture(realOesTexId)
            // instead of a broken SurfaceTexture(0).
            if (oesTexId != 0 && oesProgramId != 0) {
                fulfillPendingOesRequestOnGlThread()
            }
        }
        glView.requestRender()
    }

    fun disableExternalOesSource(glView: GLSurfaceView?) {
        pendingOesRequest = null
        externalOesActive = false
        lastOesEncoderSrcTsNs = 0L
        haveValidFrame = false
        firstFrameNotified.set(false)
        val old = externalSurfaceTexture
        externalSurfaceTexture = null
        if (glView != null) {
            glView.queueEvent {
                runCatching { old?.setOnFrameAvailableListener(null) }
                runCatching { old?.release() }
            }
        } else {
            runCatching { old?.release() }
        }
    }

    fun requestLookPreviewSample() {
        captureLookSample.set(true)
    }

    fun updateMonitoringConfig(config: GlMonitoringConfig) {
        configRef.set(config)
    }

    fun setCubeLut(lut: CubeLut3D?) {
        pendingLutRef.set(lut)
        lutDirty.set(true)
    }

    fun setAppleCubeLut(lut: CubeLut3D?) {
        if (pendingAppleLutRef.get() === lut && appleLutUploaded && ((lut?.size ?: 0) == currentAppleLutSize)) return
        pendingAppleLutRef.set(lut)
        appleLutDirty.set(true)
    }

    fun computeEffectiveRotationDeg(
        isFakeCamera: Boolean,
        displayRotationDeg: Int,
        isFrontCamera: Boolean = false
    ): Int {
        if (isFakeCamera) return 0
        val sensorRot = if (externalOesActive) externalOesSensorOrientDeg else frameInts[5]
        return if (isFrontCamera) {
            ((sensorRot + displayRotationDeg) % 360 + 360) % 360
        } else {
            ((sensorRot - displayRotationDeg) % 360 + 360) % 360
        }
    }

    fun attachEncoderSink(sink: EncoderSurfaceSink, glView: GLSurfaceView?) {
        pendingEncoderSinkRef.set(sink)
        encoderDirty.set(true)
        glView?.requestRender()
    }

    fun detachEncoderSink(glView: GLSurfaceView?) {
        pendingEncoderSinkRef.set(null)
        encoderDirty.set(true)
        if (glView == null) {
            return
        }
        val latch = CountDownLatch(1)
        glView.queueEvent {
            destroyEncoderEglSurface()
            activeEncoderSink = null
            encoderDirty.set(false)
            latch.countDown()
        }
        runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        com.erebus.raw.logging.StartupTrace.mark("gl.onSurfaceCreated")
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        programId = compileProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        rawUniforms = if (programId != 0) ProgramUniforms(programId) else null
        oesProgramId = compileProgram(VERTEX_SHADER, OES_FRAGMENT_SHADER)
        oesUniforms = if (oesProgramId != 0) ProgramUniforms(oesProgramId) else null
        ltmBlurProgramId = compileProgram(VERTEX_SHADER, LTM_BLUR_FRAGMENT_SHADER)
        if (ltmBlurProgramId != 0) {
            ltmBlurSrcLoc = GLES30.glGetUniformLocation(ltmBlurProgramId, "uBlurSrcTex")
            ltmBlurStepLoc = GLES30.glGetUniformLocation(ltmBlurProgramId, "uBlurStep")
        }
        com.erebus.raw.logging.StartupTrace.mark("gl.shadersLinked")
        initQuadVbo()
        initTexturesAndScopeFbo()
        // EGL context recreation creates unallocated 0x0 textures; force fresh glTexImage2D / LUT upload.
        rawTextureStride = 0
        rawTextureHeight = 0
        lutUploaded = false
        appleLutUploaded = false
        currentAppleLutSize = 0
        haveValidFrame = false
        ltmHasValidBlur = false
        ltmFrameCounter = 0
        quadTexId = 0
        quadFboId = 0
        quadW = 0
        quadH = 0
        quadHasFrame = false
        quadActive = false
        lastFrameSequence = -1L
        lastOesEncoderSrcTsNs = 0L
        firstFrameNotified.set(false)
        if (pendingLutRef.get() != null) {
            lutDirty.set(true)
        }
        if (pendingAppleLutRef.get() != null) {
            appleLutDirty.set(true)
        }
        if (pendingEncoderSinkRef.get() != null) {
            encoderDirty.set(true)
        }
        if (pendingOesRequest != null && oesTexId != 0 && oesProgramId != 0) {
            fulfillPendingOesRequestOnGlThread()
        } else if (externalOesActive && externalSurfaceTexture != null) {
            // Stale SurfaceTexture belonged to the destroyed EGL context; clear so nothing samples a dead id.
            runCatching { externalSurfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { externalSurfaceTexture?.release() }
            externalSurfaceTexture = null
            externalOesActive = false
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = width.coerceAtLeast(1)
        viewportH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewportW, viewportH)
    }

    override fun onDrawFrame(gl: GL10?) {
        val drawStartNs = System.nanoTime()
        val useOes = externalOesActive && oesProgramId != 0 && oesUniforms != null
        val activeProgram = if (useOes) oesProgramId else programId
        val activeUniforms = if (useOes) oesUniforms else rawUniforms
        if (activeProgram == 0 || activeUniforms == null) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        var newFrameArrived = false
        var frameTsNs = 0L
        if (useOes) {
            val st = externalSurfaceTexture
            if (st != null) {
                runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(oesTexMatrix)
                    frameTsNs = st.timestamp
                    frameInts[0] = externalOesWidth
                    frameInts[1] = externalOesHeight
                    frameInts[5] = externalOesSensorOrientDeg
                    haveValidFrame = true
                    newFrameArrived = true
                }
            }
        } else {
            val cam = nativeCamera
            if (cam != null) {
                var acquired = cam.acquireLatestRawFrame(stagingBuffer, frameInts, frameFloats, frameLongs, true)
                val neededBytes = frameInts[7]
                if (!acquired && neededBytes > stagingBuffer.capacity()) {
                    stagingBuffer = ByteBuffer.allocateDirect(neededBytes + 4096).order(ByteOrder.nativeOrder())
                    acquired = cam.acquireLatestRawFrame(stagingBuffer, frameInts, frameFloats, frameLongs, false)
                }
                if (acquired && frameLongs[2] != lastFrameSequence) {
                    lastFrameSequence = frameLongs[2]
                    frameTsNs = frameLongs[0]
                    uploadRawTexture()
                    haveValidFrame = true
                    newFrameArrived = true
                }
            }
        }

        if (lutDirty.getAndSet(false)) {
            uploadLutTexture(pendingLutRef.get())
        }
        if (appleLutDirty.getAndSet(false)) {
            uploadAppleLutTexture(pendingAppleLutRef.get())
        }
        if (encoderDirty.getAndSet(false)) {
            syncEncoderEglSurface(pendingEncoderSinkRef.get())
        }
        if (releasePrewarmPending.getAndSet(false)) {
            releasePrewarmedEncoderGlOnGlThread()
        }
        if (prewarmEncoderPending.getAndSet(false)) {
            prewarmEncoderGlOnGlThread(prewarmWant10Bit)
        }

        if (!haveValidFrame) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, viewportW, viewportH)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        val cfg = configRef.get()
        val effectiveRot = computeEffectiveRotationDeg(cfg.isFakeCamera, cfg.displayRotationDeg, cfg.isFrontCamera)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)

        // RAW fast path (APPLE only; change the condition to enable it for RAW video too):
        // unpack + CFA-sort the Bayer data ONCE per frame into a half-res RGBA16F texture, so every later pass
        // (LTM, screen, 4K encoder) does 1 bilinear fetch per pixel instead of 32 integer fetches.
        val wantQuad = !useOes && cfg.appleModeEnabled && haveValidFrame &&
            ensureQuadTarget(frameInts[0], frameInts[1])
        if (wantQuad && (newFrameArrived || !quadHasFrame)) {
            GLES30.glUseProgram(activeProgram)
            bindCommonUniforms(activeUniforms, cfg, effectiveRot, useOes)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
            GLES30.glUniform1i(activeUniforms.uSourceTexLoc, 0)
            GLES30.glUniform1i(activeUniforms.uUseQuadTexLoc, 0)
            GLES30.glUniform1i(activeUniforms.uQuadPrepassLoc, 1)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, quadFboId)
            GLES30.glViewport(0, 0, quadW, quadH)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glUniform1i(activeUniforms.uQuadPrepassLoc, 0)
            quadHasFrame = true
        }
        quadActive = wantQuad && quadHasFrame
        if (quadActive) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, quadTexId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        }

        // Stage A (1/16-res 240x135 GPU LTM): only needed for RAW APPLE mode (hardware ISP OES already tone-maps).
        val wantLtmRefresh = !useOes && cfg.appleModeEnabled && (!ltmHasValidBlur || (newFrameArrived && (activeEncoderSink == null || (ltmFrameCounter++ and 3) == 0)))
        if (!cfg.appleModeEnabled || useOes) {
            ltmHasValidBlur = false
        } else if (wantLtmRefresh &&
            ltmLumaFboId != 0 && ltmBlurTempFboId != 0 && ltmBlurFboId != 0 && ltmBlurProgramId != 0
        ) {
            GLES30.glUseProgram(activeProgram)
            bindCommonUniforms(activeUniforms, cfg, effectiveRot, useOes)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            if (useOes) {
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            } else {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
            }
            GLES30.glUniform1i(activeUniforms.uSourceTexLoc, 0)
            GLES30.glUniform1i(activeUniforms.uLtmPassLoc, 1)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ltmLumaFboId)
            GLES30.glViewport(0, 0, LTM_WIDTH, LTM_HEIGHT)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glUseProgram(ltmBlurProgramId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ltmLumaTexId)
            GLES30.glUniform1i(ltmBlurSrcLoc, 0)
            GLES30.glUniform2f(ltmBlurStepLoc, 2.0f / LTM_WIDTH.toFloat(), 0f)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ltmBlurTempFboId)
            GLES30.glViewport(0, 0, LTM_WIDTH, LTM_HEIGHT)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ltmBlurTempTexId)
            GLES30.glUniform1i(ltmBlurSrcLoc, 0)
            GLES30.glUniform2f(ltmBlurStepLoc, 0f, 2.0f / LTM_HEIGHT.toFloat())
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ltmBlurFboId)
            GLES30.glViewport(0, 0, LTM_WIDTH, LTM_HEIGHT)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            ltmHasValidBlur = true
        }

        // Execute the EXACT same APPLE shader output in preview and encoder (no preview-only HLG->SDR
        // OOTF transform) so what you see while recording matches the recorded video identically.
        GLES30.glUseProgram(activeProgram)
        bindCommonUniforms(activeUniforms, cfg, effectiveRot, useOes)
        if (activeUniforms.uMirrorXLoc >= 0) {
            GLES30.glUniform1i(activeUniforms.uMirrorXLoc, if (cfg.isFrontCamera) 1 else 0)
        }
        if (activeUniforms.uAppleHlgToSdrPreviewLoc >= 0) {
            GLES30.glUniform1i(activeUniforms.uAppleHlgToSdrPreviewLoc, 0)
        }
        GLES30.glUniform1i(activeUniforms.uLtmPassLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        if (useOes) {
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        } else {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        }
        GLES30.glUniform1i(activeUniforms.uSourceTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(activeUniforms.uLutTexLoc, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ltmBlurTexId)
        GLES30.glUniform1i(activeUniforms.uLtmBlurTexLoc, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, appleLutTexId)
        GLES30.glUniform1i(activeUniforms.uAppleLutTexLoc, 4)

        val burnActiveCrop = if (cfg.burnCropIntoExport && cfg.cropPreset != CropPreset.FULL) 1 else 0

        // Pass 1: Scope FBO downsample (clean graded signal without zoom/overlays; crops with active sensor crop)
        val wantLookSample = captureLookSample.getAndSet(false)
        val wantScopes = cfg.histogramEnabled || cfg.waveformEnabled
        val runScopeThisFrame = wantLookSample || (wantScopes && (scopeFrameCounter++ % 3 == 0))
        if (runScopeThisFrame) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, scopeFboId)
            GLES30.glViewport(0, 0, SCOPE_WIDTH, SCOPE_HEIGHT)
            GLES30.glUniform1i(activeUniforms.uScopeModeLoc, 1)
            GLES30.glUniform1i(activeUniforms.uBurnCropLoc, burnActiveCrop)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
            if (wantLookSample) {
                // Keep rare one-shot look sample readback synchronous for immediate exact data.
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                scopeReadBuffer.rewind()
                GLES30.glReadPixels(0, 0, SCOPE_WIDTH, SCOPE_HEIGHT, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, scopeReadBuffer)
                if (wantScopes) {
                    scopeCallback(scopeReadBuffer, SCOPE_WIDTH, SCOPE_HEIGHT)
                }
                scopeReadBuffer.rewind()
                scopeReadBuffer.get(lookSampleCopyBuf, 0, lookSampleCopyBuf.size)
                scopeReadBuffer.rewind()
                onLookSampleListener?.invoke(lookSampleCopyBuf, SCOPE_WIDTH, SCOPE_HEIGHT)
            } else if (scopePboIds[0] != 0 && scopePboIds[1] != 0) {
                // Non-blocking ping-pong PBO readback (1-sample latency avoids GPU pipeline stalls).
                val writeIdx = scopePboIndex
                val readIdx = 1 - writeIdx
                val byteCount = SCOPE_WIDTH * SCOPE_HEIGHT * 4
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, scopePboIds[writeIdx])
                GLES30.glReadPixels(0, 0, SCOPE_WIDTH, SCOPE_HEIGHT, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
                if (scopePboPrimed) {
                    GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, scopePboIds[readIdx])
                    val mapped = GLES30.glMapBufferRange(
                        GLES30.GL_PIXEL_PACK_BUFFER, 0, byteCount, GLES30.GL_MAP_READ_BIT
                    ) as? ByteBuffer
                    if (mapped != null) {
                        scopeReadBuffer.rewind()
                        mapped.rewind()
                        scopeReadBuffer.put(mapped)
                        scopeReadBuffer.rewind()
                        GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                        scopeCallback(scopeReadBuffer, SCOPE_WIDTH, SCOPE_HEIGHT)
                    }
                }
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                scopePboIndex = readIdx
                scopePboPrimed = true
            }
        }

        // Pass 2: Full display screen render with guides/zebras/peaking/false colour/zoom and WYSIWYG crop
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewportW, viewportH)
        // Skip glClear on opaque full-screen quad draw to save TBDR memory bandwidth on mobile GPUs.
        GLES30.glUniform1i(activeUniforms.uScopeModeLoc, 0)
        GLES30.glUniform1i(activeUniforms.uBurnCropLoc, burnActiveCrop)
        GLES30.glUniform1f(activeUniforms.uViewportAspectLoc, viewportW.toFloat() / viewportH.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        if (!firstFrameNotified.getAndSet(true)) {
            onFirstFrameListener?.invoke()
        }

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        if (newFrameArrived) {
            var shouldEncode = true
            val sink = activeEncoderSink
            // Only apply min-gap subsampling when downsampling a higher-rate HFR stream (e.g. 60/120 -> 24/30).
            // On 1:1 streams (e.g. 30 fps ISP -> 30 fps encode), never drop jittered sensor frames into 66ms gaps.
            if (useOes && sink != null && frameTsNs > 0L && externalOesHwFps > sink.targetFps + 5.0) {
                val minGapNs = (0.85 * 1_000_000_000.0 / sink.targetFps.coerceAtLeast(1.0)).toLong()
                if (lastOesEncoderSrcTsNs != 0L && (frameTsNs - lastOesEncoderSrcTsNs) < minGapNs) {
                    shouldEncode = false
                } else {
                    lastOesEncoderSrcTsNs = frameTsNs
                }
            }
            if (shouldEncode) {
                renderActiveEncoderFrameIfReady(cfg, effectiveRot, frameTsNs, useOes)
            }
        }

        val drawCpuNs = (System.nanoTime() - drawStartNs).coerceAtLeast(0L)
        com.erebus.raw.logging.CaptureTrace.countDraw(drawCpuNs)
        if (newFrameArrived) {
            com.erebus.raw.logging.CaptureTrace.countSensorFrame()
            if (activeEncoderSink != null && !firstSensorFrameMarked) {
                firstSensorFrameMarked = true
                com.erebus.raw.logging.CaptureTrace.mark("camera.firstSensorFrameAfterTap")
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val s = adpfSession
            if (s is android.os.PerformanceHintManager.Session && com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled) {
                runCatching { s.reportActualWorkDuration(drawCpuNs.coerceAtLeast(100_000L)) }
            }
        }

        if (cfg.appleModeEnabled || activeEncoderSink != null) {
            val nowNs = System.nanoTime()
            if (perfWindowStartNs == 0L) perfWindowStartNs = nowNs
            perfDrawCount++
            if (newFrameArrived) perfNewFrameCount++
            perfDrawCpuNsSum += drawCpuNs
            val elapsedNs = nowNs - perfWindowStartNs
            if (elapsedNs >= 2_000_000_000L) {
                val sec = elapsedNs / 1e9
                val drawsS = perfDrawCount / sec
                val newS = perfNewFrameCount / sec
                val encS = perfEncodedCount / sec
                val avgDrawMs = if (perfDrawCount > 0L) (perfDrawCpuNsSum / perfDrawCount) / 1e6 else 0.0
                val avgEncMs = if (perfEncodedCount > 0L) (perfEncRenderSwapNsSum / perfEncodedCount) / 1e6 else 0.0
                ErebusLogger.i(
                    TAG,
                    String.format(
                        java.util.Locale.US,
                        "APPLE perf: draws/s=%.1f, newFrames/s=%.1f, encoded/s=%.1f, avgDrawCpuMs=%.2f, avgEncRenderSwapMs=%.2f",
                        drawsS, newS, encS, avgDrawMs, avgEncMs
                    )
                )
                perfWindowStartNs = nowNs
                perfDrawCount = 0L
                perfNewFrameCount = 0L
                perfEncodedCount = 0L
                perfDrawCpuNsSum = 0L
                perfEncRenderSwapNsSum = 0L
            }
        } else if (perfWindowStartNs != 0L) {
            perfWindowStartNs = 0L
            perfDrawCount = 0L
            perfNewFrameCount = 0L
            perfEncodedCount = 0L
            perfDrawCpuNsSum = 0L
            perfEncRenderSwapNsSum = 0L
        }
    }

    private fun queryCurrentEgl14Config(display: EGLDisplay, ctx: EGLContext): Egl14Config? {
        val configId = IntArray(1)
        if (!EGL14.eglQueryContext(display, ctx, EGL14.EGL_CONFIG_ID, configId, 0)) return null
        val num = IntArray(1)
        val configs = arrayOfNulls<Egl14Config>(1)
        val attrs = intArrayOf(EGL14.EGL_CONFIG_ID, configId[0], EGL14.EGL_NONE)
        return if (EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            configs[0]
        } else null
    }

    private fun choose10BitEgl14Config(display: EGLDisplay): Egl14Config? {
        val attempts = arrayOf(
            intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            ),
            intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            ),
            intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
        )
        val num = IntArray(1)
        val configs = arrayOfNulls<Egl14Config>(1)
        for (attrs in attempts) {
            if (EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0) && num[0] > 0 && configs[0] != null) {
                return configs[0]
            }
        }
        return null
    }

    private fun prewarmEncoderGlOnGlThread(want10Bit: Boolean) {
        if (!com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled) return
        if (prewarmedEncoderCtx10 !== EGL14.EGL_NO_CONTEXT && prewarmedPbufferSurf !== EGL14.EGL_NO_SURFACE) return
        val display = EGL14.eglGetCurrentDisplay()
        val mainCtx = EGL14.eglGetCurrentContext()
        if (display == EGL14.EGL_NO_DISPLAY || mainCtx == EGL14.EGL_NO_CONTEXT) return
        val cfg = if (want10Bit) choose10BitEgl14Config(display) else queryCurrentEgl14Config(display, mainCtx)
        if (cfg == null) return
        val origDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val origRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, cfg, mainCtx, ctxAttribs, 0) ?: return
        if (ctx === EGL14.EGL_NO_CONTEXT) return
        val pbAttrs = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
        val pb = EGL14.eglCreatePbufferSurface(display, cfg, pbAttrs, 0)
        if (pb == null || pb == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, ctx)
            return
        }
        try {
            if (EGL14.eglMakeCurrent(display, pb, pb, ctx) && programId != 0) {
                GLES30.glViewport(0, 0, 16, 16)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                GLES30.glUseProgram(programId)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVboId)
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glDisableVertexAttribArray(0)
                GLES30.glDisableVertexAttribArray(1)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
                GLES30.glFinish()
            }
            prewarmedDisplay = display
            prewarmedEncoderCtx10 = ctx
            prewarmedPbufferSurf = pb
            ErebusLogger.i(TAG, "Pre-warmed encoder EGL context + dummy draw (10bit=$want10Bit)")
        } catch (t: Throwable) {
            ErebusLogger.w(TAG, "Encoder GL prewarm failed: ${t.message}")
            runCatching { EGL14.eglDestroySurface(display, pb) }
            runCatching { EGL14.eglDestroyContext(display, ctx) }
        } finally {
            EGL14.eglMakeCurrent(display, origDraw, origRead, mainCtx)
        }
    }

    private fun releasePrewarmedEncoderGlOnGlThread() {
        val d = prewarmedDisplay
        if (prewarmedPbufferSurf !== EGL14.EGL_NO_SURFACE && d != EGL14.EGL_NO_DISPLAY) {
            runCatching { EGL14.eglDestroySurface(d, prewarmedPbufferSurf) }
        }
        if (prewarmedEncoderCtx10 !== EGL14.EGL_NO_CONTEXT && d != EGL14.EGL_NO_DISPLAY &&
            prewarmedEncoderCtx10 !== encoderEglContext
        ) {
            runCatching { EGL14.eglDestroyContext(d, prewarmedEncoderCtx10) }
        }
        prewarmedPbufferSurf = EGL14.EGL_NO_SURFACE
        prewarmedEncoderCtx10 = EGL14.EGL_NO_CONTEXT
        prewarmedDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun destroyEncoderEglSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && encoderEglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(encoderEglDisplay, encoderEglSurface)
        }
        if (!encoderEglContextPrewarmed && encoderEglContext !== EGL14.EGL_NO_CONTEXT && encoderEglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroyContext(encoderEglDisplay, encoderEglContext)
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE
        encoderEglContext = EGL14.EGL_NO_CONTEXT
        encoderEglContextPrewarmed = false
        encoderEglDisplay = EGL14.EGL_NO_DISPLAY
        firstEncoderSensorTsNs = 0L
        lastEncoderPtsNs = 0L
        encodedFrameCounter = 0L
    }

    private fun syncEncoderEglSurface(sink: EncoderSurfaceSink?) {
        destroyEncoderEglSurface()
        activeEncoderSink = sink
        if (sink == null) return
        val display = EGL14.eglGetCurrentDisplay()
        val ctx = EGL14.eglGetCurrentContext()
        if (display == EGL14.EGL_NO_DISPLAY || ctx == EGL14.EGL_NO_CONTEXT) {
            val msg = "Cannot create encoder EGLSurface: no current EGL context"
            ErebusLogger.e(TAG, msg)
            activeEncoderSink = null
            sink.onSurfaceSetupFailed?.invoke(msg)
            return
        }
        var chosenBitDepth = 8
        var cfg: Egl14Config? = null
        var sharedCtx10 = EGL14.EGL_NO_CONTEXT
        // Legacy Android OMX.* video encoders (across Qualcomm, Exynos, MediaTek, etc.) commonly
        // reject HAL_PIXEL_FORMAT_RGBA_1010102 (0x2B) with "Color format is not recognized" / ETBProxy failure.
        // Feed RGBA_8888 into the Main10 encoder on legacy OMX.* while keeping true 10-bit EGLSurface on Codec2 (c2.*).
        val isLegacyOmx = sink.codecName?.startsWith("OMX.", ignoreCase = true) == true
        var reusedPrewarm = false
        if (sink.bitDepth >= 10 && !isLegacyOmx) {
            val cfg10 = choose10BitEgl14Config(display)
            if (cfg10 == null) {
                val msg = "No 10-bit EGLConfig available for HDR encoder surface"
                ErebusLogger.e(TAG, msg)
                activeEncoderSink = null
                sink.onSurfaceSetupFailed?.invoke(msg)
                return
            }
            val createdCtx = if (com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled &&
                prewarmedEncoderCtx10 !== EGL14.EGL_NO_CONTEXT &&
                prewarmedDisplay == display
            ) {
                reusedPrewarm = true
                prewarmedEncoderCtx10
            } else {
                val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
                EGL14.eglCreateContext(display, cfg10, ctx, ctxAttribs, 0)
            }
            if (createdCtx == null || createdCtx === EGL14.EGL_NO_CONTEXT) {
                val msg = "10-bit EGLContext creation failed err=0x${Integer.toHexString(EGL14.eglGetError())}"
                ErebusLogger.e(TAG, msg)
                activeEncoderSink = null
                sink.onSurfaceSetupFailed?.invoke(msg)
                return
            }
            cfg = cfg10
            sharedCtx10 = createdCtx
            chosenBitDepth = 10
        } else {
            cfg = queryCurrentEgl14Config(display, ctx)
            if (cfg == null) {
                val msg = "Cannot find matching EGLConfig for encoder surface"
                ErebusLogger.e(TAG, msg)
                activeEncoderSink = null
                sink.onSurfaceSetupFailed?.invoke(msg)
                return
            }
        }
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurf = EGL14.eglCreateWindowSurface(display, cfg, sink.surface, surfaceAttribs, 0)
        if (eglSurf == null || eglSurf == EGL14.EGL_NO_SURFACE) {
            if (sharedCtx10 !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, sharedCtx10)
            val msg = "eglCreateWindowSurface failed err=0x${Integer.toHexString(EGL14.eglGetError())}"
            ErebusLogger.e(TAG, msg)
            activeEncoderSink = null
            sink.onSurfaceSetupFailed?.invoke(msg)
            return
        }
        encoderEglDisplay = display
        encoderEglSurface = eglSurf
        encoderEglContext = sharedCtx10
        encoderEglContextPrewarmed = reusedPrewarm
        firstEncoderSensorTsNs = 0L
        lastEncoderPtsNs = 0L
        encodedFrameCounter = 0L
        firstEncoderDrawMarked = false
        firstSensorFrameMarked = false
        perfWindowStartNs = 0L
        perfDrawCount = 0L
        perfNewFrameCount = 0L
        perfEncodedCount = 0L
        perfDrawCpuNsSum = 0L
        perfEncRenderSwapNsSum = 0L
        com.erebus.raw.logging.CaptureTrace.resetCounters()
        com.erebus.raw.logging.CaptureTrace.mark("egl.surfaceReady")
        ErebusLogger.i(TAG, "Encoder EGLSurface ready (${sink.width}x${sink.height} reqBits=${sink.bitDepth} eglBits=$chosenBitDepth prewarmed=$reusedPrewarm codec=${sink.codecName ?: "unknown"})")
    }

    private fun renderActiveEncoderFrameIfReady(cfg: GlMonitoringConfig, effectiveRot: Int, sensorTsNs: Long, useOes: Boolean) {
        val sink = activeEncoderSink ?: return
        val surf = encoderEglSurface
        val display = encoderEglDisplay
        if (surf == EGL14.EGL_NO_SURFACE || display == EGL14.EGL_NO_DISPLAY) return
        val encProgram = if (useOes) oesProgramId else programId
        val encUniforms = (if (useOes) oesUniforms else rawUniforms) ?: return
        if (encProgram == 0) return

        val origDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val origRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val origCtx = EGL14.eglGetCurrentContext()
        val targetCtx = if (encoderEglContext !== EGL14.EGL_NO_CONTEXT) encoderEglContext else origCtx
        val tEncStartNs = System.nanoTime()
        if (!EGL14.eglMakeCurrent(display, surf, surf, targetCtx)) {
            ErebusLogger.w(TAG, "eglMakeCurrent(encoder) failed err=0x${Integer.toHexString(EGL14.eglGetError())}")
            return
        }

        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, sink.width, sink.height)
            // Skip glClear on opaque full-screen quad draw to save TBDR memory bandwidth on mobile GPUs.

            GLES30.glUseProgram(encProgram)
            val encodeCfg = cfg.copy(
                monitorAsRec709 = if (cfg.bakeLutInEncoder) cfg.monitorAsRec709 else false,
                lutEnabled = if (cfg.bakeLutInEncoder) cfg.lutEnabled else false,
                falseColourEnabled = false,
                zebraThresholdPct = 0,
                focusPeakingLevel = 0,
                histogramEnabled = false,
                waveformEnabled = false,
                magnifyEnabled = false
            )
            bindCommonUniforms(encUniforms, encodeCfg, effectiveRot, useOes)
            if (encUniforms.uAppleHlgToSdrPreviewLoc >= 0) {
                GLES30.glUniform1i(encUniforms.uAppleHlgToSdrPreviewLoc, 0)
            }
            GLES30.glUniform1i(encUniforms.uLtmPassLoc, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            if (useOes) {
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            } else {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
            }
            GLES30.glUniform1i(encUniforms.uSourceTexLoc, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ltmBlurTexId)
            GLES30.glUniform1i(encUniforms.uLtmBlurTexLoc, 2)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, quadTexId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, appleLutTexId)
            GLES30.glUniform1i(encUniforms.uAppleLutTexLoc, 4)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glUniform1i(encUniforms.uScopeModeLoc, 0)
            val burnEncoderCrop = cfg.burnCropIntoExport && cfg.cropPreset != CropPreset.FULL
            GLES30.glUniform1i(encUniforms.uBurnCropLoc, if (burnEncoderCrop) 1 else 0)
            GLES30.glUniform1f(encUniforms.uViewportAspectLoc, sink.width.toFloat() / sink.height.coerceAtLeast(1).toFloat())

            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVboId)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(0)
            GLES30.glDisableVertexAttribArray(1)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            val safeTs = if (sensorTsNs > 0L) sensorTsNs else System.nanoTime()
            if (firstEncoderSensorTsNs == 0L) {
                firstEncoderSensorTsNs = safeTs
            }
            val periodNs = (1_000_000_000.0 / sink.targetFps.coerceAtLeast(1.0)).toLong()
            val relNs = (safeTs - firstEncoderSensorTsNs).coerceAtLeast(encodedFrameCounter * periodNs)
            val ptsNs = (sink.startMonoNs + relNs).coerceAtLeast(lastEncoderPtsNs + 1_000_000L)
            lastEncoderPtsNs = ptsNs

            EGLExt.eglPresentationTimeANDROID(display, surf, ptsNs)
            EGL14.eglSwapBuffers(display, surf)

            encodedFrameCounter += 1L
            perfEncodedCount += 1L
            val encSwapNs = (System.nanoTime() - tEncStartNs).coerceAtLeast(0L)
            perfEncRenderSwapNsSum += encSwapNs
            if (!firstEncoderDrawMarked) {
                firstEncoderDrawMarked = true
                com.erebus.raw.logging.CaptureTrace.mark("gl.firstEncoderDraw")
            }
            com.erebus.raw.logging.CaptureTrace.countEncodedFrame(encSwapNs)
            sink.onFrameEncoded(encodedFrameCounter)
        } finally {
            EGL14.eglMakeCurrent(display, origDraw, origRead, origCtx)
        }
    }

    /** Creates / resizes the half-res RGBA16F target used by the RAW quad pre-pass. False = use the old slow path. */
    private fun ensureQuadTarget(imgW: Int, imgH: Int): Boolean {
        if (quadFailed) return false
        val qw = imgW / 2
        val qh = imgH / 2
        if (qw < 16 || qh < 16) return false
        if (quadTexId != 0 && quadFboId != 0 && qw == quadW && qh == quadH) return true
        val ids = IntArray(1)
        if (quadTexId == 0) {
            GLES30.glGenTextures(1, ids, 0)
            quadTexId = ids[0]
        }
        if (quadFboId == 0) {
            GLES30.glGenFramebuffers(1, ids, 0)
            quadFboId = ids[0]
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, quadTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, qw, qh, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, quadFboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, quadTexId, 0)
        val ok = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        if (!ok) {
            quadFailed = true
            ErebusLogger.w(TAG, "RGBA16F quad target not renderable; RAW quad pre-pass disabled (old demosaic path)")
            return false
        }
        quadW = qw
        quadH = qh
        quadHasFrame = false
        ErebusLogger.i(TAG, "RAW quad pre-pass target ${qw}x${qh} RGBA16F ready")
        return true
    }

    private fun uploadRawTexture() {
        val w = frameInts[0]
        val h = frameInts[1]
        val stride = frameInts[2]
        val validBytes = frameInts[7]
        if (w <= 0 || h <= 0 || stride <= 0 || validBytes < stride * h) return

        stagingBuffer.position(0)
        stagingBuffer.limit(stride * h)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        if (stride != rawTextureStride || h != rawTextureHeight) {
            rawTextureStride = stride
            rawTextureHeight = h
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8UI,
                stride, h, 0,
                GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_BYTE, stagingBuffer
            )
        } else {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, 0,
                stride, h,
                GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_BYTE, stagingBuffer
            )
        }
    }

    private fun uploadAppleLutTexture(lut: CubeLut3D?) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, appleLutTexId)
        if (lut == null || lut.size < 2) {
            appleLutUploaded = false
            currentAppleLutSize = 0
            return
        }
        val halves = lut.toRgb16FBuffer()
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_HALF_FLOAT, halves
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        currentAppleLutSize = lut.size
        appleLutUploaded = true
    }

    private fun uploadLutTexture(lut: CubeLut3D?) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        if (lut == null) {
            lutUploaded = false
        appleLutUploaded = false
        currentAppleLutSize = 0
            currentLutSize = 0
            return
        }
        val halves = lut.toRgb16FBuffer()
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_HALF_FLOAT, halves
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        currentLutSize = lut.size
        currentLutDomainMin = lut.domainMin.copyOf()
        currentLutDomainMax = lut.domainMax.copyOf()
        lutUploaded = true
    }

    private fun bindCommonUniforms(u: ProgramUniforms, cfg: GlMonitoringConfig, effectiveRot: Int, useOes: Boolean) {
        GLES30.glUniform2i(u.uImageSizeLoc, frameInts[0], frameInts[1])
        GLES30.glUniform1i(u.uRowStrideLoc, frameInts[2])
        GLES30.glUniform1i(u.uPixelFormatLoc, frameInts[3])
        GLES30.glUniform1i(u.uCfaPatternLoc, frameInts[4])
        val (uvRotDeg, oesInvertY) = if (useOes) {
            resolveOesRotationAndFlip(effectiveRot, oesTexMatrix)
        } else {
            effectiveRot to 1
        }
        GLES30.glUniform1i(u.uRotationDegLoc, uvRotDeg)
        if (u.uAspectRotationDegLoc >= 0) GLES30.glUniform1i(u.uAspectRotationDegLoc, effectiveRot)
        if (u.uOesInvertYLoc >= 0) GLES30.glUniform1i(u.uOesInvertYLoc, oesInvertY)
        if (u.uMirrorXLoc >= 0) GLES30.glUniform1i(u.uMirrorXLoc, 0)

        GLES30.glUniform4f(u.uBlackLevelLoc, frameFloats[0], frameFloats[1], frameFloats[2], frameFloats[3])
        GLES30.glUniform1f(u.uWhiteLevelLoc, frameFloats[4])

        val wbR = if (cfg.manualWb) cfg.manualWbGains[0] else (frameFloats[6] / frameFloats[5].coerceAtLeast(1e-4f))
        val wbG = if (cfg.manualWb) cfg.manualWbGains[1] else 1.0f
        val wbB = if (cfg.manualWb) cfg.manualWbGains[2] else (frameFloats[6] / frameFloats[7].coerceAtLeast(1e-4f))
        GLES30.glUniform3f(u.uWbGainsLoc, wbR, wbG, wbB)

        if (useOes) {
            if (u.uOesTexMatrixLoc >= 0) GLES30.glUniformMatrix4fv(u.uOesTexMatrixLoc, 1, false, oesTexMatrix, 0)
            if (u.uOesWbDeltaLoc >= 0) {
                val dr = if (cfg.manualWb) cfg.oesManualWbDelta[0] else 1f
                val dg = if (cfg.manualWb) cfg.oesManualWbDelta[1] else 1f
                val db = if (cfg.manualWb) cfg.oesManualWbDelta[2] else 1f
                GLES30.glUniform3f(u.uOesWbDeltaLoc, dr, dg, db)
            }
        } else {
            // Note: GLSL mat3 is column-major, row-major float[9] -> transpose = true
            GLES30.glUniformMatrix3fv(u.uCamToSrgbLoc, 1, true, frameFloats, 8)
        }
        val curve = cfg.previewCurve
        val recToTgt = cfg.customRec709ToTarget ?: LogProfileMath.rec709ToTargetMatrix(curve)
        GLES30.glUniformMatrix3fv(u.uRec709ToTargetLoc, 1, true, recToTgt, 0)
        GLES30.glUniformMatrix3fv(u.uTargetToRec709Loc, 1, true, LogProfileMath.targetToRec709Matrix(curve), 0)
        GLES30.glUniform1i(u.uCurveModeLoc, curve.id)
        GLES30.glUniform1i(u.uMonitorRec709Loc, if (cfg.monitorAsRec709) 1 else 0)
        GLES30.glUniform1i(u.uLutEnabledLoc, if (cfg.lutEnabled && lutUploaded) 1 else 0)
        GLES30.glUniform1i(u.uLutSizeLoc, currentLutSize)
        GLES30.glUniform3f(u.uLutDomainMinLoc, currentLutDomainMin[0], currentLutDomainMin[1], currentLutDomainMin[2])
        GLES30.glUniform3f(u.uLutDomainMaxLoc, currentLutDomainMax[0], currentLutDomainMax[1], currentLutDomainMax[2])

        GLES30.glUniform1i(u.uFalseColourLoc, if (cfg.falseColourEnabled) 1 else 0)
        GLES30.glUniform1f(u.uZebraThresholdLoc, cfg.zebraThresholdPct.toFloat())
        GLES30.glUniform1i(u.uPeakingLevelLoc, cfg.focusPeakingLevel)
        val effZoom = if (cfg.magnifyEnabled) 4.0f else cfg.zoomRatio.coerceIn(1.0f, 5.0f)
        val pivotX = if (cfg.magnifyEnabled) cfg.focusPivotX else 0.5f
        val pivotY = if (cfg.magnifyEnabled) cfg.focusPivotY else 0.5f
        GLES30.glUniform1f(u.uMagnifyScaleLoc, effZoom)
        GLES30.glUniform2f(u.uFocusPivotLoc, pivotX, pivotY)
        GLES30.glUniform4f(
            u.uCropBoundsLoc,
            cfg.cropNormRect.left,
            cfg.cropNormRect.top,
            cfg.cropNormRect.right,
            cfg.cropNormRect.bottom
        )
        GLES30.glUniform1f(u.uColorChromaLoc, cfg.colorChroma)
        GLES30.glUniform1f(u.uColorShadowLoc, cfg.colorShadow)
        GLES30.glUniform1i(u.uAppleModeLoc, if (cfg.appleModeEnabled) 1 else 0)
        GLES30.glUniform1i(u.uAppleHdrHlgLoc, if (cfg.appleHdrHlg) 1 else 0)
        GLES30.glUniform1i(u.uLtmFloatLoc, if (ltmUseFloatFbo) 1 else 0)
        GLES30.glUniform1i(u.uUseQuadTexLoc, if (quadActive) 1 else 0)
        GLES30.glUniform1i(u.uQuadTexLoc, 3)
        GLES30.glUniform1f(u.uAppleExpCompLoc, cfg.appleExpCompGain)
        GLES30.glUniform1i(u.uAppleLutSizeLoc, if (cfg.appleModeEnabled && !cfg.appleHdrHlg && appleLutUploaded) currentAppleLutSize else 0)
        GLES30.glUniform1i(u.uAppleFaceValidLoc, if (cfg.appleFaceValid) 1 else 0)
        GLES30.glUniform4f(
            u.uAppleFaceRectLoc,
            cfg.appleFaceRect.getOrElse(0) { 0.5f },
            cfg.appleFaceRect.getOrElse(1) { 0.5f },
            cfg.appleFaceRect.getOrElse(2) { 0.1f },
            cfg.appleFaceRect.getOrElse(3) { 0.1f }
        )
        GLES30.glUniform1f(u.uAppleFaceGainLoc, cfg.appleFaceGain)
    }

    private fun initQuadVbo() {
        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        quadVboId = ids[0]
        val vboBuf: FloatBuffer = ByteBuffer.allocateDirect(FULLSCREEN_QUAD.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(FULLSCREEN_QUAD)
                position(0)
            }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, FULLSCREEN_QUAD.size * 4, vboBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun initTexturesAndScopeFbo() {
        val texIds = IntArray(5)
        GLES30.glGenTextures(5, texIds, 0)
        rawTexId = texIds[0]
        lutTexId = texIds[1]
        scopeColorTexId = texIds[2]
        oesTexId = texIds[3]
        appleLutTexId = texIds[4]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, appleLutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, scopeColorTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            SCOPE_WIDTH, SCOPE_HEIGHT, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )

        val fbos = IntArray(4)
        GLES30.glGenFramebuffers(4, fbos, 0)
        scopeFboId = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, scopeFboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, scopeColorTexId, 0
        )

        // Allocate ping-pong PBOs for non-blocking scope readback.
        GLES30.glGenBuffers(2, scopePboIds, 0)
        val scopeByteCount = SCOPE_WIDTH * SCOPE_HEIGHT * 4
        for (i in 0..1) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, scopePboIds[i])
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, scopeByteCount, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        scopePboIndex = 0
        scopePboPrimed = false
        scopeFrameCounter = 0

        val ltmTexIds = IntArray(3)
        GLES30.glGenTextures(3, ltmTexIds, 0)
        ltmLumaTexId = ltmTexIds[0]
        ltmBlurTempTexId = ltmTexIds[1]
        ltmBlurTexId = ltmTexIds[2]
        ltmLumaFboId = fbos[1]
        ltmBlurTempFboId = fbos[2]
        ltmBlurFboId = fbos[3]

        fun setupLtmTargets(useFloat: Boolean): Boolean {
            val internalFmt = if (useFloat) GLES30.GL_R16F else GLES30.GL_RGBA8
            val fmt = if (useFloat) GLES30.GL_RED else GLES30.GL_RGBA
            val type = if (useFloat) GLES30.GL_HALF_FLOAT else GLES30.GL_UNSIGNED_BYTE
            val pairs = listOf(
                ltmLumaTexId to ltmLumaFboId,
                ltmBlurTempTexId to ltmBlurTempFboId,
                ltmBlurTexId to ltmBlurFboId
            )
            for ((texId, fboId) in pairs) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, LTM_WIDTH, LTM_HEIGHT, 0, fmt, type, null)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texId, 0)
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    return false
                }
            }
            return true
        }
        ltmUseFloatFbo = setupLtmTargets(true)
        if (!ltmUseFloatFbo) {
            setupLtmTargets(false)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun compileProgram(vsSrc: String, fsSrc: String): Int =
        compileProgramShared(vsSrc, fsSrc)
}
