/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Circular shutter capture/save overlay matching the reference design:
 * solid black inner disc, muted grey full track ring, sweeping bright white arc
 * (determinate burst fill or rotating indeterminate spinner), and centered white '×' icon.
 */
class BurstProgressRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var capturedCount: Int = 0
    private var totalCount: Int = 0
    private var indeterminateBusy: Boolean = false
    private var spinAngleDeg: Float = 0f

    private val density = resources.displayMetrics.density
    private val bgDiscPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(96, 255, 255, 255)
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val arcRect = RectF()

    private val spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1100L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            spinAngleDeg = it.animatedValue as Float
            invalidate()
        }
    }

    fun updateProgress(captured: Int, total: Int) {
        if (captured == capturedCount && total == totalCount) return
        capturedCount = captured.coerceAtLeast(0)
        totalCount = total.coerceAtLeast(0)
        syncVisibilityAndAnimator()
        invalidate()
    }

    fun setIndeterminateBusy(busy: Boolean) {
        if (indeterminateBusy == busy) return
        indeterminateBusy = busy
        syncVisibilityAndAnimator()
        invalidate()
    }

    private fun syncVisibilityAndAnimator() {
        val show = indeterminateBusy || totalCount > 1
        visibility = if (show) VISIBLE else GONE
        val needSpin = indeterminateBusy || (totalCount > 1 && capturedCount == 0)
        if (needSpin) {
            if (!spinAnimator.isStarted) spinAnimator.start()
        } else {
            if (spinAnimator.isStarted) spinAnimator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (spinAnimator.isStarted) spinAnimator.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!indeterminateBusy && totalCount <= 1) return

        val cx = width * 0.5f
        val cy = height * 0.5f
        val pad = 4.0f * density
        arcRect.set(pad, pad, width - pad, height - pad)
        if (arcRect.width() <= 0f || arcRect.height() <= 0f) return

        // Cover idle inner white circle cleanly with black disc
        val discRadius = (arcRect.width() * 0.5f) - 1.5f * density
        if (discRadius > 0f) {
            canvas.drawCircle(cx, cy, discRadius, bgDiscPaint)
        }

        // Full grey circular track
        canvas.drawOval(arcRect, trackPaint)

        // Sweeping bright white arc
        if (totalCount > 1 && capturedCount > 0) {
            val frac = (capturedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
            val sweep = (frac * 360f).coerceAtLeast(18f)
            canvas.drawArc(arcRect, -90f, sweep, false, activePaint)
        } else {
            canvas.drawArc(arcRect, -90f + spinAngleDeg, 36f, false, activePaint)
        }

        // Centered white '×' icon matching reference capture state
        val halfCross = 6.5f * density
        canvas.drawLine(cx - halfCross, cy - halfCross, cx + halfCross, cy + halfCross, crossPaint)
        canvas.drawLine(cx - halfCross, cy + halfCross, cx + halfCross, cy - halfCross, crossPaint)
    }
}
