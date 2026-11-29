package com.memo494.posetracker.capture

import com.google.common.truth.Truth.assertThat
import com.memo494.posetracker.core.TrackerConfig
import com.memo494.posetracker.core.capture.CaptureSize
import org.junit.Test

class CapturePlannerTest {
    @Test
    fun contentEqualToTheDisplay_isDisplaySizedWithTheCaptureSize() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f)

        assertThat(plan).isEqualTo(CapturePlan(CaptureSize(610, 1356), displaySized = true))
    }

    @Test
    fun contentOnePixelOff_isStillDisplaySized() {
        val plan = CapturePlanner.plan(1220, 2712, 1221, 2711, 0.5f)

        assertThat(plan!!.displaySized).isTrue()
    }

    @Test
    fun partialContent_isNotDisplaySized() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 1200, 0.5f)

        assertThat(plan!!.displaySized).isFalse()
        assertThat(plan.size).isEqualTo(CaptureSize(610, 1356))
    }

    @Test
    fun rotatedContent_isNotDisplaySized() {
        val plan = CapturePlanner.plan(1220, 2712, 2712, 1220, 0.5f)

        assertThat(plan!!.displaySized).isFalse()
    }

    @Test
    fun theCaptureSizeFollowsTheDisplayNotTheContent() {
        val plan = CapturePlanner.plan(2712, 1220, 1220, 2712, 0.5f)

        assertThat(plan!!.size).isEqualTo(CaptureSize(1356, 610))
    }

    @Test
    fun aSizeThatIsNotPositive_isUnusable() {
        assertThat(CapturePlanner.plan(0, 2712, 1220, 2712, 0.5f)).isNull()
        assertThat(CapturePlanner.plan(1220, -1, 1220, 2712, 0.5f)).isNull()
        assertThat(CapturePlanner.plan(1220, 2712, 0, 2712, 0.5f)).isNull()
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 0, 0.5f)).isNull()
    }

    @Test
    fun aScaleThatIsNotUsable_isUnusable() {
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, 0f)).isNull()
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, Float.NaN)).isNull()
    }

    // ---- capture no larger than the model needs (M-fps T1) ----

    @Test
    fun portraitModel_shrinksTheCaptureBelowHalfButKeepsItCoveringTheModel() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 448, 960)!!

        assertThat(plan.size.widthImg).isAtLeast(448)
        assertThat(plan.size.heightImg).isAtLeast(960)
        assertThat(plan.size.widthImg).isLessThan(610)
        assertThat(plan.size.heightImg).isLessThan(1356)
        assertThat(plan.displaySized).isTrue()
    }

    @Test
    fun landscapeModel_shrinksTheCaptureBelowHalfButKeepsItCoveringTheModel() {
        val plan = CapturePlanner.plan(2712, 1220, 2712, 1220, 0.5f, 960, 448)!!

        assertThat(plan.size.widthImg).isAtLeast(960)
        assertThat(plan.size.heightImg).isAtLeast(448)
        assertThat(plan.size.widthImg).isLessThan(1356)
        assertThat(plan.size.heightImg).isLessThan(610)
    }

    @Test
    fun modelNeedingMoreThanTheCaptureScale_keepsTheCaptureScale() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 640, 1440)

        assertThat(plan!!.size).isEqualTo(CaptureSize(610, 1356))
    }

    @Test
    fun squareModelOnAPortraitDisplay_needingMoreThanTheCaptureScale_keepsTheCaptureScale() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 640, 640)

        assertThat(plan!!.size).isEqualTo(CaptureSize(610, 1356))
    }

    @Test
    fun theCaptureIsNeverSmallerThanTheModel_forManyModelSizes() {
        for (height in 200..1300 step 7) {
            val width = height * 7 / 15
            val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, width, height)!!

            assertThat(plan.size.widthImg).isAtLeast(minOf(width, 610))
            assertThat(plan.size.heightImg).isAtLeast(minOf(height, 1356))
            assertThat(plan.size.widthImg).isAtMost(610)
            assertThat(plan.size.heightImg).isAtMost(1356)
        }
    }

    @Test
    fun aTinyModel_isClampedToTheMinimumCaptureScale() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 32, 32)!!
        val floor = CapturePlanner.plan(1220, 2712, 1220, 2712, TrackerConfig.MIN_CAPTURE_SCALE)!!

        assertThat(plan.size).isEqualTo(floor.size)
    }

    @Test
    fun aCaptureScaleBelowWhatTheModelNeeds_isNeverRaised() {
        val plan = CapturePlanner.plan(1220, 2712, 1220, 2712, 0.3f, 448, 960)!!

        assertThat(plan.size).isEqualTo(CapturePlanner.plan(1220, 2712, 1220, 2712, 0.3f)!!.size)
    }

    @Test
    fun aModelOfUnknownSize_keepsTheCaptureScale() {
        val expected = CaptureSize(610, 1356)

        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 0, 0)!!.size).isEqualTo(expected)
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 448, 0)!!.size).isEqualTo(expected)
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, 0, 960)!!.size).isEqualTo(expected)
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, 0.5f, -448, 960)!!.size).isEqualTo(expected)
    }

    @Test
    fun withAModel_aSizeThatIsNotPositive_isStillUnusable() {
        assertThat(CapturePlanner.plan(0, 2712, 1220, 2712, 0.5f, 448, 960)).isNull()
        assertThat(CapturePlanner.plan(1220, -1, 1220, 2712, 0.5f, 448, 960)).isNull()
        assertThat(CapturePlanner.plan(1220, 2712, 0, 2712, 0.5f, 448, 960)).isNull()
        assertThat(CapturePlanner.plan(1220, 2712, 1220, 2712, Float.NaN, 448, 960)).isNull()
    }
}
