package mihon.feature.translation.data.vision

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM projection-based column/line splitter for dense multi-column or multi-line manga paragraphs
 * that would otherwise lose legibility when crushed into a single 224x224 [OnnxMangaOcrEngine] input crop.
 */
internal object MangaOcrColumnSplitter {

    const val MIN_SPLIT_CROP_DIMENSION_PX = 160
    const val MIN_SPLIT_CROP_AREA_PX = 36_000
    const val MIN_MULTIBAND_CROP_WIDTH_PX = 120
    const val MIN_MULTIBAND_CROP_HEIGHT_PX = 95
    const val MIN_MULTIBAND_CROP_AREA_PX = 14_000
    const val MIN_MULTIBAND_COUNT = 4
    const val MULTIBAND_OCR_PROB_CEILING = 0.96f
    const val CROWDED_OCR_PROB_THRESHOLD = 0.88f
    const val VERY_LONG_OCR_PROB_THRESHOLD = 0.92f
    const val CROWDED_MIN_RAW_LEN = 26
    const val VERY_LONG_MIN_RAW_LEN = 45
    const val HIGH_DET_REJECTED_SCORE = 0.75f

    private const val OUTER_BORDER_IGNORE_RATIO = 0.03f
    private const val INK_CONTRAST_THRESHOLD = 32f
    private const val MIN_SLICE_SPAN_RATIO = 0.18f
    private const val MAX_SLICE_ASPECT_RATIO = 2.4f
    private const val TALL_MULTICOL_MIN_HEIGHT_PX = 480
    private const val TALL_MULTICOL_ASPECT_RATIO = 2.0f
    private const val VERTICAL_ASPECT_FLOOR = 0.72f
    private const val HORIZONTAL_WIDE_ASPECT = 1.4f
    private const val MIN_IMPROVED_PROB_DELTA = 0.03f
    private const val MAX_LENGTH_GAIN_PROB_DROP = 0.01f
    private const val MIN_LENGTH_GAIN_CHARS = 6

    enum class SplitAxis {
        VERTICAL_COLUMNS_RTL,
        HORIZONTAL_LINES_TTB,
    }

    data class CropSlice(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int
            get() = right - left

        val height: Int
            get() = bottom - top
    }

    data class SplitPlan(
        val axis: SplitAxis,
        val detectedBands: Int,
        val slices: List<CropSlice>,
    )

    private data class Band1D(
        val start: Int,
        val end: Int,
        val inkMass: Float,
    ) {
        val span: Int
            get() = end - start
    }

    /**
     * Fast pre-projection check before extracting full-resolution grayscale pixels.
     */
    fun canInspectForMultiBandSplit(
        cropWidth: Int,
        cropHeight: Int,
        firstPassRawLength: Int,
        firstPassAvgProb: Float,
        firstPassRejectedAsHallucination: Boolean,
        detScore: Float,
    ): Boolean {
        val meetsMultiBandSize = cropWidth >= MIN_MULTIBAND_CROP_WIDTH_PX &&
            cropHeight >= MIN_MULTIBAND_CROP_HEIGHT_PX &&
            cropWidth.toLong() * cropHeight.toLong() >= MIN_MULTIBAND_CROP_AREA_PX.toLong()
        if (!meetsMultiBandSize) return false

        val multiBandEligible = (
            firstPassRawLength >= CROWDED_MIN_RAW_LEN &&
                firstPassAvgProb < MULTIBAND_OCR_PROB_CEILING
            ) ||
            (firstPassRejectedAsHallucination && detScore >= HIGH_DET_REJECTED_SCORE)
        return multiBandEligible || shouldAttemptSplitReOcr(
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            firstPassRawLength = firstPassRawLength,
            firstPassAvgProb = firstPassAvgProb,
            firstPassRejectedAsHallucination = firstPassRejectedAsHallucination,
            detScore = detScore,
            detectedBands = 0,
        )
    }

