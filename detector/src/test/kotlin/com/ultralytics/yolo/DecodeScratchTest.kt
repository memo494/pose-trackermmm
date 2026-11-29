package com.ultralytics.yolo

import android.graphics.RectF
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pins the allocation-free decode units of T2 (PoseEstimator postProcess/NMS, ImageUtils letterbox):
 * the pure geometry mapping, the greedy NMS over float scratch, and the pooled detection scratch.
 * Every test runs on the JVM with no model: the scratch owns its pooled objects, so reuse is asserted
 * by object identity across frames, and a second frame with the same capacity must not grow the pools.
 */
class DecodeScratchTest {
    // Letterbox of a 640x480 frame into a 640x640 model input: gain 1, vertical pad 80.
    private val transform640x480 = ImageUtils.letterboxTransform(640, 480, 640, 640)!!
    // Letterbox of a 1280x720 frame into a 640x640 model input: gain 0.5, vertical pad 140.
    private val transform1280x720 = ImageUtils.letterboxTransform(1280, 720, 640, 640)!!

    private fun rect(): RectF = RectF()

    private fun nmsKeep(
        scores: FloatArray,
        boxes: FloatArray,
        minScore: Float = 0.25f,
        iouThreshold: Float = 0.5f,
        maxItems: Int = -1,
    ): IntArray {
        val count = scores.size
        val kept = IntArray(count)
        val keptCount =
            GreedyNms.keep(
                scores = scores,
                boxes = boxes,
                count = count,
                minScore = minScore,
                iouThreshold = iouThreshold,
                maxItems = maxItems,
                order = IntArray(count),
                suppressed = BooleanArray(count),
                kept = kept,
            )
        return kept.copyOf(keptCount)
    }

    @Test
    fun mapModelPointAppliesLetterboxInverse() {
        val out = FloatArray(2)
        mapModelPointInto(320f, 360f, transform1280x720, 1280, 720, out, 0)

        assertThat(out.toList()).containsExactly(640f, 440f).inOrder()
    }

    @Test
    fun mapModelPointClampsToTheImage() {
        val out = FloatArray(2)
        mapModelPointInto(0f, 0f, transform1280x720, 1280, 720, out, 0)
        assertThat(out.toList()).containsExactly(0f, 0f).inOrder()

        mapModelPointInto(640f, 640f, transform1280x720, 1280, 720, out, 0)
        assertThat(out.toList()).containsExactly(1280f, 720f).inOrder()
    }

    @Test
    fun mapModelPointWithoutTransformIsIdentityWithoutClamp() {
        val out = FloatArray(2)
        mapModelPointInto(2000f, -50f, null, 1280, 720, out, 0)

        assertThat(out.toList()).containsExactly(2000f, -50f).inOrder()
    }

    @Test
    fun mapModelRectAppliesLetterboxInverseWithoutClamping() {
        val rect = rect()
        val kept = mapModelRectInto(100f, 100f, 200f, 300f, transform640x480, rect)

        assertThat(kept).isTrue()
        assertThat(rect.left).isEqualTo(100f)
        assertThat(rect.top).isEqualTo(20f)
        assertThat(rect.right).isEqualTo(200f)
        assertThat(rect.bottom).isEqualTo(220f)
    }

    @Test
    fun mapModelRectSwapsInvertedCorners() {
        val rect = rect()
        val kept = mapModelRectInto(200f, 300f, 100f, 100f, transform640x480, rect)

        assertThat(kept).isTrue()
        assertThat(rect.left).isEqualTo(100f)
        assertThat(rect.top).isEqualTo(20f)
        assertThat(rect.right).isEqualTo(200f)
        assertThat(rect.bottom).isEqualTo(220f)
    }

    @Test
    fun mapModelRectRejectsAZeroWidthOrZeroHeightBox() {
        assertThat(mapModelRectInto(100f, 100f, 100f, 300f, transform640x480, rect())).isFalse()
        assertThat(mapModelRectInto(100f, 100f, 200f, 100f, transform640x480, rect())).isFalse()
    }

    @Test
    fun outputCoordinatesAreNormalizedOnlyWithinZeroToTwo() {
        assertThat(outputCoordinatesAreNormalized(0.5f, 0.5f, 1f, 1f)).isTrue()
        assertThat(outputCoordinatesAreNormalized(2f, 0f, 0f, 0f)).isTrue()
        assertThat(outputCoordinatesAreNormalized(-1f, 0f, 0f, 0f)).isTrue()
        assertThat(outputCoordinatesAreNormalized(0f, 0f, 640f, 640f)).isFalse()
        assertThat(outputCoordinatesAreNormalized(2.01f, 0f, 0f, 0f)).isFalse()
    }

    @Test
    fun nmsKeepsBestFirstAndSuppressesOverlapping() {
        val kept =
            nmsKeep(
                scores = floatArrayOf(0.9f, 0.8f, 0.7f),
                boxes = floatArrayOf(0f, 0f, 10f, 10f, 1f, 1f, 11f, 11f, 100f, 100f, 110f, 110f),
            )

        assertThat(kept.toList()).containsExactly(0, 2).inOrder()
    }

