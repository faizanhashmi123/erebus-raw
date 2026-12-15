/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import com.erebus.raw.cinema.LogProfileMath
import com.erebus.raw.cinema.PreviewCurve
import com.erebus.raw.logging.ErebusLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * Offscreen OpenGL ES 3.0 PBuffer renderer compiling the exact shared GLSL transform code
 * ([ErebusRawGlRenderer.SHARED_UNIFORMS_AND_MATH_GLSL] / `finishMonitoringPass`) to generate
 * 156x140 Look & Film Filter card thumbnails identically to the live camera preview.
 */
class GpuLookThumbnailRenderer(
    private val width: Int = 156,
    private val height: Int = 140
) : AutoCloseable {

    companion object {
        private const val TAG = "GpuLookThumb"

        private const val THUMB_FRAGMENT_SHADER = """#version 300 es
precision highp float;
precision highp int;
precision highp sampler3D;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uRefPhotoTex;
uniform mat3 uPreInputGamut;
""" + ErebusRawGlRenderer.SHARED_UNIFORMS_AND_MATH_GLSL + """
void main() {
    vec2 uv = vec2(vUv.x, 1.0 - vUv.y);
    vec3 srgb = texture(uRefPhotoTex, uv).rgb;
    vec3 linearRec709 = vec3(decodeRec709(srgb.r), decodeRec709(srgb.g), decodeRec709(srgb.b));
    vec3 preLin = uPreInputGamut * linearRec709;
    fragColor = finishMonitoringPass(preLin, 0.0);
}
"""
        private val QUAD_VERTS = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var programId = 0
    private var quadVboId = 0
    private var refPhotoTexId = 0
    private var lutTexId = 0
    private var initialized = false
    private val pixelBuf: ByteBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())

    private var uRefPhotoTexLoc = -1
    private var uPreInputGamutLoc = -1
    private var uLutTexLoc = -1
    private var uRec709ToTargetLoc = -1
    private var uTargetToRec709Loc = -1
    private var uCurveModeLoc = -1
    private var uMonitorRec709Loc = -1
    private var uLutEnabledLoc = -1
    private var uLutSizeLoc = -1
    private var uLutDomainMinLoc = -1
    private var uLutDomainMaxLoc = -1
    private var uFalseColourLoc = -1
    private var uZebraThresholdLoc = -1
    private var uPeakingLevelLoc = -1
    private var uMagnifyScaleLoc = -1
    private var uScopeModeLoc = -1
    private var uBurnCropLoc = -1

    fun init(): Boolean {
        if (initialized) return true
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val vers = IntArray(2)
        if (!EGL14.eglInitialize(display, vers, 0, vers, 1)) return false

        val cfgAttrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        if (!EGL14.eglChooseConfig(display, cfgAttrs, 0, cfgs, 0, 1, numCfg, 0) || numCfg[0] <= 0 || cfgs[0] == null) {
            return false
        }
        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) return false

        val surfAttrs = intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE)
        val surface = EGL14.eglCreatePbufferSurface(display, cfgs[0], surfAttrs, 0)
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, context)
            return false
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            return false
        }

        val prog = ErebusRawGlRenderer.compileProgramShared(ErebusRawGlRenderer.VERTEX_SHADER, THUMB_FRAGMENT_SHADER)
        if (prog == 0) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            return false
        }

        eglDisplay = display
        eglContext = context
        eglSurface = surface
        programId = prog

        uRefPhotoTexLoc = GLES30.glGetUniformLocation(prog, "uRefPhotoTex")
        uPreInputGamutLoc = GLES30.glGetUniformLocation(prog, "uPreInputGamut")
        uLutTexLoc = GLES30.glGetUniformLocation(prog, "uLutTex")
        uRec709ToTargetLoc = GLES30.glGetUniformLocation(prog, "uRec709ToTarget")
        uTargetToRec709Loc = GLES30.glGetUniformLocation(prog, "uTargetToRec709")
        uCurveModeLoc = GLES30.glGetUniformLocation(prog, "uCurveMode")
        uMonitorRec709Loc = GLES30.glGetUniformLocation(prog, "uMonitorRec709")
        uLutEnabledLoc = GLES30.glGetUniformLocation(prog, "uLutEnabled")
        uLutSizeLoc = GLES30.glGetUniformLocation(prog, "uLutSize")
        uLutDomainMinLoc = GLES30.glGetUniformLocation(prog, "uLutDomainMin")
        uLutDomainMaxLoc = GLES30.glGetUniformLocation(prog, "uLutDomainMax")
        uFalseColourLoc = GLES30.glGetUniformLocation(prog, "uFalseColour")
        uZebraThresholdLoc = GLES30.glGetUniformLocation(prog, "uZebraThreshold")
        uPeakingLevelLoc = GLES30.glGetUniformLocation(prog, "uPeakingLevel")
        uMagnifyScaleLoc = GLES30.glGetUniformLocation(prog, "uMagnifyScale")
        uScopeModeLoc = GLES30.glGetUniformLocation(prog, "uScopeMode")
        uBurnCropLoc = GLES30.glGetUniformLocation(prog, "uBurnCrop")

        val vboArr = IntArray(1)
        GLES30.glGenBuffers(1, vboArr, 0)
        quadVboId = vboArr[0]
        val vboBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTS.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vboBuf.put(QUAD_VERTS).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD_VERTS.size * 4, vboBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        refPhotoTexId = texIds[0]
        lutTexId = texIds[1]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, refPhotoTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        initialized = true
        return true
    }

    fun uploadReferenceBitmap(bitmap: Bitmap) {
        if (!initialized) return
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, refPhotoTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
    }

    fun uploadCubeLut(lut: CubeLut3D?) {
        if (!initialized || lut == null || lut.size < 2) return
        val byteBuf = ByteBuffer.allocateDirect(lut.data.size)
        for (v in lut.data) {
            byteBuf.put((v.coerceIn(0f, 1f) * 255f).roundToInt().toByte())
        }
        byteBuf.position(0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, byteBuf
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
    }

    fun render(
        curve: PreviewCurve,
        monitorAsRec709: Boolean,
        lut: CubeLut3D?,
        preInputMatrixRowMajor: FloatArray? = null
    ): Bitmap? {
        if (!initialized) return null
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return null

        GLES30.glViewport(0, 0, width, height)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(programId)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, refPhotoTexId)
        GLES30.glUniform1i(uRefPhotoTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(uLutTexLoc, 1)

        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val preCol = toColMajor3(preInputMatrixRowMajor ?: identity)
        val r2tCol = toColMajor3(LogProfileMath.rec709ToTargetMatrix(curve))
        val t2rCol = toColMajor3(LogProfileMath.targetToRec709Matrix(curve))
        GLES30.glUniformMatrix3fv(uPreInputGamutLoc, 1, false, preCol, 0)
        GLES30.glUniformMatrix3fv(uRec709ToTargetLoc, 1, false, r2tCol, 0)
        GLES30.glUniformMatrix3fv(uTargetToRec709Loc, 1, false, t2rCol, 0)

        GLES30.glUniform1i(uCurveModeLoc, curve.id)
        GLES30.glUniform1i(uMonitorRec709Loc, if (monitorAsRec709) 1 else 0)
        val hasLut = lut != null && lut.size >= 2
        GLES30.glUniform1i(uLutEnabledLoc, if (hasLut) 1 else 0)
        GLES30.glUniform1i(uLutSizeLoc, lut?.size ?: 0)
        val domMin = lut?.domainMin ?: floatArrayOf(0f, 0f, 0f)
        val domMax = lut?.domainMax ?: floatArrayOf(1f, 1f, 1f)
        GLES30.glUniform3f(uLutDomainMinLoc, domMin[0], domMin[1], domMin[2])
        GLES30.glUniform3f(uLutDomainMaxLoc, domMax[0], domMax[1], domMax[2])
        GLES30.glUniform1i(uFalseColourLoc, 0)
        GLES30.glUniform1f(uZebraThresholdLoc, 0f)
        GLES30.glUniform1i(uPeakingLevelLoc, 0)
        GLES30.glUniform1f(uMagnifyScaleLoc, 1f)
        GLES30.glUniform1i(uScopeModeLoc, 1)
        GLES30.glUniform1i(uBurnCropLoc, 0)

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

        pixelBuf.position(0)
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
        pixelBuf.position(0)

        val outPixels = IntArray(width * height)
        for (row in 0 until height) {
            val flippedRow = height - 1 - row
            val dstBase = flippedRow * width
            for (x in 0 until width) {
                val r = pixelBuf.get().toInt() and 0xFF
                val g = pixelBuf.get().toInt() and 0xFF
                val b = pixelBuf.get().toInt() and 0xFF
                val a = pixelBuf.get().toInt() and 0xFF
                outPixels[dstBase + x] = Color.argb(a, r, g, b)
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, width, 0, 0, width, height)
        }
    }

    private fun toColMajor3(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8]
    )

    override fun close() {
        runCatching {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    if (quadVboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVboId), 0)
                    if (refPhotoTexId != 0 || lutTexId != 0) GLES30.glDeleteTextures(2, intArrayOf(refPhotoTexId, lutTexId), 0)
                    if (programId != 0) GLES30.glDeleteProgram(programId)
                }
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }.onFailure { t ->
            ErebusLogger.w(TAG, "Error closing GpuLookThumbnailRenderer: ${t.message}")
        }
        quadVboId = 0
        refPhotoTexId = 0
        lutTexId = 0
        programId = 0
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
        initialized = false
    }
}