    fun shouldAttemptSplitReOcr(
        cropWidth: Int,
        cropHeight: Int,
        firstPassRawLength: Int,
        firstPassAvgProb: Float,
        firstPassRejectedAsHallucination: Boolean,
        detScore: Float,
        detectedBands: Int = 0,
    ): Boolean {
        if (detectedBands >= MIN_MULTIBAND_COUNT) {
            val meetsMultiBandSize = cropWidth >= MIN_MULTIBAND_CROP_WIDTH_PX &&
                cropHeight >= MIN_MULTIBAND_CROP_HEIGHT_PX &&
                cropWidth.toLong() * cropHeight.toLong() >= MIN_MULTIBAND_CROP_AREA_PX.toLong()
            if (
                meetsMultiBandSize &&
                (
                    (firstPassRawLength >= CROWDED_MIN_RAW_LEN && firstPassAvgProb < MULTIBAND_OCR_PROB_CEILING) ||
                        (firstPassRejectedAsHallucination && detScore >= HIGH_DET_REJECTED_SCORE)
                    )
            ) {
                return true
            }
        }

        if (cropWidth < MIN_SPLIT_CROP_DIMENSION_PX || cropHeight < MIN_SPLIT_CROP_DIMENSION_PX) {
            return false
        }
        if (cropWidth.toLong() * cropHeight.toLong() < MIN_SPLIT_CROP_AREA_PX.toLong()) {
            return false
        }
        val crowdedOrRejectedHighDet = firstPassAvgProb < CROWDED_OCR_PROB_THRESHOLD &&
            (
                firstPassRawLength >= CROWDED_MIN_RAW_LEN ||
                    (firstPassRejectedAsHallucination && detScore >= HIGH_DET_REJECTED_SCORE)
                )
        val longParagraphSlightlyUncertain = firstPassRawLength >= VERY_LONG_MIN_RAW_LEN &&
            firstPassAvgProb < VERY_LONG_OCR_PROB_THRESHOLD
        return crowdedOrRejectedHighDet || longParagraphSlightlyUncertain
    }

    fun shouldAcceptSplitResult(
        firstRawText: String,
        firstAvgProb: Float,
        firstRejectedAsHallucination: Boolean,
        splitText: String,
        splitAvgProb: Float,
        splitRejectedAsHallucination: Boolean,
        detectedBands: Int = 0,
    ): Boolean {
        if (splitText.isEmpty() || splitRejectedAsHallucination) return false
        if (firstRejectedAsHallucination) return true
        if (splitAvgProb > firstAvgProb + MIN_IMPROVED_PROB_DELTA) return true
        if (
            detectedBands >= MIN_MULTIBAND_COUNT &&
            firstAvgProb < 0.945f &&
            splitAvgProb > firstAvgProb + 0.005f &&
            splitText.length >= (firstRawText.length * 0.85f).toInt()
        ) {
            return true
        }
        return splitAvgProb >= firstAvgProb - MAX_LENGTH_GAIN_PROB_DROP &&
            splitText.length > firstRawText.length + MIN_LENGTH_GAIN_CHARS
    }

    fun planSlices(
        grayPixels: FloatArray,
        cropW: Int,
        cropH: Int,
        isVertical: Boolean,
    ): List<CropSlice> {
        return planSplit(grayPixels, cropW, cropH, isVertical)?.slices.orEmpty()
    }