    @Test
    fun nmsDropsBelowMinScoreAndNaNScores() {
        val kept =
            nmsKeep(
                scores = floatArrayOf(0.9f, 0.1f, Float.NaN, 0.8f),
                boxes = floatArrayOf(0f, 0f, 10f, 10f, 20f, 20f, 30f, 30f, 40f, 40f, 50f, 50f, 60f, 60f, 70f, 70f),
            )

        assertThat(kept.toList()).containsExactly(0, 3).inOrder()
    }

    @Test
    fun nmsCapsAtMaxItemsBestFirst() {
        val kept =
            nmsKeep(
                scores = floatArrayOf(0.7f, 0.9f, 0.8f),
                boxes = floatArrayOf(0f, 0f, 10f, 10f, 20f, 20f, 30f, 30f, 40f, 40f, 50f, 50f),
                maxItems = 1,
            )

        assertThat(kept.toList()).containsExactly(1).inOrder()
    }

    @Test
    fun nmsKeepsBothWhenIouIsExactlyAtThreshold() {
        // Inter 50, union 100, IoU exactly 0.5: the strict `>` in the old RectF NMS keeps both.
        val kept =
            nmsKeep(
                scores = floatArrayOf(0.9f, 0.8f),
                boxes = floatArrayOf(0f, 0f, 10f, 10f, 0f, 0f, 10f, 5f),
                iouThreshold = 0.5f,
            )

        assertThat(kept.toList()).containsExactly(0, 1).inOrder()
    }

    @Test
    fun nmsKeepsTheLowerIndexOnAnExactScoreTie() {
        val kept =
            nmsKeep(
                scores = floatArrayOf(0.5f, 0.5f),
                boxes = floatArrayOf(0f, 0f, 10f, 10f, 1f, 1f, 11f, 11f),
            )

        assertThat(kept.toList()).containsExactly(0).inOrder()
    }

    @Test
    fun nmsOfNoDetectionsKeepsNone() {
        val kept = nmsKeep(scores = floatArrayOf(), boxes = floatArrayOf())

        assertThat(kept.toList()).isEmpty()
    }

