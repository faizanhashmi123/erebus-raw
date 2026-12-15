/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.erebus.raw.cinema.CropGeometry
import com.erebus.raw.cinema.CropPreset
import kotlin.math.max
import kotlin.math.min

/**
 * Interactive dimmed mask + draggable crop window drawn directly over the Clip Browser
 * preview thumbnail so operators can pan/re-frame non-destructive crop before DNG export.
 */
class CropDragOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onPanChangedListener: ((panXNorm: Float, panYNorm: Float) -> Unit)? = null

    private var preset: CropPreset = CropPreset.FULL
    private var mediaWidth: Int = 1280
    private var mediaHeight: Int = 720
    private var panXNorm: Float = 0f
    private var panYNorm: Float = 0f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private val imgBounds = RectF()

    private val maskPaint = Paint().apply {
        color = Color.argb(175, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        color = Color.rgb(229, 160, 13)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val cornerPaint = Paint().apply {
        color = Color.rgb(230, 230, 230)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val labelPaint = Paint().apply {
        color = Color.rgb(229, 160, 13)
        textSize = 26f
        isFakeBoldText = true
    }

    fun setCropState(preset: CropPreset, mediaWidth: Int, mediaHeight: Int, panXNorm: Float, panYNorm: Float) {
        this.preset = preset
        this.mediaWidth = mediaWidth.coerceAtLeast(16)
        this.mediaHeight = mediaHeight.coerceAtLeast(16)
        this.panXNorm = panXNorm.coerceIn(-1f, 1f)
        this.panYNorm = panYNorm.coerceIn(-1f, 1f)
        invalidate()
    }

    private fun computeImageBounds(viewW: Float, viewH: Float) {
        val mediaRatio = mediaWidth.toFloat() / mediaHeight.toFloat()
        val viewRatio = viewW / max(1f, viewH)
        val drawW: Float
        val drawH: Float
        if (viewRatio > mediaRatio) {
            drawH = viewH
            drawW = drawH * mediaRatio
        } else {
            drawW = viewW
            drawH = drawW / mediaRatio
        }
        val l = (viewW - drawW) * 0.5f
        val t = (viewH - drawH) * 0.5f
        imgBounds.set(l, t, l + drawW, t + drawH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || preset == CropPreset.FULL) return

        computeImageBounds(width.toFloat(), height.toFloat())
        val norm = CropGeometry.computeNormalizedDisplayCrop(mediaWidth, mediaHeight, preset, panXNorm, panYNorm)
        val cropL = imgBounds.left + norm.left * imgBounds.width()
        val cropT = imgBounds.top + norm.top * imgBounds.height()
        val cropR = imgBounds.left + norm.right * imgBounds.width()
        val cropB = imgBounds.top + norm.bottom * imgBounds.height()

        // Dim regions outside active crop window
        canvas.drawRect(imgBounds.left, imgBounds.top, imgBounds.right, cropT, maskPaint)
        canvas.drawRect(imgBounds.left, cropB, imgBounds.right, imgBounds.bottom, maskPaint)
        canvas.drawRect(imgBounds.left, cropT, cropL, cropB, maskPaint)
        canvas.drawRect(cropR, cropT, imgBounds.right, cropB, maskPaint)

        canvas.drawRect(cropL, cropT, cropR, cropB, borderPaint)

        // Subtle drag corner handles
        val arm = min(22f, min((cropR - cropL) * 0.2f, (cropB - cropT) * 0.2f))
        canvas.drawLine(cropL, cropT, cropL + arm, cropT, cornerPaint)
        canvas.drawLine(cropL, cropT, cropL, cropT + arm, cornerPaint)
        canvas.drawLine(cropR - arm, cropT, cropR, cropT, cornerPaint)
        canvas.drawLine(cropR, cropT, cropR, cropT + arm, cornerPaint)
        canvas.drawLine(cropL, cropB - arm, cropL, cropB, cornerPaint)
        canvas.drawLine(cropL, cropB, cropL + arm, cropB, cornerPaint)
        canvas.drawLine(cropR - arm, cropB, cropR, cropB, cornerPaint)
        canvas.drawLine(cropR, cropB - arm, cropR, cropB, cornerPaint)

        canvas.drawText(preset.label, cropL + 10f, cropT + 30f, labelPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (preset == CropPreset.FULL || width <= 0 || height <= 0) return false
        computeImageBounds(width.toFloat(), height.toFloat())
        val norm = CropGeometry.computeNormalizedDisplayCrop(mediaWidth, mediaHeight, preset, panXNorm, panYNorm)
        val slackNormX = (1f - norm.width) * 0.5f
        val slackNormY = (1f - norm.height) * 0.5f
        if (slackNormX <= 0.002f && slackNormY <= 0.002f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dxPx = event.x - lastTouchX
                val dyPx = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y

                if (slackNormX > 0.002f && imgBounds.width() > 1f) {
                    val dNormX = dxPx / (slackNormX * imgBounds.width())
                    panXNorm = (panXNorm + dNormX).coerceIn(-1f, 1f)
                }
                if (slackNormY > 0.002f && imgBounds.height() > 1f) {
                    val dNormY = dyPx / (slackNormY * imgBounds.height())
                    panYNorm = (panYNorm + dNormY).coerceIn(-1f, 1f)
                }
                invalidate()
                onPanChangedListener?.invoke(panXNorm, panYNorm)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
