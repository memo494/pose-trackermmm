// Ultralytics 🚀 AGPL-3.0 License - https://ultralytics.com/license

package com.ultralytics.yolo

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF

/**
 * Result of a single predict call. `boxes` and `keypointsList` are the estimator's reused
 * containers (pose-tracker T2): the same list and pooled `Box`/`Keypoints` instances are returned
 * every frame, so a caller must consume them before the next `predict()` and must not retain them.
 * `origShape` is the only fresh allocation per frame (a `Size`); the LiteRT output array is the
 * other unavoidable one (LiteRT 2.3.2 `TensorBuffer` has no read-into API, see
 * `third_party/ULTRALYTICS.md`).
 */
data class YOLOResult(
    val origShape: Size,
    val boxes: List<Box> = emptyList(),
    val keypointsList: List<Keypoints> = emptyList(),
    val annotatedImage: Bitmap? = null,
    val speed: Double,
    val fps: Double? = null,
    val preMs: Double = 0.0,
    val inferenceMs: Double = 0.0,
    val postMs: Double = 0.0,
    val accelerator: String? = null,
    val originalImage: Bitmap? = null,
    val names: List<String>
)

data class Box(
    var index: Int,
    var cls: String,
    var conf: Float,
    val xywh: RectF,    // Real image coordinates
    val xywhn: RectF    // Normalized coordinates (0~1)
)

/**
 * pose-tracker (T2): keypoint coordinates are interleaved FloatArrays, not lists of pairs. The old
 * `List<Pair<Float, Float>>` shape allocated one `Pair` per keypoint per detection per frame (17
 * pairs per person, immutable, so no reuse was possible); the arrays are the estimator's pooled
 * scratch, filled in place by [PoseDecodeScratch] and valid only until the next `predict()`.
 * `xy` holds `2 * conf.size` values (x, y, x, y, ...), `xyn` the same normalized by the image size.
 */
data class Keypoints(
    val xyn: FloatArray,
    val xy: FloatArray,
    val conf: FloatArray
)

data class Size(val width: Int, val height: Int)
