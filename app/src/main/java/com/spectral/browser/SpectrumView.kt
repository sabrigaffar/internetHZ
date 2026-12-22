package com.spectral.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

class SpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var levels = FloatArray(32) { 0.03f }
    private var isLocked = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF09101D.toInt()
    }
    private val barPaintIdle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00D4FF.toInt()
    }
    private val barPaintLocked = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF10B981.toInt()
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1E293B.toInt()
        strokeWidth = 2f
    }
    private val rect = RectF()

    fun updateLevels(newLevels: FloatArray, locked: Boolean) {
        if (levels.size != newLevels.size && newLevels.isNotEmpty()) {
            levels = FloatArray(newLevels.size) { 0.03f }
        }
        val n = min(levels.size, newLevels.size)
        for (i in 0 until n) {
            levels[i] = max(0.03f, min(1.0f, newLevels[i]))
        }
        isLocked = locked
        postInvalidate()
    }

    fun clearLevels() {
        for (i in levels.indices) levels[i] = 0.03f
        isLocked = false
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 18f, 18f, bgPaint)

        canvas.drawLine(12f, h * 0.5f, w - 12f, h * 0.5f, gridPaint)

        val padX = 12f
        val padY = 10f
        val usableW = w - padX * 2f
        val usableH = h - padY * 2f
        val count = max(1, levels.size)
        val slotW = usableW / count
        val barW = max(3f, slotW * 0.68f)
        val paint = if (isLocked) barPaintLocked else barPaintIdle

        for (i in 0 until count) {
            val left = padX + i * slotW + (slotW - barW) * 0.5f
            val barH = max(6f, usableH * levels[i])
            val top = h - padY - barH
            rect.set(left, top, left + barW, h - padY)
            canvas.drawRoundRect(rect, 5f, 5f, paint)
        }
    }
}
