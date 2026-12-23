package com.peoplecounter.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Log
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders annotated CCTV frames into JPEG bytes for remote MJPEG web streaming.
 * Uses reusable buffers/paints and safe clamping to never crash during live ROI edits.
 */
class FrameAnnotator {

    private val roiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.rgb(100, 116, 139)
    }

    private val roiCornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.rgb(56, 189, 248)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.rgb(6, 182, 212)
    }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val hudBgPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.argb(215, 15, 23, 42)
    }

    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(226, 232, 240)
        textSize = 13f
        typeface = Typeface.MONOSPACE
    }

    private var workBitmap: Bitmap? = null
    private var workCanvas: Canvas? = null
    private val outStream = ByteArrayOutputStream(32 * 1024)
    private val dateFmt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.US)

    @Synchronized
    fun encodeAnnotatedJpeg(
        source: Bitmap,
        tracks: List<TrackedSnapshot>,
        settings: CalibrationSettings,
        fps: Float,
        quality: Int = 55
    ): ByteArray {
        if (source.isRecycled || source.width < 16 || source.height < 16) {
            return renderPlaceholderJpeg("Menunggu bingkai kamera...")
        }
        return try {
            val cfg = settings.sanitized()
            val maxW = 640
            val scale = if (source.width > maxW) maxW.toFloat() / source.width else 1f
            val dstW = (source.width * scale).toInt().coerceAtLeast(160)
            val dstH = (source.height * scale).toInt().coerceAtLeast(120)

            var bmp = workBitmap
            if (bmp == null || bmp.isRecycled || bmp.width != dstW || bmp.height != dstH) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                workBitmap = bmp
                workCanvas = Canvas(bmp)
            }
            val canvas = workCanvas ?: return renderPlaceholderJpeg("Ralat kanvas")
            canvas.drawBitmap(
                source,
                Rect(0, 0, source.width, source.height),
                Rect(0, 0, dstW, dstH),
                null
            )

            val rx1 = (dstW * cfg.roiLeftPct / 100f).coerceIn(0f, dstW.toFloat())
            val ry1 = (dstH * cfg.roiTopPct / 100f).coerceIn(0f, dstH.toFloat())
            val rx2 = (dstW * cfg.roiRightPct / 100f).coerceIn(rx1, dstW.toFloat())
            val ry2 = (dstH * cfg.roiBottomPct / 100f).coerceIn(ry1, dstH.toFloat())

            if (cfg.showRoi) {
                canvas.drawRect(rx1, ry1, rx2, ry2, roiPaint)
                val cLen = 14f
                canvas.drawLine(rx1, ry1, (rx1 + cLen).coerceAtMost(rx2), ry1, roiCornerPaint)
                canvas.drawLine(rx1, ry1, rx1, (ry1 + cLen).coerceAtMost(ry2), roiCornerPaint)
                canvas.drawLine((rx2 - cLen).coerceAtLeast(rx1), ry2, rx2, ry2, roiCornerPaint)
                canvas.drawLine(rx2, (ry2 - cLen).coerceAtLeast(ry1), rx2, ry2, roiCornerPaint)

                textPaint.color = Color.rgb(148, 163, 184)
                canvas.drawText("ZON ROI", rx1 + 6f, (ry1 + 16f).coerceIn(38f, dstH - 6f), textPaint)

                textPaint.color = Color.rgb(34, 211, 238)
                if (cfg.lineOrientation == "vertical") {
                    val lineX = (dstW * cfg.linePosPct / 100f).coerceIn(0f, dstW.toFloat())
                    canvas.drawLine(lineX, ry1, lineX, ry2, linePaint)
                    val hint = if (cfg.invertDirection) "MASUK <- | KELUAR ->" else "MASUK -> | KELUAR <-"
                    canvas.drawText(
                        hint,
                        (lineX - 70f).coerceIn(6f, (dstW - 165f).coerceAtLeast(6f)),
                        (ry1 + 32f).coerceIn(42f, dstH - 6f),
                        textPaint
                    )
                } else {
                    val lineY = (dstH * cfg.linePosPct / 100f).coerceIn(0f, dstH.toFloat())
                    canvas.drawLine(rx1, lineY, rx2, lineY, linePaint)
                    val hint = if (cfg.invertDirection) "MASUK ^ | KELUAR v" else "MASUK v | KELUAR ^"
                    canvas.drawText(
                        "GARISAN ($hint)",
                        rx1 + 6f,
                        (lineY - 6f).coerceIn(38f, dstH - 6f),
                        textPaint
                    )
                }
            }

            var activeVisible = 0
            if (cfg.showBoxes) {
                for (track in tracks) {
                    if (track.disappeared > 3) continue
                    activeVisible++
                    val x1 = (track.x1 * dstW).coerceIn(0f, dstW.toFloat())
                    val y1 = (track.y1 * dstH).coerceIn(0f, dstH.toFloat())
                    val x2 = (track.x2 * dstW).coerceIn(x1, dstW.toFloat())
                    val y2 = (track.y2 * dstH).coerceIn(y1, dstH.toFloat())
                    val cx = (track.cx * dstW).coerceIn(0f, dstW.toFloat())
                    val cy = (track.cy * dstH).coerceIn(0f, dstH.toFloat())

                    val color = colorForDirection(track.crossedDirection)
                    boxPaint.color = color
                    boxPaint.strokeWidth = if (track.counted) 3f else 2f
                    canvas.drawRect(x1, y1, x2, y2, boxPaint)

                    fillPaint.color = color
                    canvas.drawCircle(cx, cy, 4f, fillPaint)

                    val tag = "${track.label} #${track.objectId} ${(track.confidence * 100).toInt()}%"
                    val tw = textPaint.measureText(tag)
                    val tagBottom = y1.coerceIn(44f, dstH.toFloat())
                    canvas.drawRect(
                        RectF(x1, tagBottom - 18f, (x1 + tw + 10f).coerceAtMost(dstW.toFloat()), tagBottom),
                        fillPaint
                    )
                    textPaint.color = Color.rgb(15, 23, 42)
                    canvas.drawText(tag, x1 + 5f, tagBottom - 4f, textPaint)
                }
            } else {
                activeVisible = tracks.count { it.disappeared <= 3 }
            }

            canvas.drawRect(0f, 0f, dstW.toFloat(), 26f, hudBgPaint)
            val hud = String.format(
                Locale.US,
                "CAM-ANDROID PEOPLE | %s | %.1f FPS | %d ORANG",
                dateFmt.format(Date()),
                fps,
                activeVisible
            )
            canvas.drawText(hud, 10f, 17f, hudTextPaint)

            outStream.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 85), outStream)
            outStream.toByteArray()
        } catch (t: Throwable) {
            Log.e(TAG, "encodeAnnotatedJpeg failed", t)
            renderPlaceholderJpeg("Memproses bingkai...")
        }
    }

    fun renderPlaceholderJpeg(message: String): ByteArray {
        val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(11, 17, 32))
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(241, 245, 249)
            textSize = 24f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(148, 163, 184)
            textSize = 16f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("SMART PEOPLE AI — ANDROID CAM", 320f, 165f, titlePaint)
        canvas.drawText(message, 320f, 200f, subPaint)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    companion object {
        private const val TAG = "FrameAnnotator"

        fun colorForDirection(direction: String?): Int = when (direction) {
            DirectionTypes.MASUK -> Color.rgb(34, 197, 94)    // Green
            DirectionTypes.KELUAR -> Color.rgb(245, 158, 11)  // Amber
            else -> Color.rgb(6, 182, 212)                    // Cyan
        }
    }
}
