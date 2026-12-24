package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM tiling, RT-DETR output decoding (HuggingFace & official schemas), and cross-tile IoU NMS
 * for [OnnxTextDetector].
 */
internal object DetectorPostProcessor {

    const val INPUT_SIZE = 640
    const val DEFAULT_SCORE_THRESHOLD = 0.38f
    const val DEFAULT_FREE_TEXT_SCORE_THRESHOLD = 0.42f
    const val DEFAULT_NMS_IOU_THRESHOLD = 0.45f
    const val DEFAULT_CONTAINMENT_THRESHOLD = 0.75f
    const val MIN_BOX_SIZE_PX = 12f
    const val MAX_SINGLE_TILE_HEIGHT = 2000
    const val LONG_STRIP_ASPECT_LIMIT = 2.2f
    const val TILE_OVERLAP_RATIO = 0.20f

    const val CLASS_BUBBLE = 0
    const val CLASS_TEXT_BUBBLE = 1
    const val CLASS_TEXT_FREE = 2

    data class TileSlice(
        val top: Int,
        val height: Int,
    ) {
        val bottom: Int
            get() = top + height
    }

    data class RawDetection(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val score: Float,
        val classId: Int,
    ) {
        val width: Float
            get() = (right - left).coerceAtLeast(0f)

        val height: Float
            get() = (bottom - top).coerceAtLeast(0f)

        val area: Float
            get() = width * height
    }

    fun computeVerticalTiles(
        imageWidth: Int,
        imageHeight: Int,
        maxSingleHeight: Int = MAX_SINGLE_TILE_HEIGHT,
        aspectLimit: Float = LONG_STRIP_ASPECT_LIMIT,
        overlapRatio: Float = TILE_OVERLAP_RATIO,
    ): List<TileSlice> {
        if (imageWidth <= 0 || imageHeight <= 0) return emptyList()
        if (imageHeight <= maxSingleHeight && imageHeight <= imageWidth * aspectLimit) {
            return listOf(TileSlice(top = 0, height = imageHeight))
        }

        val tileHeight = min(
            imageHeight,
            max(imageWidth, 1280).coerceAtMost(maxSingleHeight),
        )
        if (tileHeight >= imageHeight) {
            return listOf(TileSlice(top = 0, height = imageHeight))
        }

        val step = (tileHeight * (1f - overlapRatio.coerceIn(0.05f, 0.5f)))
            .toInt()
            .coerceAtLeast(1)
        val slices = ArrayList<TileSlice>()
        var y = 0
        while (true) {
            if (y + tileHeight >= imageHeight) {
                val lastTop = (imageHeight - tileHeight).coerceAtLeast(0)
                if (slices.isEmpty() || slices.last().top != lastTop) {
                    slices.add(TileSlice(top = lastTop, height = imageHeight - lastTop))
                }
                break
            }
            slices.add(TileSlice(top = y, height = tileHeight))
            y += step
        }
        return slices
    }

