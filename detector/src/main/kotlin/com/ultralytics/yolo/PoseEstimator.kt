// Ultralytics 🚀 AGPL-3.0 License - https://ultralytics.com/license

package com.ultralytics.yolo

import android.content.Context
import android.graphics.*
import android.util.Log
import com.memo494.posetracker.core.TrackerConfig
import com.memo494.posetracker.core.decode.RawDetectDecoder
import com.memo494.posetracker.core.decode.RawPoseDecoder
import com.memo494.posetracker.core.modelimport.PoseOutputLayout

class PoseEstimator(
    context: Context,
    modelPath: String,
    override var labels: List<String>,
    private val useGpu: Boolean = true,
    private var confidenceThreshold: Float = 0.25f,   // Can be changed as needed
    private var numItemsThreshold: Int = 30,
    rawNmsIou: Float = TrackerConfig.DEFAULT_RAW_NMS_IOU,
    personClass: Int = TrackerConfig.DEFAULT_DETECT_PERSON_CLASS // pose-tracker: person class of a detect-only model
) : BasePredictor() {

    private enum class OutputLayout {
        FEATURES_FIRST,
        ANCHORS_FIRST
    }

    companion object {
        private const val BOX_CONF_FEATURES = 5 // Normal pose prefix: box x/y/w/h plus confidence.
        private const val KEYPOINT_FEATURES = 3 // One keypoint triplet: x, y, and confidence.
        private const val END_TO_END_MAX_ROWS = 300 // Ultralytics default max_det for capped end-to-end outputs.
        private const val END_TO_END_CLASS_FEATURE = 5 // Class value column of an end-to-end detect row (x1, y1, x2, y2, score, class).
        private const val CLASS_HALF = 0.5f // Half a class step: a class value is a whole number written as a float.
        /**
         * Second-pass confidence threshold of the legacy NMS (W6): the old `nmsPoseDetections`
         * hardcoded 0.25 here, separate from [confidenceThreshold]. Kept as-is; unifying it with the
         * first-pass threshold is a behaviour change for another task.
         */
        private const val NMS_SECOND_PASS_MIN_SCORE = 0.25f
    }

    // Reusable float input for the CompiledModel input buffer.
    private lateinit var floatInput: FloatArray
    private lateinit var inputBitmap: Bitmap
    private lateinit var intValues: IntArray

    // Reuse output arrays to reduce allocations
    private var outDim2 = 0

    // Output dimensions
    private var batchSize = 0
    private var numAnchors = 0
    private var keypointStart = BOX_CONF_FEATURES
    private var keypointCount = 0
    private var isEndToEnd = false
    // pose-tracker: raw [1, 56, N] / [1, N, 56] output (nms=None exports), decoded by core's RawPoseDecoder; null otherwise.
    private var rawDecoder: RawPoseDecoder? = null
    // pose-tracker: detect-only output (no keypoints), decoded by core's RawDetectDecoder; null for a pose model.
    private var detectDecoder: RawDetectDecoder? = null
    /** The detect-only layout the model file has (`null` for a pose model); the app compares it with what the import recorded. */
    var detectLayout: PoseOutputLayout? = null
        private set
    /** Class score columns of a raw detect-only output, 0 otherwise. */
    var detectClasses: Int = 0
        private set
    // Feature index of the person score for the diagnostics scan: the person class column of a raw detect head, else 4.
    private var scoreFeature = BOX_CONF_FEATURES - 1
    // End-to-end detect head only: the class value (column 5) whose rows the diagnostics scan counts; -1 = every row.
    private var scanClassValue = -1
    // Pooled per-frame decode state (T2): one Box + Keypoints slot per offered detection, the reused
    // result lists and the NMS scratch. Steady-state frames allocate nothing here; the pools grow
    // (doubling) only when a frame offers more detections than every previous frame.
    private lateinit var decodeScratch: PoseDecodeScratch

    // One Canvas bound to inputBitmap for the per-frame letterbox (T2): prepareBitmapForModel used
    // to allocate a new Canvas per frame.
    private lateinit var letterboxCanvas: Canvas
    private lateinit var outputLayout: OutputLayout

    // Diagnostics of the last predict (pose-tracker change, see third_party/ULTRALYTICS.md); -1 = not measured yet.
    /** Highest raw score over all output rows of the last predict, before any threshold; NaN rows are skipped. */
    var lastMaxRawScore: Float = -1f
        private set
    /** Output rows of the last predict whose raw score passed [confidenceThreshold]. */
    var lastRawRowsAboveThreshold: Int = -1
        private set
    /** Output rows of the last predict whose raw score was NaN. */
    var lastNanRawRows: Int = -1
        private set

    init {
        if (this.labels.isEmpty()) {
            Log.w("PoseEstimator", "No labels provided; detections may lack class names.")
        }

        rtModel = InferenceModel.create(context, modelPath, useGpu, "PoseEstimator")

        try { // pose-tracker: any failure below (an Error such as OOM included) must not leak the model
            val inDims = rtModel.inputDims
            val inHeight = if (inDims.size >= 4) inDims[1] else 640
            val inWidth = if (inDims.size >= 4) inDims[2] else 640
            inputSize = com.ultralytics.yolo.Size(inWidth, inHeight)
            modelInputSize = Pair(inWidth, inHeight)

            val outputShape = rtModel.outputDims.getOrNull(0) ?: IntArray(0)
            require(outputShape.size >= 3) {
                "Unexpected pose output shape. Expected [batch, features, anchors] or [batch, anchors, features], Actual=${outputShape.contentToString()}"
            }

            batchSize = outputShape[0]
            val rawLayout = PoseOutputLayout.rawOf(outputShape) // pose-tracker: same rule as the import check
            detectLayout = if (rawLayout == null) PoseOutputLayout.detectOf(outputShape, inWidth, inHeight) else null
            val detect = detectLayout
            if (detect != null) {
                detectClasses = PoseOutputLayout.detectClassesOf(outputShape, inWidth, inHeight)
                initDetectOnly(detect, outputShape, inWidth, inHeight, personClass, rawNmsIou)
            } else {
                initPose(outputShape, rawLayout, inWidth, inHeight, rawNmsIou)
            }
            decodeScratch = PoseDecodeScratch(keypointCount, numItemsThreshold)

            floatInput = FloatArray(inWidth * inHeight * 3)
            inputBitmap = Bitmap.createBitmap(inWidth, inHeight, Bitmap.Config.ARGB_8888)
            letterboxCanvas = Canvas(inputBitmap)
            intValues = IntArray(inWidth * inHeight)
        } catch (e: Throwable) {
            rtModel.close()
            throw e
        }
    }

    /**
     * pose-tracker: a detect-only output ([PoseOutputLayout.detectOf], same rule as the import check). Throws, and so
     * makes the model unusable, when [personClass] is not one of the model's classes.
     */
    private fun initDetectOnly(
        detect: PoseOutputLayout,
        outputShape: IntArray,
        inWidth: Int,
        inHeight: Int,
        personClass: Int,
        rawNmsIou: Float
    ) {
        val channelsFirst = detect == PoseOutputLayout.DETECT_RAW_CHANNELS_FIRST
        outputLayout = if (channelsFirst) OutputLayout.FEATURES_FIRST else OutputLayout.ANCHORS_FIRST
        numAnchors = if (channelsFirst) outputShape[2] else outputShape[1]
        outDim2 = outputShape[2]
        keypointCount = TrackerConfig.POSE_KEYPOINT_COUNT
        if (detect != PoseOutputLayout.DETECT_END_TO_END) {
            scoreFeature = TrackerConfig.POSE_BOX_VALUES + personClass
        } else {
            scanClassValue = personClass
        }
        detectDecoder = RawDetectDecoder(
            detect,
            numAnchors,
            detectClasses,
            personClass,
            inWidth,
            inHeight,
            TrackerConfig(rawNmsIou = rawNmsIou)
        )
    }

    private fun initPose(
        outputShape: IntArray,
        rawLayout: PoseOutputLayout?,
        inWidth: Int,
        inHeight: Int,
        rawNmsIou: Float
    ) {
        val featuresFirstPose = rawLayout == PoseOutputLayout.RAW_CHANNELS_FIRST ||
            (rawLayout == null && isPoseFeatureCount(outputShape[1]) && outputShape[2] > END_TO_END_MAX_ROWS)
        val anchorsFirstPose = rawLayout == PoseOutputLayout.RAW_CHANNELS_LAST ||
            (rawLayout == null && isPoseFeatureCount(outputShape[2]) && outputShape[1] > END_TO_END_MAX_ROWS)
        isEndToEnd = !featuresFirstPose &&
            !anchorsFirstPose &&
            outputShape[1] <= END_TO_END_MAX_ROWS &&
            isEndToEndFeatureCount(outputShape[2])
        outputLayout = when {
            featuresFirstPose -> OutputLayout.FEATURES_FIRST
            isEndToEnd || anchorsFirstPose -> OutputLayout.ANCHORS_FIRST
            else -> throw IllegalArgumentException(
                "Unexpected pose output feature size. Expected 5 + keypoints * 3 features or end-to-end rows, Actual=${outputShape.contentToString()}"
            )
        }

        val outFeatures: Int
        when (outputLayout) {
            OutputLayout.FEATURES_FIRST -> {
                outFeatures = outputShape[1]
                numAnchors = outputShape[2]
            }
            OutputLayout.ANCHORS_FIRST -> {
                outFeatures = outputShape[2]
                numAnchors = outputShape[1]
            }
        }

        keypointStart = if (isEndToEnd && (outFeatures - 6) % 3 == 0) 6 else BOX_CONF_FEATURES
        keypointCount = keypointCountFromFeatureCount(outFeatures, keypointStart)
        outDim2 = outputShape[2]
        if (rawLayout != null) {
            rawDecoder = RawPoseDecoder(
                rawLayout,
                numAnchors,
                inWidth,
                inHeight,
                TrackerConfig(rawNmsIou = rawNmsIou)
            )
        }
    }

    override fun predict(bitmap: Bitmap, origWidth: Int, origHeight: Int, rotateForCamera: Boolean, isLandscape: Boolean): YOLOResult {
        t0 = System.nanoTime()
        ImageUtils.prepareBitmapForModel(
            bitmap = bitmap,
            targetBitmap = inputBitmap,
            rotateForCamera = rotateForCamera,
            isLandscape = isLandscape,
            isFrontCamera = isFrontCamera,
            rotationDegrees = cameraRotationDegrees,
            canvas = letterboxCanvas
        )
        ImageUtils.copyRgbBitmapToFloatArray(
            inputBitmap,
            floatInput,
            intValues,
            channelsFirst = rtModel.inputUsesNchw
        )

        val preEnd = System.nanoTime()
        val flat = rtModel.run(floatInput)[0]
        val inferEnd = System.nanoTime()
        // Decode straight from the flat output - featureValue() handles both layouts without a reshape copy.
        // The letterbox transform is computed once per frame (it used to be rebuilt per point).
        val transform = ImageUtils.letterboxTransform(origWidth, origHeight, modelInputSize.first, modelInputSize.second)
        postProcessPose(
            flat = flat,
            numAnchors = numAnchors,
            confidenceThreshold = confidenceThreshold,
            iouThreshold = IOU_THRESHOLD,
            origWidth = origWidth,
            origHeight = origHeight,
            transform = transform
        )

        val timing = finishTiming(preEnd, inferEnd)
        // Pack into YOLOResult and return. boxes/keypointsList are the decode scratch's reused lists
        // (valid until the next predict); only origShape is a fresh allocation per frame.
        return YOLOResult(
            origShape = com.ultralytics.yolo.Size(origWidth, origHeight),
            boxes = decodeScratch.resultBoxes,
            keypointsList = decodeScratch.resultKeypoints,
            speed = timing.speedMs,
            fps = timing.fps,
            preMs = timing.preMs,
            inferenceMs = timing.inferenceMs,
            postMs = timing.postMs,
            names = labels
        )
    }

    /**
     * Decodes the flat output into the decode scratch (T2): the four paths below fill the pooled
     * slots and finish with NMS (legacy pose) or in order (raw/detect/end-to-end), capped at
     * [numItemsThreshold]. The results live in [decodeScratch]; nothing is returned and nothing is
     * allocated per frame.
     */
    private fun postProcessPose(
        flat: FloatArray,
        numAnchors: Int,
        confidenceThreshold: Float,
        iouThreshold: Float,
        origWidth: Int,
        origHeight: Int,
        transform: ImageUtils.LetterboxTransform?,
    ) {
        recordRawScoreStats(flat, confidenceThreshold)
        val detect = detectDecoder
        if (detect != null) {
            postProcessDetectOnly(detect, flat, confidenceThreshold, origWidth, origHeight, transform)
            return
        }
        val raw = rawDecoder
        if (raw != null) {
            postProcessRawPose(raw, flat, confidenceThreshold, origWidth, origHeight, transform)
            return
        }
        if (isEndToEnd) {
            postProcessEndToEndPose(flat, confidenceThreshold, origWidth, origHeight, transform)
            return
        }

        var offered = 0

        for (j in 0 until numAnchors) {
            val rawX = featureValue(flat, 0, j)
            val rawY = featureValue(flat, 1, j)
            val rawW = featureValue(flat, 2, j)
            val rawH = featureValue(flat, 3, j)
            val conf = featureValue(flat, 4, j)

            if (conf < confidenceThreshold) continue

            val leftOut = rawX - rawW / 2f
            val topOut = rawY - rawH / 2f
            val rightOut = rawX + rawW / 2f
            val bottomOut = rawY + rawH / 2f
            val normalized = outputCoordinatesAreNormalized(leftOut, topOut, rightOut, bottomOut)
            val leftMdl = if (normalized) leftOut * modelInputSize.first else leftOut
            val topMdl = if (normalized) topOut * modelInputSize.second else topOut
            val rightMdl = if (normalized) rightOut * modelInputSize.first else rightOut
            val bottomMdl = if (normalized) bottomOut * modelInputSize.second else bottomOut
            if (!offerBox(offered, conf, leftMdl, topMdl, rightMdl, bottomMdl, transform, origWidth, origHeight)) continue

            val kp = decodeScratch.keypointsSlot(offered)
            for (k in 0 until keypointCount) {
                val rawKx = featureValue(flat, BOX_CONF_FEATURES + k * 3, j)
                val rawKy = featureValue(flat, BOX_CONF_FEATURES + k * 3 + 1, j)
                val kpC = featureValue(flat, BOX_CONF_FEATURES + k * 3 + 2, j)
                val xMdl = if (normalized) rawKx * modelInputSize.first else rawKx
                val yMdl = if (normalized) rawKy * modelInputSize.second else rawKy
                mapModelPointInto(xMdl, yMdl, transform, origWidth, origHeight, kp.xy, k * 2)
                kp.xyn[k * 2] = kp.xy[k * 2] / origWidth
                kp.xyn[k * 2 + 1] = kp.xy[k * 2 + 1] / origHeight
                kp.conf[k] = kpC
            }
            offered++
        }

        decodeScratch.finishWithNms(offered, NMS_SECOND_PASS_MIN_SCORE, iouThreshold, numItemsThreshold)
    }

    /**
     * Fills pooled box slot [offered] from model-pixel corners (letterbox inverse, no clamping) and
     * the normalized box from it, plus the score and class name. Returns `false` when the mapped
     * box is degenerate (dropped by the caller); the slot is then reused by the next detection.
     */
    private fun offerBox(
        offered: Int,
        score: Float,
        leftMdl: Float,
        topMdl: Float,
        rightMdl: Float,
        bottomMdl: Float,
        transform: ImageUtils.LetterboxTransform?,
        origWidth: Int,
        origHeight: Int,
    ): Boolean {
        val box = decodeScratch.boxSlot(offered)
        if (!mapModelRectInto(leftMdl, topMdl, rightMdl, bottomMdl, transform, box.xywh)) return false
        box.xywhn.left = box.xywh.left / origWidth
        box.xywhn.top = box.xywh.top / origHeight
        box.xywhn.right = box.xywh.right / origWidth
        box.xywhn.bottom = box.xywh.bottom / origHeight
        box.conf = score
        box.cls = labelName(0)
        return true
    }

    /**
     * pose-tracker: raw pose output. The core decoder thresholds, runs class-agnostic NMS and caps the rows and gives
     * boxes and keypoints in model pixels; they are mapped to the image exactly like the end-to-end path does
     * (letterbox inverse), in pixel mode.
     */
    private fun postProcessRawPose(
        decoder: RawPoseDecoder,
        flat: FloatArray,
        confidenceThreshold: Float,
        origWidth: Int,
        origHeight: Int,
        transform: ImageUtils.LetterboxTransform?,
    ) {
        val count = decoder.decode(flat, confidenceThreshold)
        var offered = 0
        for (i in 0 until count) {
            if (
                !offerBox(
                    offered,
                    decoder.scoreOf(i),
                    decoder.boxLeftMdl(i),
                    decoder.boxTopMdl(i),
                    decoder.boxRightMdl(i),
                    decoder.boxBottomMdl(i),
                    transform,
                    origWidth,
                    origHeight,
                )
            ) {
                continue
            }
            val kp = decodeScratch.keypointsSlot(offered)
            for (k in 0 until keypointCount) {
                mapModelPointInto(
                    decoder.keypointXMdl(i, k),
                    decoder.keypointYMdl(i, k),
                    transform,
                    origWidth,
                    origHeight,
                    kp.xy,
                    k * 2,
                )
                kp.xyn[k * 2] = kp.xy[k * 2] / origWidth
                kp.xyn[k * 2 + 1] = kp.xy[k * 2 + 1] / origHeight
                kp.conf[k] = decoder.keypointScore(i, k)
            }
            offered++
        }
        decodeScratch.finishOrdered(offered, numItemsThreshold)
    }

    /**
     * pose-tracker: detect-only output. The core decoder thresholds on the person class, runs class-agnostic NMS and
     * gives boxes in model pixels; they are mapped to the image like the raw pose path does. The 17 keypoints are all
     * at (0, 0) with confidence 0: never visible, so the head point comes from the box.
     */
    private fun postProcessDetectOnly(
        decoder: RawDetectDecoder,
        flat: FloatArray,
        confidenceThreshold: Float,
        origWidth: Int,
        origHeight: Int,
        transform: ImageUtils.LetterboxTransform?,
    ) {
        val count = decoder.decode(flat, confidenceThreshold)
        var offered = 0
        for (i in 0 until count) {
            if (
                !offerBox(
                    offered,
                    decoder.scoreOf(i),
                    decoder.boxLeftMdl(i),
                    decoder.boxTopMdl(i),
                    decoder.boxRightMdl(i),
                    decoder.boxBottomMdl(i),
                    transform,
                    origWidth,
                    origHeight,
                )
            ) {
                continue
            }
            decodeScratch.zeroKeypoints(offered)
            offered++
        }
        decodeScratch.finishOrdered(offered, numItemsThreshold)
    }

    private fun postProcessEndToEndPose(
        flat: FloatArray,
        confidenceThreshold: Float,
        origWidth: Int,
        origHeight: Int,
        transform: ImageUtils.LetterboxTransform?,
    ) {
        var offered = 0
        for (j in 0 until numAnchors) {
            val conf = featureValue(flat, 4, j)
            if (conf < confidenceThreshold) continue

            val leftOut = featureValue(flat, 0, j)
            val topOut = featureValue(flat, 1, j)
            val rightOut = featureValue(flat, 2, j)
            val bottomOut = featureValue(flat, 3, j)
            val normalized = outputCoordinatesAreNormalized(leftOut, topOut, rightOut, bottomOut)
            val leftMdl = if (normalized) leftOut * modelInputSize.first else leftOut
            val topMdl = if (normalized) topOut * modelInputSize.second else topOut
            val rightMdl = if (normalized) rightOut * modelInputSize.first else rightOut
            val bottomMdl = if (normalized) bottomOut * modelInputSize.second else bottomOut
            if (!offerBox(offered, conf, leftMdl, topMdl, rightMdl, bottomMdl, transform, origWidth, origHeight)) continue

            val kp = decodeScratch.keypointsSlot(offered)
            for (k in 0 until keypointCount) {
                val rawKx = featureValue(flat, keypointStart + k * 3, j)
                val rawKy = featureValue(flat, keypointStart + k * 3 + 1, j)
                val kpC = featureValue(flat, keypointStart + k * 3 + 2, j)
                val xMdl = if (normalized) rawKx * modelInputSize.first else rawKx
                val yMdl = if (normalized) rawKy * modelInputSize.second else rawKy
                mapModelPointInto(xMdl, yMdl, transform, origWidth, origHeight, kp.xy, k * 2)
                kp.xyn[k * 2] = kp.xy[k * 2] / origWidth
                kp.xyn[k * 2 + 1] = kp.xy[k * 2 + 1] / origHeight
                kp.conf[k] = kpC
            }
            offered++
        }
        decodeScratch.finishOrdered(offered, numItemsThreshold)
    }

    /** Allocation-free scan of the score column of every output row (pose-tracker diagnostics). */
    private fun recordRawScoreStats(flat: FloatArray, confidenceThreshold: Float) {
        var maxScore = -1f
        var above = 0
        var nanRows = 0
        for (j in 0 until numAnchors) {
            if (scanClassValue >= 0 && !isScanClass(featureValue(flat, END_TO_END_CLASS_FEATURE, j))) continue
            val conf = featureValue(flat, scoreFeature, j)
            if (conf.isNaN()) {
                nanRows++
                continue
            }
            if (conf > maxScore) maxScore = conf
            if (conf >= confidenceThreshold) above++
        }
        lastMaxRawScore = maxScore
        lastRawRowsAboveThreshold = above
        lastNanRawRows = nanRows
    }

    /** `true` when the class value of an end-to-end detect row rounds to [scanClassValue]; a NaN is no class. */
    private fun isScanClass(classValue: Float): Boolean =
        classValue >= scanClassValue - CLASS_HALF && classValue < scanClassValue + CLASS_HALF

    private fun featureValue(
        flat: FloatArray,
        featureIndex: Int,
        anchorIndex: Int
    ): Float {
        // Row stride is outDim2 for both layouts of the flat [1, d1, d2] output
        return when (outputLayout) {
            OutputLayout.FEATURES_FIRST -> flat[featureIndex * outDim2 + anchorIndex]
            OutputLayout.ANCHORS_FIRST -> flat[anchorIndex * outDim2 + featureIndex]
        }
    }

    private fun isPoseFeatureCount(featureCount: Int): Boolean {
        return featureCount >= BOX_CONF_FEATURES + KEYPOINT_FEATURES &&
            (featureCount - BOX_CONF_FEATURES) % KEYPOINT_FEATURES == 0
    }

    private fun isEndToEndFeatureCount(featureCount: Int): Boolean {
        return isPoseFeatureCount(featureCount) ||
            (featureCount >= 6 + KEYPOINT_FEATURES && (featureCount - 6) % KEYPOINT_FEATURES == 0)
    }

    private fun keypointCountFromFeatureCount(featureCount: Int, keypointStart: Int = BOX_CONF_FEATURES): Int {
        require(featureCount >= keypointStart && (featureCount - keypointStart) % KEYPOINT_FEATURES == 0) {
            "Unexpected pose output feature size. Expected keypoint triplets after $keypointStart box fields, Actual=$featureCount"
        }
        return (featureCount - keypointStart) / KEYPOINT_FEATURES
    }

    override fun setConfidenceThreshold(conf: Double) {
        confidenceThreshold = conf.toFloat()
        super.setConfidenceThreshold(conf)
    }

    override fun setNumItemsThreshold(n: Int) {
        numItemsThreshold = n
        super.setNumItemsThreshold(n)
    }

    override fun getConfidenceThreshold(): Double {
        return confidenceThreshold.toDouble()
    }
}