    fun planSplit(
        grayPixels: FloatArray,
        cropW: Int,
        cropH: Int,
        isVertical: Boolean,
    ): SplitPlan? {
        if (cropW < 32 || cropH < 32 || grayPixels.size < cropW * cropH) return null

        val normPixels = MangaOcrPostProcessor.normalizeGrayscaleForOcr(grayPixels, cropW, cropH)
        val insetX = max(2, (cropW * OUTER_BORDER_IGNORE_RATIO).roundToInt())
        val insetY = max(2, (cropH * OUTER_BORDER_IGNORE_RATIO).roundToInt())
        val ix0 = insetX.coerceIn(0, cropW - 2)
        val ix1 = (cropW - insetX).coerceIn(ix0 + 1, cropW)
        val iy0 = insetY.coerceIn(0, cropH - 2)
        val iy1 = (cropH - insetY).coerceIn(iy0 + 1, cropH)

        val bgLum = estimateDominantBackgroundLuminance(normPixels, cropW, ix0, iy0, ix1, iy1)
        val colInk = IntArray(cropW)
        val rowInk = IntArray(cropH)
        var totalInkPixels = 0

        for (y in iy0 until iy1) {
            val rowOffset = y * cropW
            var rCount = 0
            for (x in ix0 until ix1) {
                if (abs(normPixels[rowOffset + x] - bgLum) >= INK_CONTRAST_THRESHOLD) {
                    colInk[x]++
                    rCount++
                }
            }
            rowInk[y] = rCount
            totalInkPixels += rCount
        }

        if (totalInkPixels < 24) return null

        val innerW = max(1, ix1 - ix0)
        val innerH = max(1, iy1 - iy0)

        val verticalPlan = buildPlanAlongAxis(
            rawCounts = colInk,
            fullSpan = cropW,
            perpSpan = innerH,
            activeStart = ix0,
            activeEnd = ix1,
            axis = SplitAxis.VERTICAL_COLUMNS_RTL,
            cropW = cropW,
            cropH = cropH,
            normPixels = normPixels,
            bgLum = bgLum,
        )
        val horizontalPlan = buildPlanAlongAxis(
            rawCounts = rowInk,
            fullSpan = cropH,
            perpSpan = innerW,
            activeStart = iy0,
            activeEnd = iy1,
            axis = SplitAxis.HORIZONTAL_LINES_TTB,
            cropW = cropW,
            cropH = cropH,
            normPixels = normPixels,
            bgLum = bgLum,
        )

        val vBands = verticalPlan?.detectedBands ?: 0
        val hBands = horizontalPlan?.detectedBands ?: 0
        val vGutters = (vBands - 1).coerceAtLeast(0)
        val hGutters = (hBands - 1).coerceAtLeast(0)

        // Projection-guided axis selection: >=4 clean horizontal lines with <=1 vertical gutter
        // (e.g. square 6-line character bios 162x150) always splits horizontally, and vice versa.
        if (horizontalPlan != null && hBands >= MIN_MULTIBAND_COUNT && vGutters <= 1) {
            return horizontalPlan
        }
        if (verticalPlan != null && vBands >= MIN_MULTIBAND_COUNT && hGutters <= 1) {
            return verticalPlan
        }
        if (verticalPlan == null) return horizontalPlan
        if (horizontalPlan == null) return verticalPlan

        val preferVerticalByGeometry = isVertical || cropH >= cropW * VERTICAL_ASPECT_FLOOR
        val isWideHorizontalGeometry = !isVertical && cropW > cropH * HORIZONTAL_WIDE_ASPECT

        return when {
            isWideHorizontalGeometry && vBands < hBands + 2 -> horizontalPlan
            !isVertical && hBands >= MIN_MULTIBAND_COUNT && hBands >= vBands + 2 -> horizontalPlan
            preferVerticalByGeometry && hBands < vBands + 2 -> verticalPlan
            vBands > hBands -> verticalPlan
            else -> horizontalPlan
        }
    }

    /**
     * Extracts [slice] from full-resolution [grayPixels] (`[cropW] x [cropH]`) and bilinearly resizes it to
     * `[targetSize] x [targetSize]` (`0..255` luminance) without intermediate Android Bitmap allocations.
     */
    fun extractSliceGrayscale224(
        grayPixels: FloatArray,
        cropW: Int,
        cropH: Int,
        slice: CropSlice,
        targetSize: Int = 224,
    ): FloatArray {
        val sx0 = slice.left.coerceIn(0, cropW - 1)
        val sy0 = slice.top.coerceIn(0, cropH - 1)
        val sx1 = slice.right.coerceIn(sx0 + 1, cropW)
        val sy1 = slice.bottom.coerceIn(sy0 + 1, cropH)
        val sliceW = sx1 - sx0
        val sliceH = sy1 - sy0

        // Prevent extreme pancake squash on narrow tall vertical column strips by centering inside virtual
        // background-colored left/right margins capped at MAX_SLICE_ASPECT_RATIO (keep horizontal strips unpadded
        // so top/bottom pad seams are never misread as prolonged dashes).
        val virtualW = if (sliceH > sliceW * MAX_SLICE_ASPECT_RATIO) {
            ceil((sliceH / MAX_SLICE_ASPECT_RATIO).toDouble()).toInt().coerceAtLeast(sliceW)
        } else {
            sliceW
        }
        val virtualH = sliceH
        val needsMarginPad = virtualW > sliceW || virtualH > sliceH
        val padBgLum = if (needsMarginPad) {
            estimateDominantBackgroundLuminance(grayPixels, cropW, sx0, sy0, sx1, sy1)
        } else {
            255f
        }
        val offsetX = (virtualW - sliceW) * 0.5f
        val offsetY = (virtualH - sliceH) * 0.5f

        val out = FloatArray(targetSize * targetSize)
        val scaleX = virtualW.toFloat() / targetSize.toFloat()
        val scaleY = virtualH.toFloat() / targetSize.toFloat()

        for (ty in 0 until targetSize) {
            val virtY = (ty + 0.5f) * scaleY - 0.5f - offsetY
            val outRow = ty * targetSize
            if (virtY < -0.5f || virtY > sliceH - 0.5f) {
                for (tx in 0 until targetSize) {
                    out[outRow + tx] = padBgLum
                }
                continue
            }
            val srcY = (sy0 + virtY).coerceIn(sy0.toFloat(), (sy1 - 1).toFloat())
            val y0 = srcY.toInt()
            val y1 = min(sy1 - 1, y0 + 1)
            val fy = srcY - y0.toFloat()
            val row0 = y0 * cropW
            val row1 = y1 * cropW

            for (tx in 0 until targetSize) {
                val virtX = (tx + 0.5f) * scaleX - 0.5f - offsetX
                if (virtX < -0.5f || virtX > sliceW - 0.5f) {
                    out[outRow + tx] = padBgLum
                    continue
                }
                val srcX = (sx0 + virtX).coerceIn(sx0.toFloat(), (sx1 - 1).toFloat())
                val x0 = srcX.toInt()
                val x1 = min(sx1 - 1, x0 + 1)
                val fx = srcX - x0.toFloat()

                val v00 = grayPixels[row0 + x0]
                val v10 = grayPixels[row0 + x1]
                val v01 = grayPixels[row1 + x0]
                val v11 = grayPixels[row1 + x1]

                val top = v00 + (v10 - v00) * fx
                val bot = v01 + (v11 - v01) * fx
                out[outRow + tx] = top + (bot - top) * fy
            }
        }
        return out
    }