    /**
     * Decodes HuggingFace RT-DETR outputs:
     * - [logitsFlat]: `[1, numQueries, numClasses]` raw logits (or probabilities)
     * - [predBoxesFlat]: `[1, numQueries, 4]` normalized `(cx, cy, w, h)`
     */
    fun decodeHfRtDetrOutputs(
        logitsFlat: FloatArray,
        numQueries: Int,
        numClasses: Int,
        predBoxesFlat: FloatArray,
        tileWidth: Int,
        tileHeight: Int,
        tileTopOffset: Int,
        bubbleScoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
        freeTextScoreThreshold: Float = DEFAULT_FREE_TEXT_SCORE_THRESHOLD,
    ): List<RawDetection> {
        if (numQueries <= 0 || numClasses <= CLASS_TEXT_BUBBLE) return emptyList()
        if (logitsFlat.size < numQueries * numClasses || predBoxesFlat.size < numQueries * 4) return emptyList()

        val applySigmoid = logitsFlat.any { it < 0f || it > 1f }
        val detections = ArrayList<RawDetection>()

        for (q in 0 until numQueries) {
            val logitOffset = q * numClasses
            val rawBubbleText = logitsFlat[logitOffset + CLASS_TEXT_BUBBLE]
            val scoreBubbleText = if (applySigmoid) sigmoid(rawBubbleText) else rawBubbleText

            val scoreFreeText = if (numClasses > CLASS_TEXT_FREE) {
                val rawFree = logitsFlat[logitOffset + CLASS_TEXT_FREE]
                if (applySigmoid) sigmoid(rawFree) else rawFree
            } else {
                -1f
            }

            // Class 0 (bubble container) is intentionally ignored; text_free requires a stricter
            // threshold to avoid false positives on curtain folds and halftone stripes.
            val bestClass: Int
            val bestScore: Float
            if (scoreBubbleText >= bubbleScoreThreshold && scoreBubbleText >= scoreFreeText) {
                bestClass = CLASS_TEXT_BUBBLE
                bestScore = scoreBubbleText
            } else if (scoreFreeText >= freeTextScoreThreshold) {
                bestClass = CLASS_TEXT_FREE
                bestScore = scoreFreeText
            } else {
                continue
            }

            val boxOffset = q * 4
            val cx = predBoxesFlat[boxOffset]
            val cy = predBoxesFlat[boxOffset + 1]
            val bw = predBoxesFlat[boxOffset + 2]
            val bh = predBoxesFlat[boxOffset + 3]
            if (bw <= 0f || bh <= 0f) continue

            val isNormalized = cx <= 2f && cy <= 2f && bw <= 2f && bh <= 2f
            val scaleX = if (isNormalized) tileWidth.toFloat() else 1f
            val scaleY = if (isNormalized) tileHeight.toFloat() else 1f

            val left = (cx - bw * 0.5f) * scaleX
            val top = (cy - bh * 0.5f) * scaleY + tileTopOffset
            val right = (cx + bw * 0.5f) * scaleX
            val bottom = (cy + bh * 0.5f) * scaleY + tileTopOffset

            detections.add(
                RawDetection(
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    score = bestScore,
                    classId = bestClass,
                ),
            )
        }
        return detections
    }

    /**
     * Decodes official RT-DETR postprocessed outputs:
     * - [labels]: `[1, N]` class IDs (`1 = text_bubble`, `2 = text_free`, `0 = bubble` ignored)
     * - [boxesFlat]: `[1, N, 4]` `[x1, y1, x2, y2]`
     * - [scoresFlat]: `[1, N]` confidence scores
     */
    fun decodeOfficialOutputs(
        labels: IntArray,
        boxesFlat: FloatArray,
        scoresFlat: FloatArray,
        tileWidth: Int,
        tileHeight: Int,
        tileTopOffset: Int,
        bubbleScoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
        freeTextScoreThreshold: Float = DEFAULT_FREE_TEXT_SCORE_THRESHOLD,
    ): List<RawDetection> {
        val count = minOf(labels.size, scoresFlat.size, boxesFlat.size / 4)
        if (count <= 0) return emptyList()

        var maxCoord = 0f
        for (i in 0 until count * 4) {
            if (boxesFlat[i] > maxCoord) maxCoord = boxesFlat[i]
        }
        val isNormalized = maxCoord in 0.0001f..2.0f
        val scaleX = if (isNormalized) tileWidth.toFloat() else 1f
        val scaleY = if (isNormalized) tileHeight.toFloat() else 1f

        val detections = ArrayList<RawDetection>()
        for (i in 0 until count) {
            val label = labels[i]
            val minThreshold = when (label) {
                CLASS_TEXT_BUBBLE -> bubbleScoreThreshold
                CLASS_TEXT_FREE -> freeTextScoreThreshold
                else -> continue
            }
            val score = scoresFlat[i]
            if (score < minThreshold) continue

            val offset = i * 4
            val left = boxesFlat[offset] * scaleX
            val top = boxesFlat[offset + 1] * scaleY + tileTopOffset
            val right = boxesFlat[offset + 2] * scaleX
            val bottom = boxesFlat[offset + 3] * scaleY + tileTopOffset
            if (right <= left || bottom <= top) continue

            detections.add(
                RawDetection(
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    score = score,
                    classId = label,
                ),
            )
        }
        return detections
    }

