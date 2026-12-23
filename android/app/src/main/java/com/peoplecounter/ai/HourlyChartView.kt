package com.peoplecounter.ai

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Custom native dark-mode grouped bar chart for 24-hour Masuk (Green) vs Keluar (Amber)
 * human counts. Works 100% offline with zero dependencies.
 */
class HourlyChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var data: HourlyBreakdown? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(45, 148, 163, 184)
        strokeWidth = 1.5f
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(148, 163, 184)
        textSize = 24f
    }

    private val masukPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 197, 94)
        style = Paint.Style.FILL
    }

    private val keluarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(245, 158, 11)
        style = Paint.Style.FILL
    }

    private val emptyBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(35, 148, 163, 184)
        style = Paint.Style.FILL
    }

    fun setData(hourly: HourlyBreakdown) {
        data = hourly
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padLeft = 56f
        val padRight = 16f
        val padTop = 20f
        val padBottom = 44f
        val chartW = (w - padLeft - padRight).coerceAtLeast(10f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(10f)

        val hourly = data
        var maxVal = 5
        if (hourly != null) {
            for (hr in 0 until 24) {
                maxVal = max(maxVal, max(hourly.masuk[hr], hourly.keluar[hr]))
            }
        }
        val niceMax = ((maxVal + 4) / 5) * 5

        val steps = 4
        axisTextPaint.textAlign = Paint.Align.RIGHT
        for (i in 0..steps) {
            val frac = i.toFloat() / steps
            val y = padTop + chartH * (1f - frac)
            canvas.drawLine(padLeft, y, w - padRight, y, gridPaint)
            val labelVal = (niceMax * frac).toInt()
            canvas.drawText(labelVal.toString(), padLeft - 10f, y + 8f, axisTextPaint)
        }

        val slotW = chartW / 24f
        val groupW = (slotW * 0.78f).coerceAtLeast(6f)
        val subBarW = (groupW * 0.46f).coerceAtLeast(2.5f)
        val gap = (groupW - subBarW * 2f).coerceAtLeast(1f)
        val groupOffset = (slotW - groupW) * 0.5f

        axisTextPaint.textAlign = Paint.Align.CENTER
        for (hr in 0 until 24) {
            val groupLeft = padLeft + hr * slotW + groupOffset
            val baseY = padTop + chartH

            val m = hourly?.masuk?.get(hr) ?: 0
            val k = hourly?.keluar?.get(hr) ?: 0

            if (m == 0 && k == 0) {
                canvas.drawRect(groupLeft, baseY - 3f, groupLeft + groupW, baseY, emptyBarPaint)
            } else {
                if (m > 0) {
                    val segH = (m.toFloat() / niceMax) * chartH
                    canvas.drawRect(RectF(groupLeft, baseY - segH, groupLeft + subBarW, baseY), masukPaint)
                }
                if (k > 0) {
                    val segH = (k.toFloat() / niceMax) * chartH
                    val kLeft = groupLeft + subBarW + gap
                    canvas.drawRect(RectF(kLeft, baseY - segH, kLeft + subBarW, baseY), keluarPaint)
                }
            }

            if (hr % 3 == 0) {
                val hrLabel = String.format("%02d", hr)
                canvas.drawText(hrLabel, groupLeft + groupW * 0.5f, h - 10f, axisTextPaint)
            }
        }
    }
}
