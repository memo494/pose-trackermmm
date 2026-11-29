// Ultralytics 🚀 AGPL-3.0 License - https://ultralytics.com/license

package com.ultralytics.yolo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Runtime-agnostic inference model behind the predictors: normalized RGB float32 in, flat float32 outputs out.
 * Implemented by [LiteRtModel] (TFLite on LiteRT, GPU→CPU ladder). [inputDims] is reported in NHWC convention for every backend; [inputUsesNchw] tells predictors
 * whether to write the float input as planar CHW instead of interleaved HWC.
 */
interface InferenceModel {
    /** Accelerator in use: "GPU" or "CPU". */
    val accelerator: String

    /** Input tensor dimensions in NHWC convention, e.g. [1, 640, 640, 3]. */
    val inputDims: IntArray

    /** True when [run] expects planar CHW input; false for interleaved HWC input. */
    val inputUsesNchw: Boolean

    /** Float element count of each output buffer, in order. */
    val outputElementCounts: IntArray

    /** Output tensor dimensions, in order (e.g. [[1, 84, 8400]] for detect). */
    val outputDims: List<IntArray>

    /** Run inference on floats in the layout advertised by [inputUsesNchw], returning flat float outputs. */
    fun run(input: FloatArray): List<FloatArray>

    fun close()

    companion object {
        /** Create the model wrapper for [modelPath]: TFLite on LiteRT (the QNN/ONNX path is not vendored). */
        fun create(context: Context, modelPath: String, useGpu: Boolean, tag: String): InferenceModel =
            LiteRtModel(context, modelPath, useGpu, tag)
    }
}

/** Widen unsigned 8-bit model outputs (e.g. semantic class maps) into the predictors' float pipeline. */
internal fun widenToFloats(bytes: ByteArray): FloatArray =
    FloatArray(bytes.size) { i -> (bytes[i].toInt() and 0xFF).toFloat() }

/**
 * Allocation-free form of [widenToFloats]: writes the unsigned 8-bit values into [out] and returns
 * it. [out] must hold exactly `bytes.size` values; throws `IllegalArgumentException` otherwise
 * (fail closed: a mismatch means the model's output shape changed between warmup and run).
 */
internal fun widenIntoFloats(bytes: ByteArray, out: FloatArray): FloatArray {
    require(bytes.size == out.size) {
        "widen target has ${out.size} values, expected ${bytes.size}"
    }
    for (i in bytes.indices) out[i] = (bytes[i].toInt() and 0xFF).toFloat()
    return out
}

interface Predictor {
    /**
     * Predict method for processing a bitmap
     * @param bitmap Input bitmap to process
     * @param origWidth Original width of the source image
     * @param origHeight Original height of the source image
     * @param rotateForCamera Whether this is a camera feed that requires rotation (true) or a single image (false)
     * @param isLandscape Whether the device is in landscape orientation (true) or portrait (false)
     * @return YOLOResult containing detection results
     */
    fun predict(bitmap: Bitmap, origWidth: Int, origHeight: Int, rotateForCamera: Boolean = false, isLandscape: Boolean = false): YOLOResult
    
    abstract fun setIouThreshold(iou: Double)
    abstract fun setConfidenceThreshold(conf: Double)
    abstract fun setNumItemsThreshold(progress: Int)
    abstract fun getConfidenceThreshold(): Double
    abstract fun getIouThreshold(): Double

    var labels: List<String>
    /** Per-class colors from the model's optional `colors` metadata; empty means the default palette. */
    val colors: List<Int>
    var isUpdating: Boolean
    var inputSize: Size

    companion object {
        /** Default NMS IoU threshold, matching Ultralytics predict. */
        const val DEFAULT_IOU_THRESHOLD = 0.5

        fun create(
            context: Context,
            modelPath: String,
            task: YOLOTask,
            labels: List<String>,
            useGpu: Boolean,
            numItemsThreshold: Int = 30,
        ): Predictor = when (task) {
            YOLOTask.POSE -> PoseEstimator(context, modelPath, labels, useGpu, numItemsThreshold = numItemsThreshold)
        }
    }
}

