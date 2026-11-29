package com.memo494.posetracker.capture

import com.memo494.posetracker.core.TrackerConfig
import com.memo494.posetracker.core.capture.CaptureSize
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * What to capture and whether the result can be mapped to the screen.
 *
 * @property size size of the `ImageReader` / `VirtualDisplay` buffer, Img pixels.
 * @property displaySized `true` only when the captured content has the display's width and height; a
 *   partial capture or a rotation in flight is not display-sized and its detections are never drawn.
 */
internal data class CapturePlan(
    val size: CaptureSize,
    val displaySized: Boolean,
)

/** Pure decision for the capture size (no `android.*`). */
internal object CapturePlanner {
    /**
     * Plans a capture of a display of [displayWidthPx] x [displayHeightPx] pixels whose captured content
     * (`onCapturedContentResize`) is [contentWidthPx] x [contentHeightPx] pixels, at [scale]
     * ([TrackerConfig.captureScale]).
     *
     * [CapturePlan.displaySized] needs each content side within
     * [TrackerConfig.CAPTURE_EXACT_ASPECT_TOLERANCE_PX] of the display side; the other orientation is
     * therefore not display-sized. Returns `null` (fail closed) when any size is not positive or the
     * capture size cannot be derived.
     *
     * The capture is no larger than the active model needs (M-fps T1): with a model input of
     * [modelWidthMdl] x [modelHeightMdl] the scale is lowered to the smallest one at which the capture still covers
     * the model input on both sides, never below [TrackerConfig.MIN_CAPTURE_SCALE] and never above [scale]. A model
     * of unknown size (a side that is not positive; the defaults) keeps [scale], and so does a model that needs more.
     */
    fun plan(
        displayWidthPx: Int,
        displayHeightPx: Int,
        contentWidthPx: Int,
        contentHeightPx: Int,
        scale: Float,
        modelWidthMdl: Int = 0,
        modelHeightMdl: Int = 0,
    ): CapturePlan? {
        if (displayWidthPx <= 0 || displayHeightPx <= 0 || contentWidthPx <= 0 || contentHeightPx <= 0) return null
        val effectiveScale = effectiveScale(displayWidthPx, displayHeightPx, scale, modelWidthMdl, modelHeightMdl)
        val size = CaptureSize.of(displayWidthPx, displayHeightPx, effectiveScale) ?: return null
        val widthOk = abs(contentWidthPx - displayWidthPx) <= TrackerConfig.CAPTURE_EXACT_ASPECT_TOLERANCE_PX
        val heightOk = abs(contentHeightPx - displayHeightPx) <= TrackerConfig.CAPTURE_EXACT_ASPECT_TOLERANCE_PX
        return CapturePlan(size, widthOk && heightOk)
    }

    /**
     * [scale], lowered to what covers the model input; [scale] itself when it is not usable (the caller then fails
     * closed) or the model size is unknown. The target is the model side plus the rounding slack of [CaptureSize.of]
     * (the exact-aspect tolerance and the even rounding), so the rounded capture is never smaller than the model.
     */
    private fun effectiveScale(
        displayWidthPx: Int,
        displayHeightPx: Int,
        scale: Float,
        modelWidthMdl: Int,
        modelHeightMdl: Int,
    ): Float {
        if (modelWidthMdl <= 0 || modelHeightMdl <= 0 || !scale.isFinite() || scale <= 0f) return scale
        val slack = TrackerConfig.CAPTURE_EXACT_ASPECT_TOLERANCE_PX + TrackerConfig.EVEN_DIMENSION_MULTIPLE
        val needed = max((modelWidthMdl + slack) / displayWidthPx, (modelHeightMdl + slack) / displayHeightPx)
        return min(scale, max(needed, TrackerConfig.MIN_CAPTURE_SCALE))
    }
}