    private fun estimateDominantBackgroundLuminance(
        grayPixels: FloatArray,
        cropW: Int,
        ix0: Int,
        iy0: Int,
        ix1: Int,
        iy1: Int,
    ): Float {
        val hist = IntArray(256)
        var totalWeight = 0
        val borderBandX = max(3, (ix1 - ix0) / 14)
        val borderBandY = max(3, (iy1 - iy0) / 14)

        for (y in iy0 until iy1) {
            val rowOffset = y * cropW
            val nearBorderY = y < iy0 + borderBandY || y >= iy1 - borderBandY
            for (x in ix0 until ix1) {
                val nearBorder = nearBorderY || x < ix0 + borderBandX || x >= ix1 - borderBandX
                val weight = if (nearBorder) 2 else 1
                val bin = grayPixels[rowOffset + x].roundToInt().coerceIn(0, 255)
                hist[bin] += weight
                totalWeight += weight
            }
        }
        if (totalWeight == 0) return 255f

        val p25Target = totalWeight / 4
        val p50Target = totalWeight / 2
        val p75Target = (totalWeight * 3) / 4
        var p25 = 0
        var p50 = 128
        var p75 = 255
        var acc = 0
        var got25 = false
        var got50 = false

        for (bin in 0..255) {
            acc += hist[bin]
            if (!got25 && acc >= p25Target) {
                p25 = bin
                got25 = true
            }
            if (!got50 && acc >= p50Target) {
                p50 = bin
                got50 = true
            }
            if (acc >= p75Target) {
                p75 = bin
                break
            }
        }

        // Light background with dark ink -> bright 75th percentile; dark background with white ink -> 25th percentile.
        return if (p50 >= 128) p75.toFloat() else p25.toFloat()
    }