    @Test
    fun scratchFinishesOneDetectionIntoThePooledSlot() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 2)
        offer(scratch, 0, 0.9f, 100f, 100f, 200f, 300f)

        val count = scratch.finishWithNms(offered = 1, minScore = 0.25f, iouThreshold = 0.5f, maxItems = 30)

        assertThat(count).isEqualTo(1)
        assertThat(scratch.resultCount).isEqualTo(1)
        assertThat(scratch.resultBoxes[0]).isSameInstanceAs(scratch.boxSlot(0))
        assertThat(scratch.resultKeypoints[0]).isSameInstanceAs(scratch.keypointsSlot(0))
        assertThat(scratch.resultBoxes[0].xywh.left).isEqualTo(100f)
        assertThat(scratch.resultBoxes[0].xywh.top).isEqualTo(20f)
        assertThat(scratch.resultBoxes[0].xywh.right).isEqualTo(200f)
        assertThat(scratch.resultBoxes[0].xywh.bottom).isEqualTo(220f)
        assertThat(scratch.resultKeypoints[0].xy.toList()).containsExactly(150f, 120f, 160f, 130f).inOrder()
        assertThat(scratch.resultKeypoints[0].xyn.toList())
            .containsExactly(150f / 640f, 120f / 480f, 160f / 640f, 130f / 480f).inOrder()
        assertThat(scratch.resultKeypoints[0].conf.toList()).containsExactly(0.9f, 0.8f).inOrder()
    }

    @Test
    fun scratchReusesTheSamePooledObjectsAndListsAcrossFrames() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 2)
        offer(scratch, 0, 0.9f, 100f, 100f, 200f, 300f)
        scratch.finishWithNms(offered = 1, minScore = 0.25f, iouThreshold = 0.5f, maxItems = 30)
        val firstBox = scratch.resultBoxes[0]
        val firstKeypoints = scratch.resultKeypoints[0]
        val firstBoxesList = scratch.resultBoxes
        val firstKeypointsList = scratch.resultKeypoints

        offer(scratch, 0, 0.8f, 110f, 110f, 210f, 310f)
        val count = scratch.finishWithNms(offered = 1, minScore = 0.25f, iouThreshold = 0.5f, maxItems = 30)

        assertThat(count).isEqualTo(1)
        assertThat(scratch.resultBoxes).isSameInstanceAs(firstBoxesList)
        assertThat(scratch.resultKeypoints).isSameInstanceAs(firstKeypointsList)
        assertThat(scratch.resultBoxes[0]).isSameInstanceAs(firstBox)
        assertThat(scratch.resultKeypoints[0]).isSameInstanceAs(firstKeypoints)
        assertThat(scratch.resultBoxes[0].xywh.left).isEqualTo(110f)
        assertThat(scratch.resultBoxes[0].conf).isEqualTo(0.8f)
    }

    @Test
    fun scratchGrowsOnceWhenAFrameNeedsMoreAndThenReusesTheGrownPools() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 2)
        offer(scratch, 0, 0.9f, 0f, 0f, 10f, 10f)
        offer(scratch, 1, 0.8f, 20f, 20f, 30f, 30f)
        offer(scratch, 2, 0.7f, 40f, 40f, 50f, 50f)
        assertThat(scratch.finishOrdered(offered = 3, maxItems = 10)).isEqualTo(3)
        val grownBox = scratch.resultBoxes[2]

        offer(scratch, 0, 0.9f, 0f, 0f, 10f, 10f)
        offer(scratch, 1, 0.8f, 20f, 20f, 30f, 30f)
        offer(scratch, 2, 0.7f, 40f, 40f, 50f, 50f)
        assertThat(scratch.finishOrdered(offered = 3, maxItems = 10)).isEqualTo(3)
        assertThat(scratch.resultBoxes[2]).isSameInstanceAs(grownBox)
    }

    @Test
    fun scratchOrderedFinishKeepsOfferedOrderAndCaps() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 4)
        offer(scratch, 0, 0.7f, 0f, 0f, 10f, 10f)
        offer(scratch, 1, 0.9f, 20f, 20f, 30f, 30f)
        offer(scratch, 2, 0.8f, 40f, 40f, 50f, 50f)

        assertThat(scratch.finishOrdered(offered = 3, maxItems = 2)).isEqualTo(2)
        assertThat(scratch.resultBoxes.map { it.conf }).containsExactly(0.7f, 0.9f).inOrder()
    }

    @Test
    fun scratchNmsFinishOrdersBestFirstAndSuppresses() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 4)
        offer(scratch, 0, 0.7f, 0f, 0f, 10f, 10f)
        offer(scratch, 1, 0.9f, 1f, 1f, 11f, 11f)
        offer(scratch, 2, 0.8f, 100f, 100f, 110f, 110f)

        assertThat(scratch.finishWithNms(offered = 3, minScore = 0.25f, iouThreshold = 0.5f, maxItems = 30))
            .isEqualTo(2)
        assertThat(scratch.resultBoxes.map { it.conf }).containsExactly(0.9f, 0.8f).inOrder()
    }

    @Test
    fun scratchNmsFinishDropsBelowMinScore() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 2)
        offer(scratch, 0, 0.9f, 0f, 0f, 10f, 10f)
        offer(scratch, 1, 0.1f, 20f, 20f, 30f, 30f)

        assertThat(scratch.finishWithNms(offered = 2, minScore = 0.25f, iouThreshold = 0.5f, maxItems = 30))
            .isEqualTo(1)
        assertThat(scratch.resultBoxes.single().conf).isEqualTo(0.9f)
    }

    @Test
    fun scratchZeroKeypointsClearsTheSlot() {
        val scratch = PoseDecodeScratch(keypointCount = 2, initialCapacity = 2)
        offer(scratch, 0, 0.9f, 0f, 0f, 10f, 10f)
        scratch.zeroKeypoints(0)

        val kp = scratch.keypointsSlot(0)
        assertThat(kp.xy.toList()).containsExactly(0f, 0f, 0f, 0f).inOrder()
        assertThat(kp.xyn.toList()).containsExactly(0f, 0f, 0f, 0f).inOrder()
        assertThat(kp.conf.toList()).containsExactly(0f, 0f).inOrder()
    }

    /**
     * Offers one detection into slot [index] the way PoseEstimator does: model-pixel box mapped with the
     * 640x480 letterbox, two keypoints mapped the same way, normalized keypoints from the image ones.
     */
    private fun offer(
        scratch: PoseDecodeScratch,
        index: Int,
        conf: Float,
        leftMdl: Float,
        topMdl: Float,
        rightMdl: Float,
        bottomMdl: Float,
    ) {
        val box = scratch.boxSlot(index)
        val kp = scratch.keypointsSlot(index)
        check(mapModelRectInto(leftMdl, topMdl, rightMdl, bottomMdl, transform640x480, box.xywh)) {
            "test box is degenerate"
        }
        box.xywhn.left = box.xywh.left / 640f
        box.xywhn.top = box.xywh.top / 480f
        box.xywhn.right = box.xywh.right / 640f
        box.xywhn.bottom = box.xywh.bottom / 480f
        box.conf = conf
        box.cls = "person"
        mapModelPointInto(150f, 200f, transform640x480, 640, 480, kp.xy, 0)
        mapModelPointInto(160f, 210f, transform640x480, 640, 480, kp.xy, 2)
        for (k in 0 until 2) {
            kp.xyn[k * 2] = kp.xy[k * 2] / 640f
            kp.xyn[k * 2 + 1] = kp.xy[k * 2 + 1] / 480f
        }
        kp.conf[0] = 0.9f
        kp.conf[1] = 0.8f
    }
}
