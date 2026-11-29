// Ultralytics 🚀 AGPL-3.0 License - https://ultralytics.com/license

package com.ultralytics.yolo

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Allocation-free decode helpers (pose-tracker T2). `PoseEstimator` used to build a fresh `RectF`,
 * `Pair`, `List` and sorted copy per detection per frame (C4); these pure functions do the same
 * geometry into caller-owned scratch instead, so they run on the JVM in tests with no model.
 *
 * All coordinates here are model pixels (Mdl) unless the name says otherwise. The letterbox inverse
 * is `(value - pad) / gain` with the transform computed once per frame by the caller; a `null`
 * transform is the identity, matching `BasePredictor` (a frame whose transform cannot be computed
 * is mapped as-is).
 */

private const val NORMALIZED_MAX_COORDINATE = 2f

/**
 * Maps one model-pixel point into image pixels (Img), writing into [out] at [offset] and
 * `[offset + 1]`. Clamps to `[0, origWidth] x [0, origHeight]`, like the keypoint mapping in
 * `BasePredictor.inputPointFromOutputPoint`; a `null` transform returns the model point unchanged.
 */
internal fun mapModelPointInto(
    xMdl: Float,
    yMdl: Float,
    transform: ImageUtils.LetterboxTransform?,
    origWidth: Int,
    origHeight: Int,
    out: FloatArray,
    offset: Int,
) {
    if (transform == null) {
        out[offset] = xMdl
        out[offset + 1] = yMdl
        return
    }
    out[offset] = ((xMdl - transform.padX) / transform.gain).coerceIn(0f, origWidth.toFloat())
    out[offset + 1] = ((yMdl - transform.padY) / transform.gain).coerceIn(0f, origHeight.toFloat())
}

/**
 * Maps one model-pixel box into image pixels (Img), writing into [rect] with the corners ordered
 * (left <= right, top <= bottom). Unlike the keypoint mapping, the box is NOT clamped to the image:
 * a partially off-frame object keeps its true coordinates and the overlay clips it, matching
 * `BasePredictor.inputRectFromModelRect`. Returns `false` when the mapped box has zero width or
 * zero height (degenerate, dropped by the caller); a `null` transform is the identity.
 */
internal fun mapModelRectInto(
    leftMdl: Float,
    topMdl: Float,
    rightMdl: Float,
    bottomMdl: Float,
    transform: ImageUtils.LetterboxTransform?,
    rect: RectF,
): Boolean {
    val gain = transform?.gain ?: 1f
    val padX = transform?.padX ?: 0f
    val padY = transform?.padY ?: 0f
    val left = (leftMdl - padX) / gain
    val top = (topMdl - padY) / gain
    val right = (rightMdl - padX) / gain
    val bottom = (bottomMdl - padY) / gain
    rect.left = min(left, right)
    rect.top = min(top, bottom)
    rect.right = max(left, right)
    rect.bottom = max(top, bottom)
    return rect.right - rect.left > 0f && rect.bottom - rect.top > 0f
}

/** `true` when the output coordinates are normalized (0..1) rather than model pixels, mirroring `BasePredictor`. */
internal fun outputCoordinatesAreNormalized(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
): Boolean {
    val maxCoordinate = max(max(abs(left), abs(top)), max(abs(right), abs(bottom)))
    return maxCoordinate <= NORMALIZED_MAX_COORDINATE
}

/**
 * Greedy class-agnostic NMS over float scratch, best score first. Reads [scores] and [boxes]
 * (left, top, right, bottom quads, 4 floats per detection) for [count] candidates; [order] and
 * [suppressed] are caller-owned scratch (capacity >= [count]); the kept indices, best first, are
 * written into [kept] (capacity >= [count]). Returns the kept count.
 *
 * Candidates with a score below [minScore] are dropped before sorting (a NaN score never passes,
 * since the comparison is false). At most [maxItems] are kept when [maxItems] >= 0; a negative
 * [maxItems] means no cap. Allocates nothing. Ties on score keep the lower index first, which is
 * the order the old `sortedByDescending` (stable) produced.
 */
internal object GreedyNms {
    fun keep(
        scores: FloatArray,
        boxes: FloatArray,
        count: Int,
        minScore: Float,
        iouThreshold: Float,
        maxItems: Int,
        order: IntArray,
        suppressed: BooleanArray,
        kept: IntArray,
    ): Int {
        var n = 0
        for (i in 0 until count) {
            if (scores[i] >= minScore) {
                order[n++] = i
            }
        }
        if (n == 0) return 0
        sortDescendingByScore(order, scores, 0, n)
        for (i in 0 until n) suppressed[i] = false
        var keptCount = 0
        for (i in 0 until n) {
            if (suppressed[i]) continue
            kept[keptCount++] = order[i]
            if (maxItems >= 0 && keptCount >= maxItems) break
            for (j in i + 1 until n) {
                if (suppressed[j]) continue
                if (iou(boxes, order[i], order[j]) > iouThreshold) suppressed[j] = true
            }
        }
        return keptCount
    }