    private fun buildPlanAlongAxis(
        rawCounts: IntArray,
        fullSpan: Int,
        perpSpan: Int,
        activeStart: Int,
        activeEnd: Int,
        axis: SplitAxis,
        cropW: Int,
        cropH: Int,
        normPixels: FloatArray,
        bgLum: Float,
    ): SplitPlan? {
        val density = FloatArray(fullSpan)
        for (i in activeStart until activeEnd) {
            density[i] = rawCounts[i].toFloat() / perpSpan.toFloat()
        }

        val smoothed = FloatArray(fullSpan)
        var peakDensity = 0f
        for (i in activeStart until activeEnd) {
            val prev = if (i > activeStart) density[i - 1] else density[i]
            val next = if (i + 1 < activeEnd) density[i + 1] else density[i]
            val s = 0.25f * prev + 0.50f * density[i] + 0.25f * next
            smoothed[i] = s
            if (s > peakDensity) peakDensity = s
        }
        if (peakDensity < 0.03f) return null

        val gutterCeiling = min(0.025f, peakDensity * 0.12f).coerceAtLeast(0.008f)
        val isInkPos = BooleanArray(fullSpan)
        for (i in activeStart until activeEnd) {
            isInkPos[i] = smoothed[i] > gutterCeiling
        }

        // 1. Bridge tiny intra-glyph / sub-gutter 1-3px gaps (e.g. parallel strokes inside 川/い/り).
        val minSubGutterPx = if (axis == SplitAxis.HORIZONTAL_LINES_TTB && fullSpan < 200) {
            2
        } else {
            max(3, (fullSpan * 0.014f).toInt())
        }
        var pos = activeStart
        while (pos < activeEnd) {
            if (isInkPos[pos]) {
                pos++
                continue
            }
            val gapStart = pos
            while (pos < activeEnd && !isInkPos[pos]) {
                pos++
            }
            val gapLen = pos - gapStart
            if (gapStart > activeStart && pos < activeEnd && gapLen <= minSubGutterPx) {
                for (g in gapStart until pos) {
                    isInkPos[g] = true
                }
            }
        }

        // 2. Collect raw contiguous ink bands and drop tiny dust specks.
        val minNoiseBandPx = max(3, (fullSpan * 0.014f).toInt())
        val rawBands = ArrayList<Band1D>()
        pos = activeStart
        while (pos < activeEnd) {
            if (!isInkPos[pos]) {
                pos++
                continue
            }
            val start = pos
            var mass = 0f
            while (pos < activeEnd && isInkPos[pos]) {
                mass += density[pos]
                pos++
            }
            val span = pos - start
            if (span >= minNoiseBandPx || mass >= 0.22f) {
                rawBands.add(Band1D(start = start, end = pos, inkMass = mass))
            }
        }

        if (rawBands.size < 2) return null

        // 3. Merge thin furigana / punctuation bands into their attached main column/line so cuts never split ruby.
        val bands = mergeRubyAndSubBands(rawBands, axis)
        if (bands.size < 2) return null

        // For tall multi-column vertical paragraphs (e.g. 290x850 5-column narration where 20+ chars per column
        // would suffer severe 9x vertical squash in 224x224), isolate each RTL column and segment vertically
        // at clean inter-character gaps so every character stays legible in reading order.
        if (
            axis == SplitAxis.VERTICAL_COLUMNS_RTL &&
            bands.size >= 3 &&
            cropH >= TALL_MULTICOL_MIN_HEIGHT_PX &&
            cropH >= cropW * TALL_MULTICOL_ASPECT_RATIO
        ) {
            val minColSpanPx = max(16, (fullSpan * 0.08f).toInt())
            val allColumnCuts = (0 until bands.lastIndex).toList()
            val ascendingColSlices = buildPaddedSlicesFromCuts(
                bands = bands,
                cutAfterBandIndices = allColumnCuts,
                fullSpan = fullSpan,
                minSliceSpanPx = minColSpanPx,
                axis = axis,
                cropW = cropW,
                cropH = cropH,
            )
            if (ascendingColSlices != null) {
                val segmentedRtlSlices = ArrayList<CropSlice>(ascendingColSlices.size * 2)
                for (colSlice in ascendingColSlices.asReversed()) {
                    segmentedRtlSlices.addAll(
                        splitTallSingleColumnVertically(
                            normPixels = normPixels,
                            bgLum = bgLum,
                            cropW = cropW,
                            cropH = cropH,
                            colSlice = colSlice,
                        ),
                    )
                }
                if (segmentedRtlSlices.size >= 2) {
                    return SplitPlan(
                        axis = axis,
                        detectedBands = bands.size,
                        slices = segmentedRtlSlices,
                    )
                }
            }
        }

        val minSliceSpanPx = ceil((fullSpan * MIN_SLICE_SPAN_RATIO).toDouble()).toInt().coerceAtLeast(24)
        val wantThreeSlices = bands.size >= 6 || (bands.size >= 5 && max(fullSpan, perpSpan) >= 420)

        val chosenCutBandIndices: List<Int> = (
            if (wantThreeSlices) {
                selectOptimalTwoCuts(bands, fullSpan, minSliceSpanPx)
            } else {
                null
            }
            ) ?: selectOptimalSingleCut(bands, fullSpan, minSliceSpanPx)?.let(::listOf)
            ?: return null

        val ascendingSlices = buildPaddedSlicesFromCuts(
            bands = bands,
            cutAfterBandIndices = chosenCutBandIndices,
            fullSpan = fullSpan,
            minSliceSpanPx = minSliceSpanPx,
            axis = axis,
            cropW = cropW,
            cropH = cropH,
        ) ?: return null

        val orderedSlices = when (axis) {
            SplitAxis.VERTICAL_COLUMNS_RTL -> ascendingSlices.asReversed()
            SplitAxis.HORIZONTAL_LINES_TTB -> ascendingSlices
        }

        return SplitPlan(
            axis = axis,
            detectedBands = bands.size,
            slices = orderedSlices,
        )
    }

