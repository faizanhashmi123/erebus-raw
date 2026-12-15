/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Horizontal cinema tick-ruler dial matching the Erebus specification:
 * center amber needle, crisp tabular labels, major/minor white ticks, edge fade,
 * haptic + sound detents on value changes.
 */
class RulerDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class TickStop(
        val id: String,
        val label: String,
        val showLabel: Boolean = true
    )

    private var stops: List<TickStop> = emptyList()
    private var selectedIndex: Int = 0
    private var scrollOffsetPx: Float = 0f
    private var stepSpacingPx: Float = 0f
    private var lastReportedIdx: Int = -1
    private var onStopSelected: ((Int, TickStop, Boolean) -> Unit)? = null

    private var downX = 0f
    private var downScrollPx = 0f
    private var dragging = false

    private val density = resources.displayMetrics.density
    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6E6E78")
        strokeWidth = 1.25f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F4F5")
        strokeWidth = 1.75f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB800")
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9B9BA3")
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11.5f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val edgeFadePaint = Paint()
    private var lastGradientW = -1

    init {
        stepSpacingPx = 56f * density
    }

    fun configureStops(
        newStops: List<TickStop>,
        currentIndex: Int,
        listener: (index: Int, stop: TickStop, fromUser: Boolean) -> Unit
    ) {
        stops = newStops
        onStopSelected = listener
        selectedIndex = currentIndex.coerceIn(0, (newStops.size - 1).coerceAtLeast(0))
        lastReportedIdx = selectedIndex
        scrollOffsetPx = selectedIndex * stepSpacingPx
        invalidate()
    }

    fun setSelectedIndexSilent(index: Int) {
        if (stops.isEmpty()) return
        selectedIndex = index.coerceIn(0, stops.lastIndex)
        lastReportedIdx = selectedIndex
        scrollOffsetPx = selectedIndex * stepSpacingPx
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        labelPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11.5f, resources.displayMetrics)
        val tickTop = 6f * density
        val majorH = 22f * density
        val fm = labelPaint.fontMetrics
        val labelY = tickTop + majorH + 15f * density
        val minH = (labelY + fm.descent + 6f * density).roundToInt().coerceAtLeast((58f * density).roundToInt())
        val resolvedW = resolveSize((240f * density).roundToInt(), widthMeasureSpec)
        val resolvedH = resolveSize(minH, heightMeasureSpec)
        setMeasuredDimension(resolvedW, resolvedH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastGradientW = -1
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (stops.isEmpty() || width <= 0 || height <= 0) return

        val cx = width * 0.5f
        val tickTop = 6f * density
        val majorH = 22f * density
        val minorH = 12f * density
        val labelY = tickTop + majorH + 15f * density
        val minorSubSteps = 4
        val minorGap = stepSpacingPx / minorSubSteps

        for (i in stops.indices) {
            val stopX = cx + (i * stepSpacingPx - scrollOffsetPx)
            if (stopX >= -stepSpacingPx && stopX <= width + stepSpacingPx) {
                val isCenter = abs(stopX - cx) < minorGap * 0.5f
                majorTickPaint.color = if (isCenter) Color.parseColor("#FFB800") else Color.parseColor("#F4F4F5")
                canvas.drawLine(stopX, tickTop + 2f * density, stopX, tickTop + majorH, majorTickPaint)

                if (stops[i].showLabel) {
                    labelPaint.color = if (isCenter) Color.parseColor("#F4F4F5") else Color.parseColor("#9B9BA3")
                    canvas.drawText(stops[i].label, stopX, labelY, labelPaint)
                }
            }
            if (i < stops.lastIndex) {
                for (sub in 1 until minorSubSteps) {
                    val mx = stopX + sub * minorGap
                    if (mx >= -10f && mx <= width + 10f) {
                        canvas.drawLine(mx, tickTop + 7f * density, mx, tickTop + 7f * density + minorH, minorTickPaint)
                    }
                }
            }
        }

        // Center fixed Amber needle
        canvas.drawLine(cx, 2f * density, cx, tickTop + majorH + 3f * density, needlePaint)

        // Subtle left/right vignette into #0E0E10 sheet
        if (lastGradientW != width) {
            lastGradientW = width
            val edgeColor = Color.parseColor("#FF0E0E10")
            val clearColor = Color.parseColor("#000E0E10")
            edgeFadePaint.shader = LinearGradient(
                0f, 0f, width.toFloat(), 0f,
                intArrayOf(edgeColor, clearColor, clearColor, edgeColor),
                floatArrayOf(0f, 0.14f, 0.86f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), edgeFadePaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (stops.isEmpty()) return false
        val maxScroll = (stops.lastIndex * stepSpacingPx).coerceAtLeast(0f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downScrollPx = scrollOffsetPx
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = downX - event.x
                if (abs(dx) > 4f) dragging = true
                scrollOffsetPx = (downScrollPx + dx).coerceIn(0f, maxScroll)
                val nearest = (scrollOffsetPx / stepSpacingPx).roundToInt().coerceIn(0, stops.lastIndex)
                if (nearest != lastReportedIdx) {
                    lastReportedIdx = nearest
                    selectedIndex = nearest
                    onStopSelected?.invoke(nearest, stops[nearest], true)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!dragging) {
                    // Direct tap on ruler jumps cleanly toward tapped stop
                    val targetFloat = ((event.x - width * 0.5f) + scrollOffsetPx) / stepSpacingPx
                    val tapped = targetFloat.roundToInt().coerceIn(0, stops.lastIndex)
                    selectedIndex = tapped
                    scrollOffsetPx = tapped * stepSpacingPx
                    if (tapped != lastReportedIdx) {
                        lastReportedIdx = tapped
                        onStopSelected?.invoke(tapped, stops[tapped], true)
                    } else {
                        onStopSelected?.invoke(tapped, stops[tapped], true)
                    }
                } else {
                    val snapped = (scrollOffsetPx / stepSpacingPx).roundToInt().coerceIn(0, stops.lastIndex)
                    selectedIndex = snapped
                    scrollOffsetPx = snapped * stepSpacingPx
                    if (snapped != lastReportedIdx) {
                        lastReportedIdx = snapped
                        onStopSelected?.invoke(snapped, stops[snapped], true)
                    }
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