abstract class BasePredictor : Predictor {
    override var isUpdating: Boolean = false
    override lateinit var labels: List<String>
    override var colors: List<Int> = emptyList()
    protected lateinit var rtModel: InferenceModel
    override lateinit var inputSize: Size
    val accelerator: String
        get() = rtModel.accelerator
    /** True when the model input is planar CHW (NCHW); false when LiteRtModel fell back to assuming NHWC. */
    val inputUsesNchw: Boolean
        get() = rtModel.inputUsesNchw
    protected lateinit var modelInputSize: Pair<Int, Int>
    protected fun isInterpreterInitialized() = this::rtModel.isInitialized

    protected var t0: Long = 0L
    protected var t2: Double = 0.0
    protected var t3: Long = System.nanoTime()
    protected var t4: Double = 0.0

    var CONFIDENCE_THRESHOLD:Float = 0.25f
    var IOU_THRESHOLD:Float = Predictor.DEFAULT_IOU_THRESHOLD.toFloat()
    var isFrontCamera: Boolean = false
    var cameraRotationDegrees: Int? = null
    var includeRawMaskData: Boolean = true

    fun close() {
        if (isInterpreterInitialized()) {
            rtModel.close()
        }
    }

    /**
     * Per-frame timing. One reused instance, filled by [finishTiming] (no per-frame allocation);
     * callers must read the fields before the next `predict()`.
     */
    protected class FrameTiming(
        var speedMs: Double = 0.0,
        var fps: Double = 0.0,
        var preMs: Double = 0.0,
        var inferenceMs: Double = 0.0,
        var postMs: Double = 0.0,
    )

    private val timingScratch = FrameTiming()

    /** Finalize per-frame timing. [preEnd] and [inferEnd] are nanoTime stamps after preprocessing and inference. */
    protected fun finishTiming(preEnd: Long, inferEnd: Long): FrameTiming {
        val now = System.nanoTime()
        val dtMs = (now - t0) / 1_000_000.0
        t2 = 0.05 * dtMs + 0.95 * t2
        t4 = 0.05 * ((now - t3) / 1e9) + 0.95 * t4
        t3 = now
        timingScratch.speedMs = dtMs
        timingScratch.fps = if (t4 > 0.0) 1.0 / t4 else 0.0
        timingScratch.preMs = (preEnd - t0) / 1_000_000.0
        timingScratch.inferenceMs = (inferEnd - preEnd) / 1_000_000.0
        timingScratch.postMs = (now - inferEnd) / 1_000_000.0
        return timingScratch
    }

    protected fun labelName(index: Int): String {
        if (index < 0) return "class $index"
        return labels.getOrNull(index)?.takeIf { it.isNotBlank() } ?: "class $index"
    }

    override fun setIouThreshold(iou: Double) {
        IOU_THRESHOLD = iou.toFloat()
    }

    override fun setConfidenceThreshold(conf: Double) {
        CONFIDENCE_THRESHOLD = conf.toFloat()
    }

    override fun setNumItemsThreshold(progress: Int) {

    }
    
    override fun getConfidenceThreshold(): Double {
        return CONFIDENCE_THRESHOLD.toDouble()
    }
    
    override fun getIouThreshold(): Double {
        return IOU_THRESHOLD.toDouble()
    }

    protected fun inputRectFromOutputRect(
        outputRect: RectF,
        origWidth: Int,
        origHeight: Int,
        outputIsNormalized: Boolean = outputCoordinatesAreNormalized(outputRect)
    ): RectF? {
        val modelRect = modelRectFromOutputRect(outputRect, outputIsNormalized)
        return inputRectFromModelRect(modelRect, origWidth, origHeight)
    }

    // YOLO exports here use either normalized 0..1 or model-pixel coordinates.
    protected fun outputCoordinatesAreNormalized(rect: RectF): Boolean {
        val maxCoordinate = max(
            max(abs(rect.left), abs(rect.top)),
            max(abs(rect.right), abs(rect.bottom))
        )
        return maxCoordinate <= 2f
    }

    protected fun normalizedRectFromInputRect(rect: RectF, origWidth: Int, origHeight: Int): RectF {
        return RectF(
            rect.left / origWidth,
            rect.top / origHeight,
            rect.right / origWidth,
            rect.bottom / origHeight
        )
    }

