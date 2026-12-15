/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.erebus.raw.cinema.CropGeometry
import com.erebus.raw.cinema.CropPreset
import com.erebus.raw.cinema.FrameGuide
import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Flat matte vector monitoring HUD drawn cleanly over the GPU preview viewport:
 * - Frame guides (16:9, 2.39:1, 1.85:1, 4:3, 2:1) with semi-transparent letterbox mask
 * - 90% Action / 80% Title Safe Area + subtle center cross
 * - GPU-sampled RGB + Luma Histogram
 * - GPU-sampled Luma Waveform (0 / 50 / 100 IRE graticule)
 * Zero allocations during draw() and zero overlays when Clean Feed is enabled.
 */
class ErebusOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var frameGuide: FrameGuide = FrameGuide.OFF
    private var cropPreset: CropPreset = CropPreset.FULL
    private var cropPanXNorm: Float = 0f
    private var cropPanYNorm: Float = 0f
    private var burnCropActive: Boolean = true
    private var dispSensorW: Int = 0
    private var dispSensorH: Int = 0
    private var safeAreaEnabled: Boolean = false
    private var histogramEnabled: Boolean = false
    private var waveformEnabled: Boolean = false
    private var levelEnabled: Boolean = false
    private var levelRollDeg: Float = 0f
    private var levelFlat: Boolean = false
    private var cleanFeedEnabled: Boolean = false

    private val scopeLock = Any()
    private val frontScopes = ScopeDataBuffer()
    private val workScopes = ScopeDataBuffer()
    private val rgbPath = Path()

    private val maskPaint = Paint().apply {
        color = Color.argb(132, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val guideLinePaint = Paint().apply {
        color = Color.argb(200, 230, 230, 230)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val safeLinePaint = Paint().apply {
        color = Color.argb(150, 229, 160, 13)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }
    private val cropMaskPaint = Paint().apply {
        color = Color.argb(230, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val cropBorderPaint = Paint().apply {
        color = Color.argb(120, 230, 230, 230)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val labelPaint = Paint().apply {
        color = Color.argb(200, 230, 230, 230)
        textSize = 24f
        isAntiAlias = false
    }
    private val scopeBgPaint = Paint().apply {
        color = Color.argb(190, 10, 10, 10)
        style = Paint.Style.FILL
    }
    private val scopeBorderPaint = Paint().apply {
        color = Color.argb(190, 68, 68, 68)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val graticulePaint = Paint().apply {
        color = Color.argb(100, 138, 138, 138)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val tracePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        isAntiAlias = false
    }
    private val waveDotPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F4F5")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val levelWingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 244, 244, 245)
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        strokeCap = Paint.Cap.ROUND
    }
    private val thirdsLinePaint = Paint().apply {
        color = Color.argb(95, 244, 244, 245)
        style = Paint.Style.STROKE
        strokeWidth = 1.25f
    }

    fun updateOverlayState(
        guide: FrameGuide,
        crop: CropPreset,
        cropPanX: Float,
        cropPanY: Float,
        safeArea: Boolean,
        histogram: Boolean,
        waveform: Boolean,
        cleanFeed: Boolean,
        level: Boolean = false,
        rollDeg: Float = 0f,
        isLevelFlat: Boolean = false,
        burnCrop: Boolean = true,
        dispWidth: Int = 0,
        dispHeight: Int = 0
    ) {
        frameGuide = guide
        cropPreset = crop
        cropPanXNorm = cropPanX
        cropPanYNorm = cropPanY
        burnCropActive = burnCrop
        dispSensorW = dispWidth
        dispSensorH = dispHeight
        safeAreaEnabled = safeArea
        histogramEnabled = histogram
        waveformEnabled = waveform
        cleanFeedEnabled = cleanFeed
        levelEnabled = level
        levelRollDeg = rollDeg
        levelFlat = isLevelFlat
        visibility = if (cleanFeed) GONE else VISIBLE
        postInvalidateOnAnimation()
    }

    /** Called on GL thread immediately after GPU FBO downsample readback. Zero allocations! */
    fun submitGpuScopeFrame(rgba: ByteBuffer, width: Int, height: Int) {
        if (cleanFeedEnabled || (!histogramEnabled && !waveformEnabled)) return
        ScopeCalculator.computeFromRgbaBuffer(rgba, width, height, workScopes)
        synchronized(scopeLock) {
            System.arraycopy(workScopes.histR, 0, frontScopes.histR, 0, 256)
            System.arraycopy(workScopes.histG, 0, frontScopes.histG, 0, 256)
            System.arraycopy(workScopes.histB, 0, frontScopes.histB, 0, 256)
            System.arraycopy(workScopes.histY, 0, frontScopes.histY, 0, 256)
            frontScopes.maxHistPeak = workScopes.maxHistPeak
            System.arraycopy(workScopes.waveform, 0, frontScopes.waveform, 0, workScopes.waveform.size)
            frontScopes.maxWaveCell = workScopes.maxWaveCell
            frontScopes.pixelCount = workScopes.pixelCount
        }
        postInvalidate()
    }

    private fun activeFittedImageBounds(w: Float, h: Float): FloatArray {
        val baseW = if (dispSensorW > 0) dispSensorW.toFloat() else w
        val baseH = if (dispSensorH > 0) dispSensorH.toFloat() else h
        val norm = if (burnCropActive && cropPreset != CropPreset.FULL && cropPreset.ratio > 0f) {
            CropGeometry.computeNormalizedDisplayCrop(baseW.toInt(), baseH.toInt(), cropPreset, cropPanXNorm, cropPanYNorm)
        } else null
        val effImgW = if (norm != null) baseW * norm.width else baseW
        val effImgH = if (norm != null) baseH * norm.height else baseH
        val imgAspect = (effImgW / effImgH.coerceAtLeast(1f)).coerceAtLeast(0.05f)
        val viewAspect = (w / h.coerceAtLeast(1f)).coerceAtLeast(0.05f)
        val boxW: Float
        val boxH: Float
        if (viewAspect > imgAspect) {
            boxH = h
            boxW = (h * imgAspect).coerceAtMost(w)
        } else {
            boxW = w
            boxH = (w / imgAspect).coerceAtMost(h)
        }
        val left = (w - boxW) * 0.5f
        val top = (h - boxH) * 0.5f
        return floatArrayOf(left, top, left + boxW, top + boxH)
    }

    override fun onDraw(canvas: Canvas) {
        if (cleanFeedEnabled || width <= 0 || height <= 0) return

        val w = width.toFloat()
        val h = height.toFloat()

        if (cropPreset != CropPreset.FULL && cropPreset.ratio > 0f) {
            if (burnCropActive) {
                val b = activeFittedImageBounds(w, h)
                canvas.drawRect(b[0], b[1], b[2], b[3], cropBorderPaint)
            } else {
                drawCropMask(canvas, w, h)
            }
        }

        val activeBounds = activeFittedImageBounds(w, h)
        val aL = activeBounds[0]
        val aT = activeBounds[1]
        val aW = (activeBounds[2] - activeBounds[0]).coerceAtLeast(1f)
        val aH = (activeBounds[3] - activeBounds[1]).coerceAtLeast(1f)

        if (frameGuide != FrameGuide.OFF && frameGuide.ratio > 0f) {
            drawFrameGuide(canvas, aW, aH, frameGuide, aL, aT)
        } else if (safeAreaEnabled) {
            // Guides button draws clean thirds + center cross inside active frame
            drawRuleOfThirdsAndCross(canvas, aL, aT, aW, aH)
        }

        if (levelEnabled) {
            drawHorizonLevel(canvas, aL + aW * 0.5f, aT + aH * 0.5f)
        }

        synchronized(scopeLock) {
            // Top-left under Frame Tag pill (matches Monitor tools spec: Waveform replaces Histogram)
            val density = resources.displayMetrics.density
            val scopeLeft = 12f * density
            val scopeTop = 40f * density
            if (waveformEnabled && frontScopes.pixelCount > 0) {
                val wfW = min(148f * density, w * 0.36f)
                val wfH = min(74f * density, h * 0.16f)
                drawWaveform(canvas, scopeLeft, scopeTop, wfW, wfH)
            } else if (histogramEnabled && frontScopes.pixelCount > 0) {
                val hW = min(132f * density, w * 0.34f)
                val hH = min(64f * density, h * 0.14f)
                drawHistogram(canvas, scopeLeft, scopeTop, hW, hH)
            }
        }
    }

    private fun drawRuleOfThirdsAndCross(canvas: Canvas, ox: Float, oy: Float, w: Float, h: Float) {
        val x1 = ox + w / 3f
        val x2 = ox + (w * 2f) / 3f
        val y1 = oy + h / 3f
        val y2 = oy + (h * 2f) / 3f
        canvas.drawLine(x1, oy, x1, oy + h, thirdsLinePaint)
        canvas.drawLine(x2, oy, x2, oy + h, thirdsLinePaint)
        canvas.drawLine(ox, y1, ox + w, y1, thirdsLinePaint)
        canvas.drawLine(ox, y2, ox + w, y2, thirdsLinePaint)

        val cx = ox + w * 0.5f
        val cy = oy + h * 0.5f
        val arm = 12f * resources.displayMetrics.density
        canvas.drawLine(cx - arm, cy, cx + arm, cy, guideLinePaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, guideLinePaint)
    }

    private fun drawHorizonLevel(canvas: Canvas, cx: Float, cy: Float) {
        val density = resources.displayMetrics.density
        val color = if (levelFlat) Color.parseColor("#35D07F") else Color.parseColor("#F4F4F5")
        levelPaint.color = color
        levelPaint.strokeWidth = 2.0f * density
        levelWingPaint.color = if (levelFlat) Color.argb(210, 53, 208, 127) else Color.argb(145, 244, 244, 245)

        // Fixed outer reference ticks
        val innerGap = 18f * density
        val wingOuter = 44f * density
        canvas.drawLine(cx - wingOuter, cy, cx - wingOuter + 10f * density, cy, levelWingPaint)
        canvas.drawLine(cx + wingOuter - 10f * density, cy, cx + wingOuter, cy, levelWingPaint)

        // Rotating live horizon bar around center
        canvas.save()
        canvas.rotate(-levelRollDeg, cx, cy)
        canvas.drawLine(cx - innerGap, cy, cx - 5f * density, cy, levelPaint)
        canvas.drawCircle(cx, cy, 4.5f * density, levelPaint)
        canvas.drawLine(cx + 5f * density, cy, cx + innerGap, cy, levelPaint)
        canvas.restore()
    }

    private fun drawCropMask(canvas: Canvas, w: Float, h: Float) {
        val norm = CropGeometry.computeNormalizedDisplayCrop(w.toInt(), h.toInt(), cropPreset, cropPanXNorm, cropPanYNorm)
        val left = norm.left * w
        val top = norm.top * h
        val right = norm.right * w
        val bottom = norm.bottom * h
        canvas.drawRect(0f, 0f, w, top, cropMaskPaint)
        canvas.drawRect(0f, bottom, w, h, cropMaskPaint)
        canvas.drawRect(0f, top, left, bottom, cropMaskPaint)
        canvas.drawRect(right, top, w, bottom, cropMaskPaint)
        canvas.drawRect(left, top, right, bottom, cropBorderPaint)
    }

    private fun drawFrameGuide(canvas: Canvas, w: Float, h: Float, guide: FrameGuide, ox: Float = 0f, oy: Float = 0f) {
        val screenRatio = w / h
        val left: Float
        val top: Float
        val right: Float
        val bottom: Float
        if (screenRatio > guide.ratio) {
            val gw = h * guide.ratio
            left = ox + (w - gw) * 0.5f
            right = left + gw
            top = oy
            bottom = oy + h
            canvas.drawRect(ox, oy, left, oy + h, maskPaint)
            canvas.drawRect(right, oy, ox + w, oy + h, maskPaint)
        } else {
            val gh = w / guide.ratio
            left = ox
            right = ox + w
            top = oy + (h - gh) * 0.5f
            bottom = top + gh
            canvas.drawRect(ox, oy, ox + w, top, maskPaint)
            canvas.drawRect(ox, bottom, ox + w, oy + h, maskPaint)
        }
        canvas.drawRect(left, top, right, bottom, guideLinePaint)
        canvas.drawText(guide.label, left + 10f, top + 28f, labelPaint)
    }

    private fun drawSafeArea(canvas: Canvas, w: Float, h: Float) {
        // 90% Action Safe
        val mx90 = w * 0.05f
        val my90 = h * 0.05f
        canvas.drawRect(mx90, my90, w - mx90, h - my90, safeLinePaint)

        // Subtle center reticle mark
        val cx = w * 0.5f
        val cy = h * 0.5f
        val arm = 12f
        canvas.drawLine(cx - arm, cy, cx + arm, cy, guideLinePaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, guideLinePaint)
    }

    private fun drawHistogram(canvas: Canvas, x: Float, y: Float, boxW: Float, boxH: Float) {
        canvas.drawRect(x, y, x + boxW, y + boxH, scopeBgPaint)
        canvas.drawRect(x, y, x + boxW, y + boxH, scopeBorderPaint)
        val peak = frontScopes.maxHistPeak.toFloat().coerceAtLeast(1f)
        drawChannelCurve(canvas, frontScopes.histR, peak, Color.rgb(217, 65, 65), x, y, boxW, boxH)
        drawChannelCurve(canvas, frontScopes.histG, peak, Color.rgb(46, 184, 92), x, y, boxW, boxH)
        drawChannelCurve(canvas, frontScopes.histB, peak, Color.rgb(80, 145, 240), x, y, boxW, boxH)
        drawChannelCurve(canvas, frontScopes.histY, peak, Color.rgb(230, 230, 230), x, y, boxW, boxH)
    }

    private fun drawChannelCurve(
        canvas: Canvas,
        bins: IntArray,
        peak: Float,
        color: Int,
        x: Float,
        y: Float,
        boxW: Float,
        boxH: Float
    ) {
        rgbPath.rewind()
        val pad = 4f
        val uw = boxW - 2f * pad
        val uh = boxH - 2f * pad
        for (i in 0 until 256) {
            val px = x + pad + (i / 255f) * uw
            val norm = (bins[i].toFloat() / peak).coerceIn(0f, 1f)
            val py = (y + boxH - pad) - norm * uh
            if (i == 0) rgbPath.moveTo(px, py) else rgbPath.lineTo(px, py)
        }
        tracePaint.color = color
        canvas.drawPath(rgbPath, tracePaint)
    }

    private fun drawWaveform(canvas: Canvas, x: Float, y: Float, boxW: Float, boxH: Float) {
        canvas.drawRect(x, y, x + boxW, y + boxH, scopeBgPaint)
        canvas.drawRect(x, y, x + boxW, y + boxH, scopeBorderPaint)

        // 0 / 50 / 100 IRE horizontal graticules
        val pad = 4f
        val uh = boxH - 2f * pad
        val uw = boxW - 2f * pad
        canvas.drawLine(x + pad, y + pad + uh * 0.5f, x + boxW - pad, y + pad + uh * 0.5f, graticulePaint)

        val cols = frontScopes.waveformColumns
        val rows = frontScopes.waveformRows
        val colW = uw / cols
        val rowH = uh / rows
        val peak = frontScopes.maxWaveCell.toFloat().coerceAtLeast(1f)

        for (c in 0 until cols) {
            val cx = x + pad + c * colW
            for (r in 0 until rows) {
                val count = frontScopes.waveform[c * rows + r]
                if (count <= 0) continue
                val intensity = ((count / peak) * 2.2f).coerceIn(0.22f, 1f)
                val alpha = (intensity * 255f).toInt().coerceIn(50, 255)
                waveDotPaint.color = if (r >= rows - 2) {
                    Color.argb(alpha, 217, 43, 43) // Clip near 100 IRE
                } else {
                    Color.argb(alpha, 46, 184, 92)
                }
                val cy = (y + boxH - pad) - (r + 1) * rowH
                canvas.drawRect(cx, cy, cx + colW.coerceAtLeast(1.5f), cy + rowH.coerceAtLeast(1.5f), waveDotPaint)
            }
        }
    }
}
