package com.peoplecounter.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * High-speed on-device TFLite INT8 COCO SSD-MobileNet person detector for Android.
 * Includes IoU Non-Maximum Suppression (NMS) so overlapping boxes of the same person
 * are never double-counted, and strictly clamps ROI bounds for crash-free slider edits.
 */
class TFLitePersonDetector(context: Context, numThreads: Int = 4) {

    private var interpreter: Interpreter? = null
    private val labels: List<String>
    private var inputWidth = 300
    private var inputHeight = 300
    private var isFloatModel = false
    private var maxDetections = DEFAULT_MAX_DETECTIONS

    private var inputBuffer: ByteBuffer
    private var scaledBitmap: Bitmap
    private var scaledCanvas: Canvas
    private var intPixels: IntArray

    private var outputLocations: Array<Array<FloatArray>>
    private var outputClasses: Array<FloatArray>
    private var outputScores: Array<FloatArray>
    private var numDetections = FloatArray(1)

    @Volatile
    private var closed = false

    var backendName: String = "TFLite INT8"
        private set

    init {
        labels = loadLabels(context)
        try {
            val model = loadModelFile(context, MODEL_FILE)
            val options = Interpreter.Options().apply {
                setNumThreads(numThreads)
                setUseXNNPACK(true)
            }
            val interp = Interpreter(model, options)
            val inputTensor = interp.getInputTensor(0)
            val shape = inputTensor.shape() // [1, H, W, 3]
            if (shape.size >= 3) {
                inputHeight = shape[1].coerceAtLeast(64)
                inputWidth = shape[2].coerceAtLeast(64)
            }
            isFloatModel = inputTensor.dataType() == DataType.FLOAT32

            val outShape = interp.getOutputTensor(0).shape() // [1, N, 4]
            if (outShape.size >= 2 && outShape[1] > 0) {
                maxDetections = outShape[1]
            }

            interpreter = interp
            backendName = if (isFloatModel) "TFLite FP32 (XNNPACK)" else "TFLite INT8 (XNNPACK)"
            Log.i(TAG, "Loaded $MODEL_FILE (${inputWidth}x${inputHeight}, maxDet=$maxDetections, float=$isFloatModel)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize TFLite interpreter", t)
            backendName = "TFLite Error"
        }

        val bytesPerChannel = if (isFloatModel) 4 else 1
        inputBuffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * bytesPerChannel)
            .order(ByteOrder.nativeOrder())
        scaledBitmap = Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
        scaledCanvas = Canvas(scaledBitmap)
        intPixels = IntArray(inputWidth * inputHeight)