    private fun mergeRubyAndSubBands(
        rawBands: List<Band1D>,
        axis: SplitAxis,
    ): List<Band1D> {
        if (rawBands.size <= 2) return rawBands
        val sortedSpans = rawBands.map { it.span }.sorted()
        val medianSpan = sortedSpans[sortedSpans.size / 2].toFloat().coerceAtLeast(1f)
        val rubyMaxSpan = medianSpan * 0.45f

        val merged = rawBands.toMutableList()
        var idx = 0
        while (idx < merged.size && merged.size > 2) {
            val cur = merged[idx]
            if (cur.span <= rubyMaxSpan) {
                val leftGap = if (idx > 0) cur.start - merged[idx - 1].end else Int.MAX_VALUE
                val rightGap = if (idx + 1 < merged.size) merged[idx + 1].start - cur.end else Int.MAX_VALUE

                // In Japanese vertical text, furigana sits on the right side of its base column (so merge left).
                val mergeWithLeft = when {
                    idx == 0 -> false
                    idx == merged.lastIndex -> true
                    axis == SplitAxis.VERTICAL_COLUMNS_RTL && leftGap <= rightGap + 3 -> true
                    else -> leftGap <= rightGap
                }

                val maxAttachableGap = (medianSpan * 0.65f).roundToInt().coerceAtLeast(6)
                val chosenGap = if (mergeWithLeft) leftGap else rightGap
                if (chosenGap <= maxAttachableGap) {
                    if (mergeWithLeft) {
                        val prev = merged[idx - 1]
                        merged[idx - 1] = Band1D(
                            start = prev.start,
                            end = cur.end,
                            inkMass = prev.inkMass + cur.inkMass,
                        )
                        merged.removeAt(idx)
                        continue
                    } else {
                        val next = merged[idx + 1]
                        merged[idx + 1] = Band1D(
                            start = cur.start,
                            end = next.end,
                            inkMass = cur.inkMass + next.inkMass,
                        )
                        merged.removeAt(idx)
                        continue
                    }
                }
            }
            idx++
        }
        return merged
    }

    private fun selectOptimalSingleCut(
        bands: List<Band1D>,
        fullSpan: Int,
        minSliceSpanPx: Int,
    ): Int? {
        val totalBands = bands.size
        val totalMass = bands.sumOf { it.inkMass.toDouble() }.toFloat().coerceAtLeast(0.001f)
        var bestCut: Int? = null
        var bestCost = Float.POSITIVE_INFINITY
        var prefixMass = 0f

        for (g in 0 until totalBands - 1) {
            prefixMass += bands[g].inkMass
            val gutterW = bands[g + 1].start - bands[g].end
            if (gutterW < 2) continue

            val cutMid = (bands[g].end + bands[g + 1].start) / 2
            val firstSpan = cutMid
            val secondSpan = fullSpan - cutMid
            if (firstSpan < minSliceSpanPx || secondSpan < minSliceSpanPx) continue

            val bandRatio = (g + 1).toFloat() / totalBands.toFloat()
            val spanRatio = firstSpan.toFloat() / fullSpan.toFloat()
            val massRatio = prefixMass / totalMass

            val imbalanceCost = abs(bandRatio - 0.5f) * 1.2f +
                abs(spanRatio - 0.5f) * 1.0f +
                abs(massRatio - 0.5f) * 0.6f
            val gutterBonus = min(0.18f, (gutterW.toFloat() / fullSpan.toFloat()) * 1.5f)
            val cost = imbalanceCost - gutterBonus

            if (cost < bestCost) {
                bestCost = cost
                bestCut = g
            }
        }
        return bestCut
    }