    private fun iou(
        boxes: FloatArray,
        a: Int,
        b: Int,
    ): Float {
        val aOff = a * QUAD_FLOATS
        val bOff = b * QUAD_FLOATS
        val interLeft = max(boxes[aOff], boxes[bOff])
        val interTop = max(boxes[aOff + 1], boxes[bOff + 1])
        val interRight = min(boxes[aOff + 2], boxes[bOff + 2])
        val interBottom = min(boxes[aOff + 3], boxes[bOff + 3])
        val interW = max(0f, interRight - interLeft)
        val interH = max(0f, interBottom - interTop)
        val interArea = interW * interH
        val aArea = (boxes[aOff + 2] - boxes[aOff]) * (boxes[aOff + 3] - boxes[aOff + 1])
        val bArea = (boxes[bOff + 2] - boxes[bOff]) * (boxes[bOff + 3] - boxes[bOff + 1])
        val unionArea = aArea + bArea - interArea
        return if (unionArea <= 0f) 0f else interArea / unionArea
    }

    /**
     * In-place sort of `order[lo, hi)` descending by `scores`, ties by ascending index. Insertion
     * sort for short runs, quicksort (median-of-three pivot) above that; no allocation.
     */
    private fun sortDescendingByScore(
        order: IntArray,
        scores: FloatArray,
        lo: Int,
        hi: Int,
    ) {
        if (hi - lo <= INSERTION_SORT_CUTOFF) {
            for (i in lo + 1 until hi) {
                val v = order[i]
                var j = i - 1
                while (j >= lo && before(v, order[j], scores)) {
                    order[j + 1] = order[j]
                    j--
                }
                order[j + 1] = v
            }
            return
        }
        val mid = (lo + hi) ushr 1
        val pivotIndex = medianOfThree(order, scores, lo, mid, hi - 1)
        swap(order, pivotIndex, hi - 1)
        val pivot = order[hi - 1]
        var store = lo
        for (i in lo until hi - 1) {
            if (before(order[i], pivot, scores)) {
                swap(order, i, store)
                store++
            }
        }
        swap(order, store, hi - 1)
        sortDescendingByScore(order, scores, lo, store)
        sortDescendingByScore(order, scores, store + 1, hi)
    }

    /** `true` when detection [a] sorts before detection [b]: higher score first, ties by lower index. */
    private fun before(
        a: Int,
        b: Int,
        scores: FloatArray,
    ): Boolean = scores[a] > scores[b] || (scores[a] == scores[b] && a < b)

    /** Index into `order` (one of [lo], [mid], [hi]) holding the median by the `before` order. */
    private fun medianOfThree(
        order: IntArray,
        scores: FloatArray,
        lo: Int,
        mid: Int,
        hi: Int,
    ): Int {
        val a = order[lo]
        val b = order[mid]
        val c = order[hi]
        if (before(a, b, scores) != before(c, b, scores)) return mid
        if (before(b, a, scores) != before(c, a, scores)) return lo
        return hi
    }

    private fun swap(
        order: IntArray,
        i: Int,
        j: Int,
    ) {
        val tmp = order[i]
        order[i] = order[j]
        order[j] = tmp
    }

    private const val QUAD_FLOATS = 4
    private const val INSERTION_SORT_CUTOFF = 16
}

/**
 * Pooled per-frame decode state for `PoseEstimator`: one `Box` + `Keypoints` slot per offered
 * detection, plus the reused result lists and NMS scratch. The estimator fills the slots for one
 * frame (`boxSlot`/`keypointsSlot`), then calls [finishWithNms] (legacy pose path) or
 * [finishOrdered] (raw/detect/end-to-end paths); the result lists hold the kept slots, in order.
 *
 * The pools grow (doubling) when a frame offers more detections than every previous frame; they
 * never shrink, so steady-state frames allocate nothing. The result lists are valid only until the
 * next finish; a caller must consume them before then and must not retain them. Not thread-safe;
 * use from the one inference thread only.
 */