        outputLocations = Array(1) { Array(maxDetections) { FloatArray(4) } }
        outputClasses = Array(1) { FloatArray(maxDetections) }
        outputScores = Array(1) { FloatArray(maxDetections) }
    }

    @Synchronized
    fun detect(
        frame: Bitmap,
        roiLeftNorm: Float,
        roiTopNorm: Float,
        roiRightNorm: Float,
        roiBottomNorm: Float,
        confidenceThreshold: Float
    ): List<Detection> {
        if (closed || frame.isRecycled || scaledBitmap.isRecycled) return emptyList()
        val interp = interpreter ?: return emptyList()
        val fw = frame.width
        val fh = frame.height
        if (fw < 24 || fh < 24) return emptyList()

        return try {
            val lNorm = roiLeftNorm.coerceIn(0f, 0.88f)
            val tNorm = roiTopNorm.coerceIn(0f, 0.88f)
            val rNorm = roiRightNorm.coerceIn(lNorm + 0.10f, 1.0f)
            val bNorm = roiBottomNorm.coerceIn(tNorm + 0.10f, 1.0f)

            val rx1 = (lNorm * fw).toInt().coerceIn(0, fw - 12)
            val ry1 = (tNorm * fh).toInt().coerceIn(0, fh - 12)
            val rx2 = (rNorm * fw).toInt().coerceIn(rx1 + 12, fw)
            val ry2 = (bNorm * fh).toInt().coerceIn(ry1 + 12, fh)
            val rw = (rx2 - rx1).toFloat()
            val rh = (ry2 - ry1).toFloat()
            if (rw < 10f || rh < 10f) return emptyList()

            val srcRect = Rect(rx1, ry1, rx2, ry2)
            val dstRect = Rect(0, 0, inputWidth, inputHeight)
            scaledCanvas.drawBitmap(frame, srcRect, dstRect, null)
            scaledBitmap.getPixels(intPixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            inputBuffer.rewind()
            if (isFloatModel) {
                for (pixel in intPixels) {
                    inputBuffer.putFloat((((pixel shr 16) and 0xFF) - 127.5f) / 127.5f)
                    inputBuffer.putFloat((((pixel shr 8) and 0xFF) - 127.5f) / 127.5f)
                    inputBuffer.putFloat(((pixel and 0xFF) - 127.5f) / 127.5f)
                }
            } else {
                for (pixel in intPixels) {
                    inputBuffer.put(((pixel shr 16) and 0xFF).toByte())
                    inputBuffer.put(((pixel shr 8) and 0xFF).toByte())
                    inputBuffer.put((pixel and 0xFF).toByte())
                }
            }

            val outputs = mapOf(
                0 to outputLocations,
                1 to outputClasses,
                2 to outputScores,
                3 to numDetections
            )
            interp.runForMultipleInputsOutputs(arrayOf<Any>(inputBuffer), outputs)

            val count = numDetections[0].toInt().coerceIn(0, maxDetections)
            val raw = ArrayList<Detection>(count)
            for (i in 0 until count) {
                val score = outputScores[0][i]
                if (!score.isFinite() || score < confidenceThreshold) continue

                val classId = outputClasses[0][i].toInt()
                if (!isPersonClass(classId)) continue

                val box = outputLocations[0][i]
                val ymin = box[0].coerceIn(0f, 1f)
                val xmin = box[1].coerceIn(0f, 1f)
                val ymax = box[2].coerceIn(0f, 1f)
                val xmax = box[3].coerceIn(0f, 1f)

                val nx1 = ((rx1 + xmin * rw) / fw).coerceIn(0f, 1f)
                val ny1 = ((ry1 + ymin * rh) / fh).coerceIn(0f, 1f)
                val nx2 = ((rx1 + xmax * rw) / fw).coerceIn(0f, 1f)
                val ny2 = ((ry1 + ymax * rh) / fh).coerceIn(0f, 1f)

                if ((nx2 - nx1) < 0.022f || (ny2 - ny1) < 0.04f) continue

                raw.add(
                    Detection(
                        x1 = nx1,
                        y1 = ny1,
                        x2 = nx2,
                        y2 = ny2,
                        label = DirectionTypes.ORANG,
                        confidence = score
                    )
                )
            }
            applyNms(raw, NMS_IOU_THRESHOLD)
        } catch (t: Throwable) {
            Log.e(TAG, "Inference failed", t)
            emptyList()
        }
    }

    private fun isPersonClass(classId: Int): Boolean {
        if (labels.isNotEmpty() && classId in labels.indices) {
            return labels[classId].lowercase() in PERSON_LABELS
        }
        return classId == COCO_PERSON_ID
    }

    @Synchronized
    fun close() {
        closed = true
        try {
            interpreter?.close()
        } catch (_: Throwable) {
        }
        interpreter = null
        try {
            if (!scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "TFLitePersonDetector"
        private const val MODEL_FILE = "detect.tflite"
        private const val LABEL_FILE = "labelmap.txt"
        private const val DEFAULT_MAX_DETECTIONS = 10
        private const val COCO_PERSON_ID = 0
        private const val NMS_IOU_THRESHOLD = 0.45f
        private val PERSON_LABELS = setOf("person", "pedestrian", "human")

        fun applyNms(detections: List<Detection>, iouThreshold: Float = NMS_IOU_THRESHOLD): List<Detection> {
            if (detections.size <= 1) return detections
            val sorted = detections.sortedByDescending { it.confidence }
            val kept = ArrayList<Detection>(sorted.size)
            for (cand in sorted) {
                var overlaps = false
                for (existing in kept) {
                    if (computeIoU(cand, existing) >= iouThreshold) {
                        overlaps = true
                        break
                    }
                }
                if (!overlaps) kept.add(cand)
            }
            return kept
        }

        private fun computeIoU(a: Detection, b: Detection): Float {
            val ix1 = max(a.x1, b.x1)
            val iy1 = max(a.y1, b.y1)
            val ix2 = min(a.x2, b.x2)
            val iy2 = min(a.y2, b.y2)
            val iw = max(0f, ix2 - ix1)
            val ih = max(0f, iy2 - iy1)
            val inter = iw * ih
            if (inter <= 0f) return 0f
            val areaA = max(1e-6f, (a.x2 - a.x1) * (a.y2 - a.y1))
            val areaB = max(1e-6f, (b.x2 - b.x1) * (b.y2 - b.y1))
            return inter / (areaA + areaB - inter)
        }

        private fun loadModelFile(context: Context, filename: String): MappedByteBuffer {
            context.assets.openFd(filename).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    val channel = fis.channel
                    return channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                }
            }
        }

        private fun loadLabels(context: Context): List<String> {
            return try {
                val lines = context.assets.open(LABEL_FILE).bufferedReader().useLines { seq ->
                    seq.map { it.trim() }.filter { it.isNotEmpty() }.toList()
                }
                if (lines.isNotEmpty() && lines[0] == "???") lines.drop(1) else lines
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}