    private fun selectOptimalTwoCuts(
        bands: List<Band1D>,
        fullSpan: Int,
        minSliceSpanPx: Int,
    ): List<Int>? {
        val n = bands.size
        if (n < 5) return null
        var bestPair: List<Int>? = null
        var bestCost = Float.POSITIVE_INFINITY

        for (g1 in 0 until n - 2) {
            val gutterW1 = bands[g1 + 1].start - bands[g1].end
            if (gutterW1 < 2) continue
            val cut1 = (bands[g1].end + bands[g1 + 1].start) / 2
            if (cut1 < minSliceSpanPx) continue

            for (g2 in (g1 + 1) until n - 1) {
                val gutterW2 = bands[g2 + 1].start - bands[g2].end
                if (gutterW2 < 2) continue
                val cut2 = (bands[g2].end + bands[g2 + 1].start) / 2

                val s1 = cut1
                val s2 = cut2 - cut1
                val s3 = fullSpan - cut2
                if (s2 < minSliceSpanPx || s3 < minSliceSpanPx) continue

                val c1 = (g1 + 1).toFloat() / n.toFloat()
                val c2 = (g2 - g1).toFloat() / n.toFloat()
                val c3 = (n - 1 - g2).toFloat() / n.toFloat()
                val target = 1f / 3f

                val bandImbalance = abs(c1 - target) + abs(c2 - target) + abs(c3 - target)
                val spanImbalance = abs(s1.toFloat() / fullSpan - target) +
                    abs(s2.toFloat() / fullSpan - target) +
                    abs(s3.toFloat() / fullSpan - target)
                val gutterBonus = min(0.20f, ((gutterW1 + gutterW2).toFloat() / fullSpan.toFloat()))
                val cost = bandImbalance * 1.1f + spanImbalance - gutterBonus

                if (cost < bestCost) {
                    bestCost = cost
                    bestPair = listOf(g1, g2)
                }
            }
        }
        return bestPair
    }

    private fun buildPaddedSlicesFromCuts(
        bands: List<Band1D>,
        cutAfterBandIndices: List<Int>,
        fullSpan: Int,
        minSliceSpanPx: Int,
        axis: SplitAxis,
        cropW: Int,
        cropH: Int,
    ): List<CropSlice>? {
        val groupStarts = ArrayList<Int>(cutAfterBandIndices.size + 1)
        val groupEnds = ArrayList<Int>(cutAfterBandIndices.size + 1)
        var curFirstBand = 0
        for (cutIdx in cutAfterBandIndices) {
            groupStarts.add(curFirstBand)
            groupEnds.add(cutIdx)
            curFirstBand = cutIdx + 1
        }
        groupStarts.add(curFirstBand)
        groupEnds.add(bands.lastIndex)

        val slices = ArrayList<CropSlice>(groupStarts.size)
        for (g in groupStarts.indices) {
            val firstBandIdx = groupStarts[g]
            val lastBandIdx = groupEnds[g]

            val sliceStart = if (firstBandIdx == 0) {
                0
            } else {
                val prevInkEnd = bands[firstBandIdx - 1].end
                val curInkStart = bands[firstBandIdx].start
                val gutterW = (curInkStart - prevInkEnd).coerceAtLeast(1)
                val mid = (prevInkEnd + curInkStart) / 2
                val pad = min(6, gutterW / 4)
                val safeFloor = (prevInkEnd + max(1, gutterW / 5)).coerceAtMost(mid)
                (mid - pad).coerceAtLeast(safeFloor)
            }

            val sliceEnd = if (lastBandIdx == bands.lastIndex) {
                fullSpan
            } else {
                val curInkEnd = bands[lastBandIdx].end
                val nextInkStart = bands[lastBandIdx + 1].start
                val gutterW = (nextInkStart - curInkEnd).coerceAtLeast(1)
                val mid = (curInkEnd + nextInkStart) / 2
                val pad = min(6, gutterW / 4)
                val safeCeiling = (nextInkStart - max(1, gutterW / 5)).coerceAtLeast(mid)
                (mid + pad).coerceAtMost(safeCeiling)
            }

            if (sliceEnd - sliceStart < minSliceSpanPx) {
                return null
            }

            val cropSlice = when (axis) {
                SplitAxis.VERTICAL_COLUMNS_RTL -> CropSlice(
                    left = sliceStart,
                    top = 0,
                    right = sliceEnd,
                    bottom = cropH,
                )
                SplitAxis.HORIZONTAL_LINES_TTB -> CropSlice(
                    left = 0,
                    top = sliceStart,
                    right = cropW,
                    bottom = sliceEnd,
                )
            }
            slices.add(cropSlice)
        }
        return slices
    }