    protected fun inputPointFromOutputPoint(
        x: Float,
        y: Float,
        origWidth: Int,
        origHeight: Int,
        outputIsNormalized: Boolean = outputCoordinatesAreNormalized(x, y)
    ): Pair<Float, Float> {
        val modelX = modelCoordinate(x, modelInputSize.first, outputIsNormalized)
        val modelY = modelCoordinate(y, modelInputSize.second, outputIsNormalized)
        return inputPointFromModelPoint(modelX, modelY, origWidth, origHeight, clamp = true)
    }

    private fun letterboxTransform(origWidth: Int, origHeight: Int): ImageUtils.LetterboxTransform? =
        ImageUtils.letterboxTransform(origWidth, origHeight, modelInputSize.first, modelInputSize.second)

    protected fun modelMaskCropRect(maskWidth: Int, maskHeight: Int, origWidth: Int, origHeight: Int): Rect? {
        val transform = letterboxTransform(origWidth, origHeight) ?: return null
        val modelWidth = modelInputSize.first.toFloat()
        val modelHeight = modelInputSize.second.toFloat()
        val left = (transform.padX / modelWidth * maskWidth).roundToInt()
        val top = (transform.padY / modelHeight * maskHeight).roundToInt()
        val right = maskWidth - (transform.padRight / modelWidth * maskWidth).roundToInt()
        val bottom = maskHeight - (transform.padBottom / modelHeight * maskHeight).roundToInt()
        val crop = Rect(
            left.coerceIn(0, maskWidth),
            top.coerceIn(0, maskHeight),
            right.coerceIn(0, maskWidth),
            bottom.coerceIn(0, maskHeight)
        )
        if (crop.left >= crop.right || crop.top >= crop.bottom) return null
        if (crop.left == 0 && crop.top == 0 && crop.right == maskWidth && crop.bottom == maskHeight) return null
        return crop
    }

    private fun inputRectFromModelRect(modelRect: RectF, origWidth: Int, origHeight: Int): RectF? {
        // Do NOT clamp to the image bounds: a partially off-frame object has a box that legitimately extends past the
        // edge, and clamping each side to [0, size] distorts it (e.g. a left edge pinned to 0 shifts the box right /
        // stretches its width). Keep the true coordinates and let the overlay clip them, matching the iOS app.
        val leftTop = inputPointFromModelPoint(modelRect.left, modelRect.top, origWidth, origHeight, clamp = false)
        val rightBottom = inputPointFromModelPoint(
            modelRect.right,
            modelRect.bottom,
            origWidth,
            origHeight,
            clamp = false
        )
        val left = leftTop.first
        val top = leftTop.second
        val right = rightBottom.first
        val bottom = rightBottom.second
        val rect = RectF(min(left, right), min(top, bottom), max(left, right), max(top, bottom))
        return rect.takeIf { it.width() > 0f && it.height() > 0f }
    }

    private fun inputPointFromModelPoint(
        modelX: Float,
        modelY: Float,
        origWidth: Int,
        origHeight: Int,
        clamp: Boolean
    ): Pair<Float, Float> {
        val transform = letterboxTransform(origWidth, origHeight) ?: return modelX to modelY
        val x = (modelX - transform.padX) / transform.gain
        val y = (modelY - transform.padY) / transform.gain
        if (!clamp) return x to y
        return x.coerceIn(0f, origWidth.toFloat()) to y.coerceIn(0f, origHeight.toFloat())
    }

    protected fun modelRectFromOutputRect(rect: RectF, outputIsNormalized: Boolean): RectF {
        return if (outputIsNormalized) {
            RectF(
                rect.left * modelInputSize.first,
                rect.top * modelInputSize.second,
                rect.right * modelInputSize.first,
                rect.bottom * modelInputSize.second
            )
        } else {
            rect
        }
    }

    private fun outputCoordinatesAreNormalized(x: Float, y: Float): Boolean {
        return max(abs(x), abs(y)) <= 2f
    }

    private fun modelCoordinate(value: Float, axisSize: Int, outputIsNormalized: Boolean): Float {
        return if (outputIsNormalized) value * axisSize else value
    }
}
