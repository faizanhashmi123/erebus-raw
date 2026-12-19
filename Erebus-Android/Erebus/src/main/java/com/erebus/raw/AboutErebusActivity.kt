/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.erebus.raw.ui.TextFitHelper

/**
 * In-app About & Feature Guide screen explaining Erebus RAW's purpose,
 * each major capability, what it is for, and the best way to use it,
 * paired with vector graphic icons and live animated visual diagrams.
 */
class AboutErebusActivity : AppCompatActivity() {

    private data class FeatureGuideItem(
        val iconRes: Int,
        val title: String,
        val badge: String,
        val whatItDoes: String,
        val bestWayToUse: String,
        val animStyle: Int
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val bgBlack = ContextCompat.getColor(this, R.color.erebus_bg)
        val panelBg = ContextCompat.getColor(this, R.color.erebus_panel)
        val textPrimary = ContextCompat.getColor(this, R.color.erebus_text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.erebus_text_secondary)
        val amber = ContextCompat.getColor(this, R.color.erebus_amber)
        val recRed = ContextCompat.getColor(this, R.color.erebus_red)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgBlack)
            fitsSystemWindows = true
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10f * d).toInt(), (10f * d).toInt(), pad, (10f * d).toInt())
            setBackgroundColor(panelBg)
        }
        val backBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_erebus_chevron_up)
            rotation = -90f
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Back"
            imageTintList = android.content.res.ColorStateList.valueOf(textPrimary)
            val sz = (44f * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setOnClickListener { finish() }
        }
        val headerTitle = TextView(this).apply {
            text = "ABOUT EREBUS RAW"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.14f
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding((8f * d).toInt(), 0, 0, 0)
        }
        val versionPill = TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} · GPL-3.0"
            setTextColor(amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            TextFitHelper.enforceNoMidWordCut(this)
        }
        topBar.addView(backBtn)
        topBar.addView(headerTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(versionPill)
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, (28f * d).toInt())
        }

        // Hero Banner: Eclipse graphic + Application Purpose Summary
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_erebus_panel)
            setPadding(pad, (18f * d).toInt(), pad, (18f * d).toInt())
        }
        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logoBadgeView = ImageView(this).apply {
            setImageResource(R.drawable.ic_erebus_logo_badge)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Erebus RAW logo"
            val sz = (64f * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = (14f * d).toInt() }
        }
        val heroLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val wordmark = TextView(this).apply {
            text = "EREBUS"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.28f
            TextFitHelper.enforceNoMidWordCut(this)
        }
        val subtitle = TextView(this).apply {
            text = "RAW Cinema & Still Photography Camera"
            setTextColor(amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            TextFitHelper.enforceNoMidWordCut(this)
        }
        heroLabels.addView(wordmark)
        heroLabels.addView(subtitle)
        heroTop.addView(logoBadgeView)
        heroTop.addView(heroLabels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        heroCard.addView(heroTop)

        val purposeText = TextView(this).apply {
            text = "Erebus captures direct Bayer sensor data with zero forced sharpening, zero baked-in noise reduction, and deterministic exposure, colour, and motion workflows. Built for filmmakers and photographers who want clean RAW DNGs, 10-bit Log video, and accurate CinemaDNG / MLV post-production."
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(4f * d, 1f)
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding(0, (12f * d).toInt(), 0, 0)
        }
        heroCard.addView(purposeText)
        body.addView(heroCard)

        val sectionLabel = TextView(this).apply {
            text = "FEATURES & BEST PRACTICES"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.12f
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding((4f * d).toInt(), (18f * d).toInt(), 0, (10f * d).toInt())
        }
        body.addView(sectionLabel)

        val items = listOf(
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_aspect,
                title = "RAW PHOTO & 12 MP+ Merge",
                badge = "STILLS",
                whatItDoes = "Captures uncompressed 16-bit Bayer DNGs, multi-shot bursts, or multi-frame 12 MP+ merges (low-noise Bayer & Shasta HDR with edge-aware tone mapping).",
                bestWayToUse = "Use 12 MP for fast single shots, or 12 MP+ (with HDR on) for clean shadows, protected highlights, and natural portraits.",
                animStyle = 0
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_clips,
                title = "RAW VIDEO (CinemaDNG & MLV)",
                badge = "CINEMA RAW",
                whatItDoes = "Writes crash-safe RAW sensor streams (High uncompressed, Medium lossless, Low 2x2 binned) with synced Oboe audio.",
                bestWayToUse = "Shoot Medium for the best storage-to-quality balance, then export CinemaDNG or .MLV from the Clip Browser.",
                animStyle = 1
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_log,
                title = "LOG VIDEO (10-bit Hardware)",
                badge = "10-BIT LOG",
                whatItDoes = "Transforms RAW sensor frames on the GPU through LogC3, S-Log3, V-Log, Film Gen5, Apple Log, and more into 10-bit HEVC MP4 (Full Sensor, 4K, or 1080p up to 60 fps).",
                bestWayToUse = "Keep Monitor as Rec.709 ON while filming so the preview looks natural while the saved MP4 keeps full Log latitude.",
                animStyle = 2
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_look,
                title = "QUICK SHARE (4K HDR HLG & SDR)",
                badge = "QUICK SHARE",
                whatItDoes = "Processes RAW sensor frames through GPU local tone mapping, AgX SDR or 10-bit BT.2020 HLG HDR, memory-color sculpting, and -0.5 EV highlight protection.",
                bestWayToUse = "Use HDR (10-bit HLG) with Natural, Rich, or Warm presets for punchy, ready-to-share clips straight to Google Photos or social apps.",
                animStyle = 4
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_fps,
                title = "STANDARD Video (Up to 60 fps)",
                badge = "STANDARD",
                whatItDoes = "Records universally compatible 8-bit H.264 MP4 up to 4K 60 fps with live 35mm film filters or custom .cube LUTs baked directly into the file.",
                bestWayToUse = "Pick 1080p 50/60p for smooth action or 4K 30p with a 35mm film look when you want instant playback anywhere.",
                animStyle = 1
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_exposure,
                title = "Edge Swipes & Manual Controls",
                badge = "CONTROL",
                whatItDoes = "Drag the left viewfinder edge up/down for Auto Brightness (EV), drag the right edge or pinch for smooth 1.0x–5.0x Zoom, or use EI/Shutter/WB/Focus tiles.",
                bestWayToUse = "Swipe the left/right edges one-handed while idle or recording; swipe horizontally in the center to switch modes or long-press any tile to reset.",
                animStyle = 3
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_look,
                title = "GPU Monitoring, Scopes & 3D LUTs",
                badge = "MONITOR",
                whatItDoes = "Renders live GPU Histogram, Waveform, Zebras, Focus Peaking, False Colour, .cube LUTs, and 35mm film filters on preview and rendered exports.",
                bestWayToUse = "Check False Colour or Zebras to protect highlights before recording; RAW sensor files remain non-destructive.",
                animStyle = 4
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_crop,
                title = "Non-Destructive Crop & Gyroflow (.gcsv)",
                badge = "FRAMING",
                whatItDoes = "Applies cinema framing masks (Full, 16:9, 2.39:1, 4:5, 9:16) with optional burn-in, plus nanosecond-synced IMU .gcsv logs.",
                bestWayToUse = "Keep Burn Crop OFF for flexible reframing in post, and load the .gcsv alongside your video in Gyroflow.",
                animStyle = 5
            ),
            FeatureGuideItem(
                iconRes = R.drawable.ic_erebus_info,
                title = "Diagnostics & Rotating Logs",
                badge = "SYSTEM",
                whatItDoes = "Runs hardware capability probes, storage speed benchmarks, a 5s pipeline self-test, and exports rotating diagnostic logs.",
                bestWayToUse = "Run Self-Test after any system update or when troubleshooting a lens, format, or frame rate.",
                animStyle = 6
            )
        )

        items.forEachIndexed { idx, item ->
            val card = buildFeatureCard(this, item, d, textPrimary, textSecondary, amber)
            card.alpha = 0f
            card.translationY = 14f * d
            card.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay((idx * 45L).coerceAtMost(270L))
                .setDuration(120L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10f * d).toInt() }
            body.addView(card, lp)
        }

        // Log & DaVinci Resolve CST Color Space + Gamma Pairing Guide
        val cstCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_erebus_panel)
            setPadding((14f * d).toInt(), (14f * d).toInt(), (14f * d).toInt(), (14f * d).toInt())
        }
        val cstTitle = TextView(this).apply {
            text = "LOG PROFILES · COLOR SPACE + GAMMA (RESOLVE CST)"
            setTextColor(amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding(0, 0, 0, (6f * d).toInt())
        }
        val cstIntro = TextView(this).apply {
            text = "Each Log Look in Erebus applies both the matching Gamut (Color Space) and Log Gamma curve together. In DaVinci Resolve CST, set Input Color Space + Input Gamma to:"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(3f * d, 1f)
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding(0, 0, 0, (10f * d).toInt())
        }
        cstCard.addView(cstTitle)
        cstCard.addView(cstIntro)

        val cstPairs = listOf(
            "LogC3" to "ARRI Wide Gamut 3 + ARRI LogC3",
            "S-Log3" to "Sony S-Gamut3.Cine + Sony S-Log3",
            "V-Log" to "Panasonic V-Gamut + Panasonic V-Log",
            "C-Log3" to "Canon Cinema Gamut + Canon Log 3",
            "F-Log2" to "Rec.2020 + Fujifilm F-Log2",
            "DWG Int" to "DaVinci Wide Gamut + DaVinci Intermediate",
            "Film Gen5" to "Blackmagic Wide Gamut Gen 5 + Film Gen 5",
            "Apple Log" to "Rec.2020 + Apple Log",
            "ACEScct" to "ACES AP1 + ACEScct",
            "HLG" to "Rec.2020 + Rec.2100 HLG",
            "Rec.709 / Linear" to "Rec.709 + Rec.709 / Linear"
        )
        cstPairs.forEach { (lookName, mapping) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (3f * d).toInt(), 0, (3f * d).toInt())
            }
            val left = TextView(this).apply {
                text = lookName
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                TextFitHelper.enforceNoMidWordCut(this)
                setPadding(0, 0, (10f * d).toInt(), 0)
            }
            val right = TextView(this).apply {
                text = mapping
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                TextFitHelper.enforceNoMidWordCut(this)
            }
            row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.36f))
            row.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.64f))
            cstCard.addView(row)
        }
        val cstLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = (4f * d).toInt()
            bottomMargin = (10f * d).toInt()
        }
        body.addView(cstCard, cstLp)

        // Creator & License Footer
        val creatorBanner = TextView(this).apply {
            text = "Created by Mohammed Faizan Hashmi"
            setTextColor(amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_erebus_pill)
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding(pad, (12f * d).toInt(), pad, (12f * d).toInt())
        }
        val creatorLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = (8f * d).toInt()
            bottomMargin = (10f * d).toInt()
        }
        body.addView(creatorBanner, creatorLp)

        val footer = TextView(this).apply {
            text = "License: GNU GPL-3.0 · See NOTICE for open-source license and attributions."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(3f * d, 1f)
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding((4f * d).toInt(), (4f * d).toInt(), (4f * d).toInt(), 0)
        }
        body.addView(footer)

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        setContentView(root)
    }

    private fun buildFeatureCard(
        context: Context,
        item: FeatureGuideItem,
        d: Float,
        textPrimary: Int,
        textSecondary: Int,
        amber: Int
    ): LinearLayout {
        val pad = (14f * d).toInt()
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_erebus_panel)
            setPadding(pad, pad, pad, pad)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_erebus_pill)
            val boxSz = (42f * d).toInt()
            layoutParams = LinearLayout.LayoutParams(boxSz, boxSz).apply { marginEnd = (12f * d).toInt() }
        }
        val icon = ImageView(context).apply {
            setImageResource(item.iconRes)
            imageTintList = android.content.res.ColorStateList.valueOf(amber)
            val isz = (22f * d).toInt()
            layoutParams = LinearLayout.LayoutParams(isz, isz)
        }
        iconBox.addView(icon)

        // Subtle continuous breathing pulse on each icon so cards feel alive without distracting motion
        ValueAnimator.ofFloat(0.92f, 1.08f).apply {
            duration = 1600L + (item.animStyle * 180L)
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val s = it.animatedValue as Float
                icon.scaleX = s
                icon.scaleY = s
            }
            start()
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val badgeTv = TextView(context).apply {
            text = item.badge
            setTextColor(amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            letterSpacing = 0.1f
            TextFitHelper.enforceNoMidWordCut(this)
        }
        val titleTv = TextView(context).apply {
            text = item.title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            TextFitHelper.enforceNoMidWordCut(this)
        }
        titleCol.addView(badgeTv)
        titleCol.addView(titleTv)

        header.addView(iconBox)
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(header)

        val whatTv = TextView(context).apply {
            text = item.whatItDoes
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(3f * d, 1f)
            TextFitHelper.enforceNoMidWordCut(this)
            setPadding(0, (10f * d).toInt(), 0, (6f * d).toInt())
        }
        val tipTv = TextView(context).apply {
            text = "Best use: ${item.bestWayToUse}"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(3f * d, 1f)
            TextFitHelper.enforceNoMidWordCut(this)
        }
        card.addView(whatTv)
        card.addView(tipTv)
        return card
    }
}

/**
 * Animated monochrome eclipse/aperture graphic for the About header.
 */
private class AboutEclipseGraphicView(
    context: Context,
    private val recRed: Int,
    private val amber: Int
) : View(context) {

    private val d = resources.displayMetrics.density
    private var sweepStart = -90f
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * d
        color = recRed
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * d
        strokeCap = Paint.Cap.ROUND
        color = amber
    }
    private val rect = RectF()

    private val anim = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 4200L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            sweepStart = -90f + (it.animatedValue as Float)
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!anim.isStarted) anim.start()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (anim.isStarted) anim.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 4f * d
        rect.set(pad, pad, width - pad, height - pad)
        if (rect.width() <= 0f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        canvas.drawCircle(cx, cy, rect.width() * 0.5f, discPaint)
        canvas.drawOval(rect, ringPaint)
        canvas.drawArc(rect, sweepStart, 54f, false, arcPaint)
    }
}