    private fun splitTallSingleColumnVertically(
        normPixels: FloatArray,
        bgLum: Float,
        cropW: Int,
        cropH: Int,
        colSlice: CropSlice,
    ): List<CropSlice> {
        val x0 = (colSlice.left + 2).coerceIn(0, cropW - 1)
        val x1 = (colSlice.right - 2).coerceIn(x0 + 1, cropW)
        val colW = x1 - x0
        val rowInk = IntArray(cropH)
        var firstInkY = -1
        var lastInkY = -1

        for (y in 0 until cropH) {
            val rowOffset = y * cropW
            var count = 0
            for (x in x0 until x1) {
                if (abs(normPixels[rowOffset + x] - bgLum) >= INK_CONTRAST_THRESHOLD) {
                    count++
                }
            }
            rowInk[y] = count
            if (count > 0) {
                if (firstInkY < 0) firstInkY = y
                lastInkY = y
            }
        }

        if (firstInkY < 0 || lastInkY <= firstInkY) return emptyList()

        val padTop = (firstInkY - 12).coerceAtLeast(0)
        val padBottom = (lastInkY + 13).coerceAtMost(cropH)
        val inkSpan = lastInkY - firstInkY + 1
        if (inkSpan < 320) {
            return listOf(CropSlice(left = colSlice.left, top = padTop, right = colSlice.right, bottom = padBottom))
        }

        if (inkSpan >= 920) {
            val t1 = firstInkY + inkSpan / 3
            val t2 = firstInkY + (inkSpan * 2) / 3
            val win = max(24, (inkSpan * 0.16f).roundToInt())
            val cut1 = findBestHorizontalCharacterGap(
                rowInk = rowInk,
                colW = colW,
                targetY = t1,
                searchStart = (t1 - win).coerceAtLeast(firstInkY + 60),
                searchEnd = (t1 + win).coerceAtMost(t2 - 60),
            )
            val cut2 = findBestHorizontalCharacterGap(
                rowInk = rowInk,
                colW = colW,
                targetY = t2,
                searchStart = (t2 - win).coerceAtLeast((cut1 ?: t1) + 80),
                searchEnd = (t2 + win).coerceAtMost(lastInkY - 60),
            )
            if (cut1 != null && cut2 != null && cut2 - cut1 >= 100) {
                return listOf(
                    CropSlice(colSlice.left, padTop, colSlice.right, (cut1 + 3).coerceAtMost(padBottom)),
                    CropSlice(
                        colSlice.left,
                        (cut1 - 3).coerceAtLeast(padTop),
                        colSlice.right,
                        (cut2 + 3).coerceAtMost(padBottom),
                    ),
                    CropSlice(colSlice.left, (cut2 - 3).coerceAtLeast(padTop), colSlice.right, padBottom),
                )
            }
        }

        val midY = firstInkY + inkSpan / 2
        val win = max(28, (inkSpan * 0.22f).roundToInt())
        val cutMid = findBestHorizontalCharacterGap(
            rowInk = rowInk,
            colW = colW,
            targetY = midY,
            searchStart = (midY - win).coerceAtLeast(firstInkY + 60),
            searchEnd = (midY + win).coerceAtMost(lastInkY - 60),
        )
        return if (cutMid != null) {
            listOf(
                CropSlice(colSlice.left, padTop, colSlice.right, (cutMid + 3).coerceAtMost(padBottom)),
                CropSlice(colSlice.left, (cutMid - 3).coerceAtLeast(padTop), colSlice.right, padBottom),
            )
        } else {
            listOf(CropSlice(colSlice.left, padTop, colSlice.right, padBottom))
        }
    }

    private fun findBestHorizontalCharacterGap(
        rowInk: IntArray,
        colW: Int,
        targetY: Int,
        searchStart: Int,
        searchEnd: Int,
    ): Int? {
        if (searchEnd <= searchStart + 2) return null
        val maxGapInk = max(1, (colW * 0.04f).toInt())

        // Prefer contiguous zero-ink or near-zero-ink inter-character horizontal gaps closest to targetY.
        var bestY: Int? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var y = searchStart
        while (y < searchEnd) {
            if (rowInk[y] > maxGapInk) {
                y++
                continue
            }
            val gStart = y
            var minInkInRun = rowInk[y]
            while (y < searchEnd && rowInk[y] <= maxGapInk) {
                if (rowInk[y] < minInkInRun) minInkInRun = rowInk[y]
                y++
            }
            val gLen = y - gStart
            val gMid = (gStart + y) / 2
            val score = min(14, gLen) * 3.0f - abs(gMid - targetY) * 0.16f - minInkInRun * 6.0f
            if (score > bestScore) {
                bestScore = score
                bestY = gMid
            }
        }
        return bestY
    }
}
