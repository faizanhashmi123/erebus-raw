/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.ui

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/**
 * Enforces non-clipping, whitespace-only wrapping, progressive autosize down to 11 sp,
 * and canonical short-label fallbacks across all cinema controls, sheets, chips, and lists.
 * Also provides the runtime & instrumented view hierarchy audit for text clipping/breaks.
 */
object TextFitHelper {

    const val MIN_READABLE_SP = 11f
    private const val TAG_KEY_FIT_SPEC = -0x45726201

    private data class FitSpec(
        val fullText: String,
        val maxTextSp: Float,
        val minTextSp: Float,
        val maxLines: Int,
        val shortLabel: String?,
        var lastWidthPx: Int = -1
    )

    data class ProgressiveFitResult(
        val text: String,
        val textSizeSp: Float,
        val usedShortLabel: Boolean,
        val fitsWithinMaxLines: Boolean = true
    )

    data class TextFitViolation(
        val screen: String,
        val viewDesc: String,
        val text: String,
        val reason: String
    ) {
        override fun toString(): String = "[$screen] $viewDesc (\"${text.take(40)}\"): $reason"
    }

    /**
     * Canonical short-label fallback table used ONLY after wrapping at spaces and autosize down to 11 sp
     * still cannot fit the full label inside available width.
     */
    private val SHORT_LABEL_TABLE: Map<String, String> = mapOf(
        "shutter angle" to "Shutter",
        "shutter speed" to "Shutter",
        "white balance" to "WB",
        "exposure index" to "EI",
        "frame rate" to "FPS",
        "lock orientation" to "Orientation",
        "monitor as rec.709" to "Mon Rec.709",
        "monitor rec.709" to "Rec.709",
        "lossless raw compression" to "Lossless RAW",
        "crop framing & recording" to "Crop framing",
        "crop preset (non-destructive)" to "Crop preset",
        "sensor crop mode" to "Sensor crop",
        "record synced audio (oboe 48khz)" to "Audio (Oboe)",
        "audio input device" to "Audio input",
        "shutter & dial click sound" to "UI sounds",
        "optical stabilization (ois)" to "OIS",
        "gyroflow .gcsv recording" to "Gyro (.gcsv)",
        "diagnostics & run self-test" to "Diagnostics",
        "clip browser & cinemadng export" to "Clip browser",
        "export rotating logs" to "Export logs",
        "run storage speed test" to "Disk speed",
        "save look / camera preset" to "Save preset",
        "load / delete saved preset" to "Load preset",
        "import custom .cube lut" to "Import LUT",
        "90% action safe area" to "Safe area",
        "zebras threshold" to "Zebras",
        "false colour" to "False",
        "histogram" to "Hist",
        "waveform" to "Wave",
        "peaking" to "Peak",
        "magnify" to "Mag",
        "run self-test" to "Self-Test",
        "export report" to "Report",
        "export logs" to "Logs",
        "raw photo burst" to "Burst",
        "raw photo 2s timer" to "2s Timer",
        "log video encoder" to "LOG Encoder",
        "log / color profile" to "Log profile",
        "benchmark" to "Run",
        "on (non-realtime warn)" to "ON (WARN)"
    )

    @JvmStatic
    fun shortLabelFor(label: String): String? {
        val key = label.trim().lowercase()
        return SHORT_LABEL_TABLE[key]
    }