    fun finalizeDetections(
        candidates: List<RawDetection>,
        imageWidth: Int,
        imageHeight: Int,
        minBoxSizePx: Float = MIN_BOX_SIZE_PX,
        nmsIouThreshold: Float = DEFAULT_NMS_IOU_THRESHOLD,
    ): List<TextBlock> {
        if (candidates.isEmpty() || imageWidth <= 0 || imageHeight <= 0) return emptyList()

        val maxW = imageWidth.toFloat()
        val maxH = imageHeight.toFloat()

        val valid = candidates.mapNotNull { det ->
            val clampedLeft = det.left.coerceIn(0f, maxW)
            val clampedTop = det.top.coerceIn(0f, maxH)
            val clampedRight = det.right.coerceIn(0f, maxW)
            val clampedBottom = det.bottom.coerceIn(0f, maxH)
            val w = clampedRight - clampedLeft
            val h = clampedBottom - clampedTop
            if (w < minBoxSizePx || h < minBoxSizePx) {
                null
            } else {
                det.copy(
                    left = clampedLeft,
                    top = clampedTop,
                    right = clampedRight,
                    bottom = clampedBottom,
                )
            }
        }
        if (valid.isEmpty()) return emptyList()

        val nmsKept = nonMaxSuppression(valid, nmsIouThreshold)
        val unsortedBlocks = nmsKept.mapIndexed { idx, det ->
            val width = det.width
            val height = det.height
            val isFreeText = det.classId == CLASS_TEXT_FREE
            TextBlock(
                id = idx + 1,
                left = det.left,
                top = det.top,
                right = det.right,
                bottom = det.bottom,
                isVertical = height > width * TypesetterLayout.VERTICAL_ASPECT_THRESHOLD,
                originalText = "",
                confidence = det.score,
                isSfx = isFreeText,
                isFreeText = isFreeText,
            )
        }

        return MangaReadingOrderSorter.sort(unsortedBlocks)
    }

    internal fun nonMaxSuppression(
        detections: List<RawDetection>,
        iouThreshold: Float = DEFAULT_NMS_IOU_THRESHOLD,
        containmentThreshold: Float = DEFAULT_CONTAINMENT_THRESHOLD,
    ): List<RawDetection> {
        if (detections.size <= 1) return detections
        val sorted = detections.sortedByDescending { it.score }
        val kept = ArrayList<RawDetection>(sorted.size)

        for (candidate in sorted) {
            val candidateArea = candidate.area
            val suppressed = kept.any { existing ->
                val interArea = computeIntersectionArea(existing, candidate)
                if (interArea <= 0f) {
                    false
                } else {
                    val unionArea = existing.area + candidateArea - interArea
                    val iou = if (unionArea > 0f) interArea / unionArea else 0f
                    val containment = if (candidateArea > 0f) interArea / candidateArea else 0f
                    iou >= iouThreshold || containment >= containmentThreshold
                }
            }
            if (!suppressed) {
                kept.add(candidate)
            }
        }
        return kept
    }

    internal fun computeIoU(a: RawDetection, b: RawDetection): Float {
        val interArea = computeIntersectionArea(a, b)
        if (interArea <= 0f) return 0f
        val unionArea = a.area + b.area - interArea
        return if (unionArea > 0f) interArea / unionArea else 0f
    }

    internal fun computeIntersectionArea(a: RawDetection, b: RawDetection): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        return interW * interH
    }

    internal fun sigmoid(x: Float): Float {
        return if (x >= 0f) {
            val z = exp(-x)
            1f / (1f + z)
        } else {
            val z = exp(x)
            z / (1f + z)
        }
    }
}