internal class PoseDecodeScratch(
    private val keypointCount: Int,
    initialCapacity: Int,
) {
    init {
        require(keypointCount >= 0) { "keypointCount $keypointCount is below 0" }
        require(initialCapacity >= 0) { "initialCapacity $initialCapacity is below 0" }
    }

    private var boxes = Array(maxOf(initialCapacity, MIN_CAPACITY)) { Box(0, "", 0f, RectF(), RectF()) }
    private var keypoints =
        Array(maxOf(initialCapacity, MIN_CAPACITY)) {
            Keypoints(
                FloatArray(keypointCount * KEYPOINT_XY_FLOATS),
                FloatArray(keypointCount * KEYPOINT_XY_FLOATS),
                FloatArray(keypointCount),
            )
        }
    private var nmsScores = FloatArray(maxOf(initialCapacity, MIN_CAPACITY))
    private var nmsBoxes = FloatArray(maxOf(initialCapacity, MIN_CAPACITY) * QUAD_FLOATS)
    private var nmsOrder = IntArray(maxOf(initialCapacity, MIN_CAPACITY))
    private var nmsSuppressed = BooleanArray(maxOf(initialCapacity, MIN_CAPACITY))
    private var nmsKept = IntArray(maxOf(initialCapacity, MIN_CAPACITY))

    /** Reused result boxes; only the first [resultCount] are live, until the next finish. */
    val resultBoxes = ArrayList<Box>(maxOf(initialCapacity, MIN_CAPACITY))

    /** Reused result keypoints, at the same indices as [resultBoxes]. */
    val resultKeypoints = ArrayList<Keypoints>(maxOf(initialCapacity, MIN_CAPACITY))

    /** Detections kept by the last finish; 0 before the first call. */
    var resultCount: Int = 0
        private set

    /** Pooled box slot [index]; grows the pools when [index] is past capacity. */
    fun boxSlot(index: Int): Box {
        ensureCapacity(index + 1)
        return boxes[index]
    }

    /** Pooled keypoints slot [index]; grows the pools when [index] is past capacity. */
    fun keypointsSlot(index: Int): Keypoints {
        ensureCapacity(index + 1)
        return keypoints[index]
    }

    /** Zeroes the keypoints slot [index] (detect-only models carry no keypoints). */
    fun zeroKeypoints(index: Int) {
        ensureCapacity(index + 1)
        val kp = keypoints[index]
        kp.xy.fill(0f)
        kp.xyn.fill(0f)
        kp.conf.fill(0f)
    }

    /**
     * Finishes a frame with the legacy NMS pass: keeps the [offered] detections whose score is at
     * least [minScore], greedy NMS best first at [iouThreshold], at most [maxItems] ([maxItems] < 0
     * means no cap). Fills the result lists; returns [resultCount].
     */
    fun finishWithNms(
        offered: Int,
        minScore: Float,
        iouThreshold: Float,
        maxItems: Int,
    ): Int {
        require(offered >= 0) { "offered $offered is below 0" }
        ensureCapacity(offered)
        for (i in 0 until offered) {
            nmsScores[i] = boxes[i].conf
            val rect = boxes[i].xywh
            nmsBoxes[i * QUAD_FLOATS] = rect.left
            nmsBoxes[i * QUAD_FLOATS + 1] = rect.top
            nmsBoxes[i * QUAD_FLOATS + 2] = rect.right
            nmsBoxes[i * QUAD_FLOATS + 3] = rect.bottom
        }
        val keptCount =
            GreedyNms.keep(
                scores = nmsScores,
                boxes = nmsBoxes,
                count = offered,
                minScore = minScore,
                iouThreshold = iouThreshold,
                maxItems = maxItems,
                order = nmsOrder,
                suppressed = nmsSuppressed,
                kept = nmsKept,
            )
        fillResults(keptCount)
        return resultCount
    }

    /**
     * Finishes a frame without NMS: keeps the first [maxItems] of the [offered] detections, in
     * offered order ([maxItems] < 0 means no cap). Fills the result lists; returns [resultCount].
     */
    fun finishOrdered(
        offered: Int,
        maxItems: Int,
    ): Int {
        require(offered >= 0) { "offered $offered is below 0" }
        ensureCapacity(offered)
        val keptCount = if (maxItems < 0) offered else minOf(offered, maxItems)
        for (i in 0 until keptCount) nmsKept[i] = i
        fillResults(keptCount)
        return resultCount
    }

    private fun fillResults(keptCount: Int) {
        resultBoxes.clear()
        resultKeypoints.clear()
        for (k in 0 until keptCount) {
            val slot = nmsKept[k]
            resultBoxes.add(boxes[slot])
            resultKeypoints.add(keypoints[slot])
        }
        resultCount = keptCount
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= boxes.size) return
        var grown = boxes.size * 2
        while (grown < needed) grown *= 2
        val oldSize = boxes.size
        boxes =
            Array(grown) { i ->
                if (i < oldSize) boxes[i] else Box(0, "", 0f, RectF(), RectF())
            }
        keypoints =
            Array(grown) { i ->
                if (i < oldSize) {
                    keypoints[i]
                } else {
                    Keypoints(
                        FloatArray(keypointCount * KEYPOINT_XY_FLOATS),
                        FloatArray(keypointCount * KEYPOINT_XY_FLOATS),
                        FloatArray(keypointCount),
                    )
                }
            }
        nmsScores = nmsScores.copyOf(grown)
        nmsBoxes = nmsBoxes.copyOf(grown * QUAD_FLOATS)
        nmsOrder = nmsOrder.copyOf(grown)
        nmsSuppressed = nmsSuppressed.copyOf(grown)
        nmsKept = nmsKept.copyOf(grown)
    }

    private companion object {
        const val KEYPOINT_XY_FLOATS = 2
        const val QUAD_FLOATS = 4
        const val MIN_CAPACITY = 1
    }
}