    @JvmStatic
    @android.annotation.SuppressLint("WrongConstant")
    fun enforceNoMidWordCut(tv: TextView) {
        if (tv.hyphenationFrequency != Layout.HYPHENATION_FREQUENCY_NONE) {
            tv.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        }
        val targetStrategy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            LineBreaker.BREAK_STRATEGY_SIMPLE
        } else {
            @Suppress("DEPRECATION")
            Layout.BREAK_STRATEGY_SIMPLE
        }
        if (tv.breakStrategy != targetStrategy) {
            @Suppress("WrongConstant")
            tv.breakStrategy = targetStrategy
        }
        if (tv.ellipsize != null) {
            tv.ellipsize = null
        }
    }

    @JvmStatic
    fun computeProgressiveFit(
        fullText: String,
        availableWidthPx: Float,
        scaledDensity: Float,
        maxTextSp: Float,
        minTextSp: Float = MIN_READABLE_SP,
        maxLines: Int = 2,
        shortLabel: String? = null,
        measureTextPx: (String, Float) -> Float
    ): ProgressiveFitResult {
        val clampedMin = minTextSp.coerceAtMost(maxTextSp)
        if (availableWidthPx <= 0f || fullText.isEmpty() || scaledDensity <= 0f) {
            return ProgressiveFitResult(fullText, maxTextSp, false)
        }

        fun fitsCleanly(candidate: String, sp: Float): Boolean {
            val textPx = sp * scaledDensity
            val tokens = candidate.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return true
            val spacePx = measureTextPx(" ", textPx)
            var linesUsed = 1
            var lineW = 0f
            for (token in tokens) {
                val tw = measureTextPx(token, textPx)
                if (tw > availableWidthPx + 0.5f) {
                    return false
                }
                if (lineW == 0f) {
                    lineW = tw
                } else if (lineW + spacePx + tw <= availableWidthPx + 0.5f) {
                    lineW += spacePx + tw
                } else {
                    linesUsed += 1
                    if (linesUsed > maxLines) {
                        return false
                    }
                    lineW = tw
                }
            }
            return true
        }

        // 1. Try wrapping at spaces only at the nominal font size
        if (fitsCleanly(fullText, maxTextSp)) {
            return ProgressiveFitResult(fullText, maxTextSp, false)
        }

        // 2. Autosize step-down to 11 sp
        var sp = maxTextSp - 0.5f
        while (sp >= clampedMin - 0.01f) {
            val s = sp.coerceAtLeast(clampedMin)
            if (fitsCleanly(fullText, s)) {
                return ProgressiveFitResult(fullText, s, false)
            }
            sp -= 0.5f
        }

        // 3. Fallback to short label table and repeat steps 1 & 2
        val fallback = shortLabel ?: shortLabelFor(fullText)
        if (!fallback.isNullOrBlank() && !fallback.equals(fullText, ignoreCase = false)) {
            if (fitsCleanly(fallback, maxTextSp)) {
                return ProgressiveFitResult(fallback, maxTextSp, true, true)
            }
            var s2 = maxTextSp - 0.5f
            while (s2 >= clampedMin - 0.01f) {
                val s = s2.coerceAtLeast(clampedMin)
                if (fitsCleanly(fallback, s)) {
                    return ProgressiveFitResult(fallback, s, true, true)
                }
                s2 -= 0.5f
            }
            return ProgressiveFitResult(fallback, clampedMin, true, false)
        }

        return ProgressiveFitResult(fullText, clampedMin, false, false)
    }

    @JvmStatic
    @JvmOverloads
    fun applyProgressiveFit(
        tv: TextView,
        availableWidthPx: Int,
        fullText: String,
        maxTextSp: Float,
        minTextSp: Float = MIN_READABLE_SP,
        maxLines: Int = 2,
        shortLabel: String? = null
    ) {
        enforceNoMidWordCut(tv)
        val contentW = (availableWidthPx - tv.compoundPaddingLeft - tv.compoundPaddingRight).toFloat()
        if (contentW <= 0f) {
            if (tv.maxLines != maxLines) {
                tv.isSingleLine = false
                tv.maxLines = maxLines
            }
            if (tv.text.toString() != fullText) {
                tv.text = fullText
            }
            return
        }
        val paint = Paint(tv.paint)
        val dm = tv.resources.displayMetrics
        val scaledDensity = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, dm)
        val res = computeProgressiveFit(
            fullText = fullText,
            availableWidthPx = contentW,
            scaledDensity = scaledDensity,
            maxTextSp = maxTextSp,
            minTextSp = minTextSp,
            maxLines = maxLines,
            shortLabel = shortLabel
        ) { sample, px ->
            paint.textSize = px
            paint.measureText(sample)
        }
        // Step (1): never clip wrapped lines when a label needs extra lines to wrap at spaces cleanly.
        val effectiveMaxLines = if (res.fitsWithinMaxLines) maxLines else Int.MAX_VALUE
        if (tv.maxLines != effectiveMaxLines) {
            tv.isSingleLine = false
            tv.maxLines = effectiveMaxLines
        }
        val currentSp = tv.textSize / scaledDensity
        if (kotlin.math.abs(currentSp - res.textSizeSp) > 0.1f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, res.textSizeSp)
        }
        if (tv.text.toString() != res.text) {
            tv.text = res.text
        }
    }

    @JvmStatic
    @JvmOverloads
    fun fitWhenLaidOut(
        tv: TextView,
        fullText: String,
        maxTextSp: Float,
        minTextSp: Float = MIN_READABLE_SP,
        maxLines: Int = 2,
        shortLabel: String? = null
    ) {
        enforceNoMidWordCut(tv)
        if (tv.maxLines != maxLines) {
            tv.isSingleLine = false
            tv.maxLines = maxLines
        }

        val spec = FitSpec(fullText, maxTextSp, minTextSp, maxLines, shortLabel)
        val prevTag = tv.getTag(TAG_KEY_FIT_SPEC)
        tv.setTag(TAG_KEY_FIT_SPEC, spec)

        if (prevTag == null) {
            tv.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
                val cur = v.getTag(TAG_KEY_FIT_SPEC) as? FitSpec ?: return@addOnLayoutChangeListener
                val w = right - left
                if (w > 0 && cur.lastWidthPx != w) {
                    cur.lastWidthPx = w
                    v.post {
                        val latest = v.getTag(TAG_KEY_FIT_SPEC) as? FitSpec ?: return@post
                        applyProgressiveFit(
                            tv = v as TextView,
                            availableWidthPx = v.width,
                            fullText = latest.fullText,
                            maxTextSp = latest.maxTextSp,
                            minTextSp = latest.minTextSp,
                            maxLines = latest.maxLines,
                            shortLabel = latest.shortLabel
                        )
                    }
                }
            }
        }

        if (tv.width > 0) {
            spec.lastWidthPx = tv.width
            applyProgressiveFit(tv, tv.width, fullText, maxTextSp, minTextSp, maxLines, shortLabel)
        } else if (tv.text.toString() != fullText) {
            tv.text = fullText
        }
    }

    /**
     * Audits every visible TextView in [root] for:
     * 1. ellipsisCount > 0 on any line
     * 2. Mid-word / non-whitespace line break
     * 3. Text extending beyond TextView content bounds or non-scrolling ancestor bounds
     */
    @JvmStatic
    @JvmOverloads
    fun auditViewHierarchy(
        screenLabel: String,
        root: View,
        ignoredTextIds: Set<Int> = emptySet()
    ): List<TextFitViolation> {
        val violations = mutableListOf<TextFitViolation>()
        val rootRect = rectInWindow(root)
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val v = stack.removeFirst()
            if (v.visibility != View.VISIBLE || !v.isShown) continue
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    stack.addLast(v.getChildAt(i))
                }
            }
            if (v is TextView && v.id !in ignoredTextIds) {
                val rawText = v.text?.toString().orEmpty()
                if (rawText.isEmpty()) continue
                val desc = buildViewDesc(v)
                val layout = v.layout
                if (v.width <= 0 || v.height <= 0 || layout == null) {
                    violations += TextFitViolation(
                        screenLabel,
                        desc,
                        rawText,
                        "Visible TextView not laid out properly (w=${v.width}, h=${v.height}, layout=${layout != null})"
                    )
                    continue
                }

                // 1. Check ellipsis
                for (line in 0 until layout.lineCount) {
                    val ell = layout.getEllipsisCount(line)
                    if (ell > 0) {
                        violations += TextFitViolation(
                            screenLabel,
                            desc,
                            rawText,
                            "Line $line has ellipsisCount=$ell"
                        )
                    }
                }

                // 2. Check line breaks fall strictly on whitespace
                val displayed = layout.text
                for (line in 0 until layout.lineCount - 1) {
                    val end = layout.getLineEnd(line)
                    if (end in 1 until displayed.length) {
                        val cBefore = displayed[end - 1]
                        val cAt = displayed[end]
                        if (!cBefore.isWhitespace() && !cAt.isWhitespace()) {
                            violations += TextFitViolation(
                                screenLabel,
                                desc,
                                rawText,
                                "Mid-word/non-whitespace line break after line $line at offset $end between '$cBefore' and '$cAt'"
                            )
                        }
                    }
                }

                // 3. Check text content fits inside TextView box (use getLineMax so trailing wrap spaces don't count)
                val availW = (v.width - v.compoundPaddingLeft - v.compoundPaddingRight).coerceAtLeast(0)
                val availH = (v.height - v.compoundPaddingTop - v.compoundPaddingBottom).coerceAtLeast(0)
                var maxLineW = 0f
                for (l in 0 until layout.lineCount) {
                    maxLineW = maxOf(maxLineW, layout.getLineMax(l))
                }
                if (maxLineW > availW + 2.5f) {
                    violations += TextFitViolation(
                        screenLabel,
                        desc,
                        rawText,
                        "Text width ${maxLineW.roundToInt()}px exceeds TextView content width ${availW}px"
                    )
                }
                val scrollableSelf = v.movementMethod != null || v.isVerticalScrollBarEnabled
                if (!scrollableSelf && layout.height > availH + 3) {
                    violations += TextFitViolation(
                        screenLabel,
                        desc,
                        rawText,
                        "Text layout height ${layout.height}px exceeds TextView content height ${availH}px"
                    )
                }

                // 4. Check view stays inside non-scrolling ancestors (and screen root)
                val vRect = rectInWindow(v)
                var anc: View? = v.parent as? View
                var insideHScroll = false
                var insideVScroll = false
                while (anc != null) {
                    val hScroll = isHorizontallyScrollable(anc)
                    val vScroll = isVerticallyScrollable(anc)
                    if (hScroll) insideHScroll = true
                    if (vScroll) insideVScroll = true

                    val aRect = rectInWindow(anc)
                    if (!hScroll && !insideHScroll) {
                        if (vRect.left < aRect.left - 2 || vRect.right > aRect.right + 2) {
                            violations += TextFitViolation(
                                screenLabel,
                                desc,
                                rawText,
                                "View horizontally outside ancestor ${buildViewDesc(anc)}: view=[${vRect.left},${vRect.right}] anc=[${aRect.left},${aRect.right}]"
                            )
                            break
                        }
                    }
                    if (!vScroll && !insideVScroll) {
                        if (vRect.top < aRect.top - 2 || vRect.bottom > aRect.bottom + 2) {
                            violations += TextFitViolation(
                                screenLabel,
                                desc,
                                rawText,
                                "View vertically outside ancestor ${buildViewDesc(anc)}: view=[${vRect.top},${vRect.bottom}] anc=[${aRect.top},${aRect.bottom}]"
                            )
                            break
                        }
                    }
                    if (anc === root) break
                    anc = anc.parent as? View
                }

                // Also verify against root bounds along non-scrolled axes
                if (!insideHScroll && (vRect.left < rootRect.left - 2 || vRect.right > rootRect.right + 2)) {
                    violations += TextFitViolation(
                        screenLabel,
                        desc,
                        rawText,
                        "View outside screen horizontally: view=[${vRect.left},${vRect.right}] screen=[${rootRect.left},${rootRect.right}]"
                    )
                }
                if (!insideVScroll && (vRect.top < rootRect.top - 2 || vRect.bottom > rootRect.bottom + 2)) {
                    violations += TextFitViolation(
                        screenLabel,
                        desc,
                        rawText,
                        "View outside screen vertically: view=[${vRect.top},${vRect.bottom}] screen=[${rootRect.top},${rootRect.bottom}]"
                    )
                }
            }
        }
        return violations
    }

    private fun isHorizontallyScrollable(v: View): Boolean {
        if (v is HorizontalScrollView) return true
        if (v is RecyclerView) {
            val lm = v.layoutManager as? LinearLayoutManager
            return lm != null && lm.orientation == RecyclerView.HORIZONTAL
        }
        return false
    }

    private fun isVerticallyScrollable(v: View): Boolean {
        if (v is ScrollView || v is NestedScrollView || v is android.widget.ListView) return true
        if (v is RecyclerView) {
            val lm = v.layoutManager as? LinearLayoutManager
            return lm == null || lm.orientation == RecyclerView.VERTICAL
        }
        return false
    }

    private fun rectInWindow(v: View): Rect {
        val loc = IntArray(2)
        v.getLocationInWindow(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    private fun buildViewDesc(v: View): String {
        val idName = if (v.id != View.NO_ID) {
            runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull() ?: "#${v.id}"
        } else "no-id"
        return "${v.javaClass.simpleName}($idName)"
    }
}
