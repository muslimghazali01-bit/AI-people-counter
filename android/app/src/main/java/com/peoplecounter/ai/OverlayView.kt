package com.peoplecounter.ai

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.Log
import android.view.View

/**
 * Thread-safe, GPU-safe live overlay drawn over CameraX PreviewView (ScaleType.FIT_CENTER).
 * Supports both horizontal (Atas/Bawah) and vertical (Kiri/Kanan) counting lines with clear
 * Masuk / Keluar directional labels and color-coded person bounding boxes.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class TrackFrame(
        val tracks: List<TrackedSnapshot> = emptyList(),
        val frameWidth: Int = 640,
        val frameHeight: Int = 360
    )

    @Volatile
    private var trackFrame: TrackFrame = TrackFrame()

    @Volatile
    private var settings: CalibrationSettings = CalibrationSettings()

    private val roiStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.argb(185, 148, 163, 184)
    }

    private val roiCornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(56, 189, 248)
    }

    private val roiShadePaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.argb(80, 2, 6, 23)
    }

    private val lineGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f
        color = Color.argb(70, 6, 182, 212)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.rgb(34, 211, 238)
    }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val smallTagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 22f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val tmpRect = RectF()

    fun updateTracks(newTracks: List<TrackedSnapshot>, srcWidth: Int, srcHeight: Int) {
        val w = if (srcWidth > 0) srcWidth else trackFrame.frameWidth
        val h = if (srcHeight > 0) srcHeight else trackFrame.frameHeight
        trackFrame = TrackFrame(newTracks, w, h)
        postInvalidate()
    }

    fun updateSettings(newSettings: CalibrationSettings) {
        settings = newSettings.sanitized()
        postInvalidate()
    }

    private fun computeFittedRect(frameW: Int, frameH: Int): RectF {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return RectF(0f, 0f, vw, vh)

        val videoAspect = frameW.toFloat() / frameH.toFloat().coerceAtLeast(1f)
        val viewAspect = vw / vh

        return if (videoAspect > viewAspect) {
            val fittedH = vw / videoAspect
            val top = (vh - fittedH) * 0.5f
            RectF(0f, top, vw, top + fittedH)
        } else {
            val fittedW = vh * videoAspect
            val left = (vw - fittedW) * 0.5f
            RectF(left, 0f, left + fittedW, vh)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            val tf = trackFrame
            val cfg = settings
            val img = computeFittedRect(tf.frameWidth, tf.frameHeight)
            val iw = img.width()
            val ih = img.height()
            if (iw <= 4f || ih <= 4f) return

            val rx1 = (img.left + iw * cfg.roiLeftPct / 100f).coerceIn(img.left, img.right)
            val ry1 = (img.top + ih * cfg.roiTopPct / 100f).coerceIn(img.top, img.bottom)
            val rx2 = (img.left + iw * cfg.roiRightPct / 100f).coerceIn(rx1, img.right)
            val ry2 = (img.top + ih * cfg.roiBottomPct / 100f).coerceIn(ry1, img.bottom)

            if (cfg.showRoi) {
                if (ry1 > img.top) canvas.drawRect(img.left, img.top, img.right, ry1, roiShadePaint)
                if (ry2 < img.bottom) canvas.drawRect(img.left, ry2, img.right, img.bottom, roiShadePaint)
                if (rx1 > img.left) canvas.drawRect(img.left, ry1, rx1, ry2, roiShadePaint)
                if (rx2 < img.right) canvas.drawRect(rx2, ry1, img.right, ry2, roiShadePaint)

                canvas.drawRect(rx1, ry1, rx2, ry2, roiStrokePaint)
                drawCornerBrackets(canvas, rx1, ry1, rx2, ry2)

                smallTagPaint.color = Color.rgb(203, 213, 225)
                val roiLabelY = (ry1 + 26f).coerceIn(img.top + 24f, (ry2 - 6f).coerceAtLeast(img.top + 24f))
                canvas.drawText("ZON ROI", rx1 + 10f, roiLabelY, smallTagPaint)

                smallTagPaint.color = Color.rgb(34, 211, 238)
                if (cfg.lineOrientation == "vertical") {
                    val lineX = (img.left + iw * cfg.linePosPct / 100f).coerceIn(img.left, img.right)
                    canvas.drawLine(lineX, ry1, lineX, ry2, lineGlowPaint)
                    canvas.drawLine(lineX, ry1, lineX, ry2, linePaint)
                    val hint = if (cfg.invertDirection) "MASUK ← | KELUAR →" else "MASUK → | KELUAR ←"
                    val labelX = (lineX - 90f).coerceIn(img.left + 8f, (img.right - 220f).coerceAtLeast(img.left + 8f))
                    val labelY = (ry1 + 52f).coerceIn(img.top + 30f, img.bottom - 10f)
                    canvas.drawText(hint, labelX, labelY, smallTagPaint)
                } else {
                    val lineY = (img.top + ih * cfg.linePosPct / 100f).coerceIn(img.top, img.bottom)
                    canvas.drawLine(rx1, lineY, rx2, lineY, lineGlowPaint)
                    canvas.drawLine(rx1, lineY, rx2, lineY, linePaint)
                    val hint = if (cfg.invertDirection) "MASUK ↑ | KELUAR ↓" else "MASUK ↓ | KELUAR ↑"
                    val lineLabelY = (lineY - 10f).coerceIn(img.top + 26f, img.bottom - 8f)
                    canvas.drawText(hint, rx1 + 10f, lineLabelY, smallTagPaint)
                }
            }

            if (cfg.showBoxes) {
                for (track in tf.tracks) {
                    if (track.disappeared > 3) continue
                    val x1 = (img.left + track.x1 * iw).coerceIn(img.left, img.right)
                    val y1 = (img.top + track.y1 * ih).coerceIn(img.top, img.bottom)
                    val x2 = (img.left + track.x2 * iw).coerceIn(x1, img.right)
                    val y2 = (img.top + track.y2 * ih).coerceIn(y1, img.bottom)
                    val cx = (img.left + track.cx * iw).coerceIn(img.left, img.right)
                    val cy = (img.top + track.cy * ih).coerceIn(img.top, img.bottom)

                    val color = FrameAnnotator.colorForDirection(track.crossedDirection)
                    boxPaint.color = color
                    boxPaint.strokeWidth = if (track.counted) 5f else 3f
                    tmpRect.set(x1, y1, x2, y2)
                    canvas.drawRoundRect(tmpRect, 8f, 8f, boxPaint)

                    fillPaint.color = color
                    canvas.drawCircle(cx, cy, 5.5f, fillPaint)

                    val tag = "${track.label} #${track.objectId} ${(track.confidence * 100).toInt()}%"
                    val tw = labelTextPaint.measureText(tag)
                    val tagH = 30f
                    val tagBottom = y1.coerceIn(img.top + tagH, img.bottom)
                    tmpRect.set(x1, tagBottom - tagH, (x1 + tw + 16f).coerceAtMost(img.right), tagBottom)
                    canvas.drawRoundRect(tmpRect, 6f, 6f, fillPaint)

                    labelTextPaint.color = Color.rgb(15, 23, 42)
                    canvas.drawText(tag, x1 + 8f, tagBottom - 7f, labelTextPaint)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onDraw error", t)
        }
    }

    private fun drawCornerBrackets(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        val len = ((x2 - x1).coerceAtMost(y2 - y1) * 0.12f).coerceIn(8f, 24f)
        canvas.drawLine(x1, y1, x1 + len, y1, roiCornerPaint)
        canvas.drawLine(x1, y1, x1, y1 + len, roiCornerPaint)
        canvas.drawLine(x2 - len, y1, x2, y1, roiCornerPaint)
        canvas.drawLine(x2, y1, x2, y1 + len, roiCornerPaint)
        canvas.drawLine(x1, y2, x1 + len, y2, roiCornerPaint)
        canvas.drawLine(x1, y2 - len, x1, y2, roiCornerPaint)
        canvas.drawLine(x2 - len, y2, x2, y2, roiCornerPaint)
        canvas.drawLine(x2, y2 - len, x2, y2, roiCornerPaint)
    }

    companion object {
        private const val TAG = "OverlayView"
    }
}
