package com.spectral.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

class ProbeSnrView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var bandNames = arrayOf("0.3-2k", "2-5k", "5-8k", "8-12k", "12-16k", "16-20k")
    private var snrValues = FloatArray(6) { 0f }
    private var hasData = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF09101D.toInt() }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1E293B.toInt()
        strokeWidth = 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF94A3B8.toInt()
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }
    private val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF1F5F9.toInt()
        textSize = 26f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun setBandSnrs(snrs: FloatArray) {
        for (i in 0 until min(6, snrs.size)) {
            snrValues[i] = snrs[i]
        }
        hasData = true
        postInvalidate()
    }

    fun reset() {
        for (i in snrValues.indices) snrValues[i] = 0f
        hasData = false
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 18f, 18f, bgPaint)

        val topPad = 40f
        val bottomPad = 42f
        val usableH = max(20f, h - topPad - bottomPad)

        // Reference lines at 15 dB and 30 dB (max scale 45 dB)
        val y15 = topPad + usableH * (1f - 15f / 45f)
        val y30 = topPad + usableH * (1f - 30f / 45f)
        canvas.drawLine(14f, y15, w - 14f, y15, gridPaint)
        canvas.drawLine(14f, y30, w - 14f, y30, gridPaint)

        val padX = 16f
        val slotW = (w - padX * 2f) / 6f
        val barW = slotW * 0.58f

        for (i in 0 until 6) {
            val cx = padX + i * slotW + slotW * 0.5f
            val snr = max(0f, min(45f, snrValues[i]))
            val barH = if (hasData) max(6f, usableH * (snr / 45f)) else 6f
            val top = topPad + usableH - barH
            val bottom = topPad + usableH

            barPaint.color = when {
                !hasData -> 0xFF334155.toInt()
                snr >= 28f -> 0xFF10B981.toInt() // 256-QAM green
                snr >= 20f -> 0xFF00D4FF.toInt() // 64-QAM cyan
                snr >= 12f -> 0xFFF59E0B.toInt() // 16-QAM/QPSK amber
                else -> 0xFFEF4444.toInt()       // Weak/Dead red
            }

            rect.set(cx - barW * 0.5f, top, cx + barW * 0.5f, bottom)
            canvas.drawRoundRect(rect, 8f, 8f, barPaint)

            if (hasData) {
                canvas.drawText("${snrValues[i].toInt()}dB", cx, max(28f, top - 8f), valPaint)
            }
            canvas.drawText(bandNames[i], cx, h - 12f, labelPaint)
        }
    }
}
