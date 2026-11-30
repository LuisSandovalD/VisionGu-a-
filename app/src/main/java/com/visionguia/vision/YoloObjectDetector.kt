package com.visionguia.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Color
import android.util.Log
import com.visionguia.core.model.DetectedObject
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class YoloObjectDetector(
    modelFile: File,
    private val labels: List<String>,
    private val confidenceThreshold: Float = .45f,
    private val iouThreshold: Float = .45f,
) : Closeable {
    private val environment = OrtEnvironment.getEnvironment()
    private val sessionOptions = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
    private val session = environment.createSession(modelFile.absolutePath, sessionOptions)
    private val inputName = session.inputNames.first()
    private val inputShape = session.inputInfo.getValue(inputName).info.let { it as ai.onnxruntime.TensorInfo }.shape
    private val inputHeight = inputShape[2].toInt()
    private val inputWidth = inputShape[3].toInt()
    private val resizedBitmap = Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
    private val resizedCanvas = Canvas(resizedBitmap)
    private val resizePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val inputRect = Rect()
    private val destinationRect = Rect()
    private val pixels = IntArray(inputWidth * inputHeight)
    private val inputData = FloatArray(pixels.size * 3)
    private val inputBuffer = FloatBuffer.wrap(inputData)
    private val objectTracker = ObjectTracker()
    private var resizeScale = 1f
    private var paddingLeft = 0f
    private var paddingTop = 0f
    private var sourceWidth = inputWidth.toFloat()
    private var sourceHeight = inputHeight.toFloat()

    init {
        require(inputShape.size == 4 && inputShape[1] == 3L && inputHeight > 0 && inputWidth > 0) {
            "Entrada YOLO incompatible: ${inputShape.contentToString()}"
        }
        require(labels.isNotEmpty()) { "No se proporcionaron etiquetas COCO" }
        Log.i(
            TAG,
            "Modelo YOLO input=${inputShape.contentToString()} output=${session.outputInfo.values.firstOrNull()?.info} " +
                "labels=${labels.size} confidence=$confidenceThreshold iou=$iouThreshold",
        )
    }

    @Synchronized
    fun detect(bitmap: Bitmap, timestamp: Long = System.currentTimeMillis()): List<DetectedObject> {
        val input = preprocess(bitmap)
        OnnxTensor.createTensor(environment, input, longArrayOf(1, 3, inputHeight.toLong(), inputWidth.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val output = result[0].value as Array<Array<FloatArray>>
                val decoded = decodeYoloV8(output[0], timestamp)
                return objectTracker.update(nms(decoded), timestamp)
            }
        }
    }

    private fun preprocess(source: Bitmap): FloatBuffer {
        val scale = min(inputWidth.toFloat() / source.width, inputHeight.toFloat() / source.height)
        val scaledWidth = (source.width * scale).roundToInt().coerceAtLeast(1)
        val scaledHeight = (source.height * scale).roundToInt().coerceAtLeast(1)
        val left = (inputWidth - scaledWidth) / 2
        val top = (inputHeight - scaledHeight) / 2
        resizeScale = scale
        paddingLeft = left.toFloat()
        paddingTop = top.toFloat()
        sourceWidth = source.width.toFloat()
        sourceHeight = source.height.toFloat()
        inputRect.set(0, 0, source.width, source.height)
        destinationRect.set(left, top, left + scaledWidth, top + scaledHeight)
        resizedCanvas.drawColor(Color.rgb(114, 114, 114))
        resizedCanvas.drawBitmap(source, inputRect, destinationRect, resizePaint)
        resizedBitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        pixels.forEachIndexed { index, color ->
            inputData[index] = ((color shr 16) and 0xff) / 255f
            inputData[pixels.size + index] = ((color shr 8) and 0xff) / 255f
            inputData[pixels.size * 2 + index] = (color and 0xff) / 255f
        }
        inputBuffer.rewind()
        return inputBuffer
    }

    private fun decodeYoloV8(channels: Array<FloatArray>, timestamp: Long): List<DetectedObject> {
        val firstRowSize = channels.firstOrNull()?.size ?: 0
        val channelMajor = channels.size in 5..128 && firstRowSize > channels.size
        val channelCount = if (channelMajor) channels.size else firstRowSize
        require(channelCount >= 5) { "La salida YOLO no contiene clases: ${channels.size}x$firstRowSize" }
        val boxes = if (channelMajor) firstRowSize else channels.size
        require(channelCount - 4 == labels.size) {
            "La salida YOLO tiene ${channelCount - 4} clases, pero hay ${labels.size} etiquetas"
        }
        fun value(channel: Int, box: Int) = if (channelMajor) channels[channel][box] else channels[box][channel]
        return buildList {
            for (i in 0 until boxes) {
                var bestClass = 0; var bestScore = 0f
                for (c in 4 until channelCount) if (value(c, i) > bestScore) { bestScore = value(c, i); bestClass = c - 4 }
                if (bestScore < confidenceThreshold || bestClass !in labels.indices) continue
                val cx = value(0, i); val cy = value(1, i); val width = value(2, i); val height = value(3, i)
                val box = RectF(
                    ((cx - width / 2 - paddingLeft) / resizeScale).coerceIn(0f, sourceWidth),
                    ((cy - height / 2 - paddingTop) / resizeScale).coerceIn(0f, sourceHeight),
                    ((cx + width / 2 - paddingLeft) / resizeScale).coerceIn(0f, sourceWidth),
                    ((cy + height / 2 - paddingTop) / resizeScale).coerceIn(0f, sourceHeight),
                )
                if (box.width() > 1 && box.height() > 1) {
                    add(
                        DetectedObject(
                            label = labels[bestClass],
                            confidence = bestScore,
                            boundingBox = box,
                            timestamp = timestamp,
                            frameWidth = sourceWidth,
                            frameHeight = sourceHeight,
                        ),
                    )
                }
            }
        }
    }

    private fun nms(items: List<DetectedObject>): List<DetectedObject> {
        val sorted = items.sortedByDescending { it.confidence }.toMutableList(); val selected = mutableListOf<DetectedObject>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0); selected += best
            sorted.removeAll { it.label == best.label && iou(it.boundingBox, best.boundingBox) >= iouThreshold }
        }
        return selected
    }

    private fun iou(a: RectF, b: RectF): Float {
        val intersection = max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        return intersection / (a.width() * a.height() + b.width() * b.height() - intersection).coerceAtLeast(.001f)
    }

    @Synchronized
    override fun close() {
        session.close()
        sessionOptions.close()
        resizedBitmap.recycle()
    }

    private companion object {
        const val TAG = "VisionGuiaCamera"
    }
}
