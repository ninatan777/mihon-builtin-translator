package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure JVM pixel-level bubble-interior masking and floating-text stroke inpainting for [CanvasTypesetter].
 *
 * - Mode A ([InpaintMode.BUBBLE_INTERIOR_FILL]): floods uniform speech bubble interiors from the inner 60% core
 *   without crossing closed black bubble outlines, so curved borders are 100% preserved.
 * - Mode B ([InpaintMode.STROKE_MASK_INPAINT]): segments Japanese ink strokes (and adjacent white halos) over
 *   screentones, clothes, or open backgrounds while protecting straight structural panel borders, then inpaints
 *   only the masked stroke pixels via wavefront + Dirichlet harmonic boundary diffusion.
 */
internal object TypesetterInpainter {

    private const val ROI_MARGIN_RATIO = 0.12f
    private const val MIN_ROI_MARGIN_PX = 8
    private const val INNER_CORE_INSET_RATIO = 0.20f
    private const val INNER_INTRUSION_INSET_RATIO = 0.15f

    private const val BUBBLE_BG_COLOR_TOLERANCE = 38
    private const val BUBBLE_BORDER_EROSION_CONTRAST = 26
    private const val MIN_BUBBLE_BG_COVERAGE = 0.38f
    private const val MIN_SAFE_INTERIOR_COVERAGE = 0.56f
    private const val MAX_EXTERIOR_CORE_INTRUSION = 0.12f
    private const val MAX_BUBBLE_BG_STD_DEV = 12.5f
    private const val MAX_MID_GRAY_BUBBLE_STD_DEV = 7.5f
    private const val MAX_BUBBLE_HALF_GRADIENT_LUM = 15f
    private const val MIN_LIGHT_BUBBLE_LUM = 208f
    private const val MAX_DARK_BUBBLE_LUM = 52f
    private const val MIN_TIGHTENED_LAYOUT_RATIO = 0.68f

    private const val HALFTONE_TINY_DOT_MAX_AREA = 6
    private const val HALFTONE_MIN_TINY_COMPONENTS = 16
    private const val HALFTONE_TINY_COMPONENT_RATIO = 0.55f
    private const val HALFTONE_TINY_PIXEL_RATIO = 0.008f

    private const val ADAPTIVE_LIGHT_BG_THRESHOLD_LUM = 120f
    private const val EXTREME_CLUTTER_STD_DEV_THRESHOLD = 52f
    private const val HARMONIC_DIFFUSION_ITERATIONS = 10

    const val DARK_INK_COLOR = 0xFF181818.toInt()
    const val LIGHT_INK_COLOR = 0xFFF5F5F5.toInt()
    const val LIGHT_STROKE_COLOR = 0xFFFFFFFF.toInt()
    const val DARK_STROKE_COLOR = 0xFF141414.toInt()

    private val DX4 = intArrayOf(1, -1, 0, 0)
    private val DY4 = intArrayOf(0, 0, 1, -1)
    private val DX8 = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
    private val DY8 = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)

    enum class InpaintMode {
        BUBBLE_INTERIOR_FILL,
        STROKE_MASK_INPAINT,
        NO_ERASE_FLOATING,
    }

    data class NormalizedBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float
            get() = (right - left).coerceAtLeast(0f)

        val height: Float
            get() = (bottom - top).coerceAtLeast(0f)

        val centerX: Float
            get() = (left + right) * 0.5f

        val centerY: Float
            get() = (top + bottom) * 0.5f
    }

    data class RoiBounds(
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

    data class InpaintResult(
        val mode: InpaintMode,
        val layoutBox: NormalizedBox,
        val backgroundColor: Int,
        val textColor: Int,
        val strokeColor: Int,
        val modifiedPixelCount: Int,
        val backgroundLuminance: Float,
        val backgroundStdDev: Float,
        val needsClutterGlow: Boolean,
    )

    fun computeRoiBounds(
        blockRect: NormalizedBox,
        imageWidth: Int,
        imageHeight: Int,
    ): RoiBounds? {
        if (imageWidth <= 1 || imageHeight <= 1) return null
        if (blockRect.width < 4f || blockRect.height < 4f) return null

        val marginX = max(MIN_ROI_MARGIN_PX, (blockRect.width * ROI_MARGIN_RATIO).roundToInt())
        val marginY = max(MIN_ROI_MARGIN_PX, (blockRect.height * ROI_MARGIN_RATIO).roundToInt())

        val left = (floor(blockRect.left.toDouble()).toInt() - marginX).coerceIn(0, imageWidth - 1)
        val top = (floor(blockRect.top.toDouble()).toInt() - marginY).coerceIn(0, imageHeight - 1)
        val right = (ceil(blockRect.right.toDouble()).toInt() + marginX).coerceIn(left + 1, imageWidth)
        val bottom = (ceil(blockRect.bottom.toDouble()).toInt() + marginY).coerceIn(top + 1, imageHeight)
        return RoiBounds(left = left, top = top, right = right, bottom = bottom)
    }

    /**
     * Convenience entry point for pure-JVM tests operating on a full-image [pixels] buffer.
     */
    fun inpaintFullImage(
        pixels: IntArray,
        imageWidth: Int,
        imageHeight: Int,
        block: TextBlock,
        sfxMode: SfxTranslationMode = SfxTranslationMode.TRANSLATE_ALL,
    ): InpaintResult? {
        if (imageWidth <= 1 || imageHeight <= 1 || pixels.size < imageWidth * imageHeight) return null
        val clamped = NormalizedBox(
            left = block.left.coerceIn(0f, imageWidth.toFloat()),
            top = block.top.coerceIn(0f, imageHeight.toFloat()),
            right = block.right.coerceIn(0f, imageWidth.toFloat()),
            bottom = block.bottom.coerceIn(0f, imageHeight.toFloat()),
        )
        val roi = computeRoiBounds(clamped, imageWidth, imageHeight) ?: return null
        val roiW = roi.width
        val roiH = roi.height
        val roiPixels = IntArray(roiW * roiH)
        for (y in 0 until roiH) {
            System.arraycopy(
                pixels,
                (roi.top + y) * imageWidth + roi.left,
                roiPixels,
                y * roiW,
                roiW,
            )
        }

        val outcome = inpaintRoi(
            roiPixels = roiPixels,
            roiWidth = roiW,
            roiHeight = roiH,
            roiLeft = roi.left,
            roiTop = roi.top,
            blockRect = clamped,
            isFreeText = block.isFreeText,
            isSfx = block.isSfx,
            sfxMode = sfxMode,
            explicitBackgroundColor = block.backgroundColor,
            explicitTextColor = block.textColor,
        )

        if (outcome.modifiedPixelCount > 0) {
            for (y in 0 until roiH) {
                System.arraycopy(
                    roiPixels,
                    y * roiW,
                    pixels,
                    (roi.top + y) * imageWidth + roi.left,
                    roiW,
                )
            }
        }
        return outcome
    }

    fun inpaintRoi(
        roiPixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        roiLeft: Int,
        roiTop: Int,
        blockRect: NormalizedBox,
        isFreeText: Boolean,
        isSfx: Boolean,
        sfxMode: SfxTranslationMode,
        explicitBackgroundColor: Int? = null,
        explicitTextColor: Int? = null,
    ): InpaintResult {
        val rx0 = floor((blockRect.left - roiLeft).toDouble()).toInt().coerceIn(0, roiWidth - 1)
        val ry0 = floor((blockRect.top - roiTop).toDouble()).toInt().coerceIn(0, roiHeight - 1)
        val rx1 = ceil((blockRect.right - roiLeft).toDouble()).toInt().coerceIn(rx0 + 1, roiWidth)
        val ry1 = ceil((blockRect.bottom - roiTop).toDouble()).toInt().coerceIn(ry0 + 1, roiHeight)

        if (isSfx && sfxMode == SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE) {
            val stats = computeRegionLuminanceStats(roiPixels, roiWidth, rx0, ry0, rx1, ry1)
            val bgColor = explicitBackgroundColor?.let(::withOpaqueAlpha) ?: stats.averageColor
            val fgColor = explicitTextColor?.let(::withOpaqueAlpha) ?: adaptiveTextColor(stats.meanLum)
            val strokeColor = explicitBackgroundColor?.let(::withOpaqueAlpha) ?: contrastingStrokeForText(fgColor)
            return InpaintResult(
                mode = InpaintMode.NO_ERASE_FLOATING,
                layoutBox = blockRect,
                backgroundColor = bgColor,
                textColor = fgColor,
                strokeColor = strokeColor,
                modifiedPixelCount = 0,
                backgroundLuminance = stats.meanLum,
                backgroundStdDev = stats.stdDevLum,
                needsClutterGlow = false,
            )
        }

        if (!isFreeText) {
            val bubbleOutcome = tryInpaintClosedSpeechBubble(
                roiPixels = roiPixels,
                roiW = roiWidth,
                roiH = roiHeight,
                roiLeft = roiLeft,
                roiTop = roiTop,
                blockRect = blockRect,
                rx0 = rx0,
                ry0 = ry0,
                rx1 = rx1,
                ry1 = ry1,
                explicitBackgroundColor = explicitBackgroundColor,
                explicitTextColor = explicitTextColor,
            )
            if (bubbleOutcome != null) {
                return bubbleOutcome
            }
        }

        return inpaintFloatingTextStrokes(
            roiPixels = roiPixels,
            roiW = roiWidth,
            roiH = roiHeight,
            blockRect = blockRect,
            rx0 = rx0,
            ry0 = ry0,
            rx1 = rx1,
            ry1 = ry1,
            explicitBackgroundColor = explicitBackgroundColor,
            explicitTextColor = explicitTextColor,
        )
    }

    private fun tryInpaintClosedSpeechBubble(
        roiPixels: IntArray,
        roiW: Int,
        roiH: Int,
        roiLeft: Int,
        roiTop: Int,
        blockRect: NormalizedBox,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        explicitBackgroundColor: Int?,
        explicitTextColor: Int?,
    ): InpaintResult? {
        val rectW = rx1 - rx0
        val rectH = ry1 - ry0
        if (rectW < 8 || rectH < 8) return null
        val roiArea = roiW * roiH
        val rectArea = rectW * rectH

        // 1. Sample dominant background strictly from the inner 60% core of rect.
        val cx0 = (rx0 + (rectW * INNER_CORE_INSET_RATIO).toInt()).coerceIn(rx0, rx1 - 1)
        val cx1 = (rx1 - (rectW * INNER_CORE_INSET_RATIO).toInt()).coerceIn(cx0 + 1, rx1)
        val cy0 = (ry0 + (rectH * INNER_CORE_INSET_RATIO).toInt()).coerceIn(ry0, ry1 - 1)
        val cy1 = (ry1 - (rectH * INNER_CORE_INSET_RATIO).toInt()).coerceIn(cy0 + 1, ry1)

        val bgColor = explicitBackgroundColor?.let(::withOpaqueAlpha)
            ?: sampleInnerCoreBubbleBackground(roiPixels, roiW, rx0, ry0, rx1, ry1, cx0, cy0, cx1, cy1)

        // 2. Find the largest 4-connected matching seed component inside the inner 60% core.
        val queue = IntArray(roiArea)
        val coreSeedMask = findLargestMatchingCoreComponent(
            roiPixels = roiPixels,
            roiW = roiW,
            roiArea = roiArea,
            cx0 = cx0,
            cy0 = cy0,
            cx1 = cx1,
            cy1 = cy1,
            bgColor = bgColor,
            tolerance = BUBBLE_BG_COLOR_TOLERANCE,
            queue = queue,
        ) ?: return null

        // 3. 4-connected BFS flood-fill from the core seed across matching background pixels.
        // 4-connectivity ensures diagonal 1px black bubble outlines cannot be leaked across.
        val interiorBgMask = BooleanArray(roiArea)
        var head = 0
        var tail = 0
        for (idx in coreSeedMask) {
            interiorBgMask[idx] = true
            queue[tail++] = idx
        }
        while (head < tail) {
            val cur = queue[head++]
            val x = cur % roiW
            val y = cur / roiW
            for (d in 0 until 4) {
                val nx = x + DX4[d]
                val ny = y + DY4[d]
                if (nx !in 0 until roiW || ny !in 0 until roiH) continue
                val nIdx = ny * roiW + nx
                if (!interiorBgMask[nIdx] && colorMatches(roiPixels[nIdx], bgColor, BUBBLE_BG_COLOR_TOLERANCE)) {
                    interiorBgMask[nIdx] = true
                    queue[tail++] = nIdx
                }
            }
        }

        // Validate interior background coverage, flatness, and gradient uniformity inside rect.
        var bgCountInRect = 0
        var lumSum = 0.0
        var lumSqSum = 0.0
        var topHalfSum = 0.0
        var topHalfCount = 0
        var bottomHalfSum = 0.0
        var bottomHalfCount = 0
        var leftHalfSum = 0.0
        var leftHalfCount = 0
        var rightHalfSum = 0.0
        var rightHalfCount = 0
        val midX = (rx0 + rx1) / 2
        val midY = (ry0 + ry1) / 2

        for (y in ry0 until ry1) {
            val rowOffset = y * roiW
            for (x in rx0 until rx1) {
                val idx = rowOffset + x
                if (!interiorBgMask[idx]) continue
                bgCountInRect++
                val pLum = pixelLuminance(roiPixels[idx]).toDouble()
                lumSum += pLum
                lumSqSum += pLum * pLum
                if (y < midY) {
                    topHalfSum += pLum
                    topHalfCount++
                } else {
                    bottomHalfSum += pLum
                    bottomHalfCount++
                }
                if (x < midX) {
                    leftHalfSum += pLum
                    leftHalfCount++
                } else {
                    rightHalfSum += pLum
                    rightHalfCount++
                }
            }
        }

        if (bgCountInRect.toFloat() / rectArea.toFloat() < MIN_BUBBLE_BG_COVERAGE) return null

        val bgMeanLum = (lumSum / bgCountInRect.toDouble()).toFloat()
        val bgVariance = (lumSqSum / bgCountInRect.toDouble() - (lumSum / bgCountInRect) * (lumSum / bgCountInRect))
            .coerceAtLeast(0.0)
        val bgStdDev = sqrt(bgVariance).toFloat()
        if (bgStdDev > MAX_BUBBLE_BG_STD_DEV) return null

        if (topHalfCount > 4 && bottomHalfCount > 4) {
            val vDiff = abs(topHalfSum / topHalfCount - bottomHalfSum / bottomHalfCount).toFloat()
            if (vDiff > MAX_BUBBLE_HALF_GRADIENT_LUM) return null
        }
        if (leftHalfCount > 4 && rightHalfCount > 4) {
            val hDiff = abs(leftHalfSum / leftHalfCount - rightHalfSum / rightHalfCount).toFloat()
            if (hDiff > MAX_BUBBLE_HALF_GRADIENT_LUM) return null
        }

        // Mid-gray tones without an enclosing border are open shading/clothing, not speech bubbles.
        if (bgMeanLum in (MAX_DARK_BUBBLE_LUM + 0.01f)..<MIN_LIGHT_BUBBLE_LUM) {
            if (bgStdDev > MAX_MID_GRAY_BUBBLE_STD_DEV) return null
            val touchedEdges = countTouchedRoiEdges(interiorBgMask, roiW, roiH)
            if (touchedEdges >= 2) return null
        }

        // 4. Exterior 8-connected BFS on !interiorBgMask seeded from all 4 ROI borders.
        // Covers outside artwork and the closed black bubble border while never reaching enclosed glyphs.
        val exteriorMask = BooleanArray(roiArea)
        head = 0
        tail = 0

        fun seedExteriorIfEligible(x: Int, y: Int) {
            val idx = y * roiW + x
            if (!interiorBgMask[idx] && !exteriorMask[idx]) {
                exteriorMask[idx] = true
                queue[tail++] = idx
            }
        }

        for (x in 0 until roiW) {
            seedExteriorIfEligible(x, 0)
            seedExteriorIfEligible(x, roiH - 1)
        }
        for (y in 1 until roiH - 1) {
            seedExteriorIfEligible(0, y)
            seedExteriorIfEligible(roiW - 1, y)
        }

        while (head < tail) {
            val cur = queue[head++]
            val x = cur % roiW
            val y = cur / roiW
            for (d in 0 until 8) {
                val nx = x + DX8[d]
                val ny = y + DY8[d]
                if (nx !in 0 until roiW || ny !in 0 until roiH) continue
                val nIdx = ny * roiW + nx
                if (!interiorBgMask[nIdx] && !exteriorMask[nIdx]) {
                    exteriorMask[nIdx] = true
                    queue[tail++] = nIdx
                }
            }
        }

        // 5. Check safeInterior (!exteriorMask) coverage, external artwork intrusion, and halftone dot patterns.
        var safeCountInRect = 0
        val ix0 = (rx0 + (rectW * INNER_INTRUSION_INSET_RATIO).toInt()).coerceIn(rx0, rx1 - 1)
        val ix1 = (rx1 - (rectW * INNER_INTRUSION_INSET_RATIO).toInt()).coerceIn(ix0 + 1, rx1)
        val iy0 = (ry0 + (rectH * INNER_INTRUSION_INSET_RATIO).toInt()).coerceIn(ry0, ry1 - 1)
        val iy1 = (ry1 - (rectH * INNER_INTRUSION_INSET_RATIO).toInt()).coerceIn(iy0 + 1, ry1)
        val inner70Area = max(1, (ix1 - ix0) * (iy1 - iy0))
        var exteriorIntrusionInInner70 = 0

        for (y in ry0 until ry1) {
            val rowOffset = y * roiW
            val inInnerY = y in iy0 until iy1
            for (x in rx0 until rx1) {
                val idx = rowOffset + x
                if (!exteriorMask[idx]) {
                    safeCountInRect++
                } else if (inInnerY && x in ix0 until ix1) {
                    exteriorIntrusionInInner70++
                }
            }
        }

        if (safeCountInRect.toFloat() / rectArea.toFloat() < MIN_SAFE_INTERIOR_COVERAGE) return null
        if (exteriorIntrusionInInner70.toFloat() / inner70Area.toFloat() > MAX_EXTERIOR_CORE_INTRUSION) return null

        if (looksLikeHalftoneScreentone(interiorBgMask, exteriorMask, roiW, rx0, ry0, rx1, ry1, queue)) {
            return null
        }

        // 6. Erode safeInterior by 1px adjacent to contrasting exterior pixels, clipped to rect (+ <=2% max).
        val padX = min(2, (rectW * 0.02f).roundToInt())
        val padY = min(2, (rectH * 0.02f).roundToInt())
        val clipX0 = (rx0 - padX).coerceAtLeast(0)
        val clipX1 = (rx1 + padX).coerceAtMost(roiW)
        val clipY0 = (ry0 - padY).coerceAtLeast(0)
        val clipY1 = (ry1 + padY).coerceAtMost(roiH)

        val fillMask = BooleanArray(roiArea)
        var fillCount = 0
        for (y in clipY0 until clipY1) {
            val rowOffset = y * roiW
            for (x in clipX0 until clipX1) {
                val idx = rowOffset + x
                if (exteriorMask[idx]) continue
                var touchesContrastingExterior = false
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in 0 until roiW || ny !in 0 until roiH) continue
                    val nIdx = ny * roiW + nx
                    if (
                        exteriorMask[nIdx] &&
                        !colorMatches(roiPixels[nIdx], bgColor, BUBBLE_BORDER_EROSION_CONTRAST)
                    ) {
                        touchesContrastingExterior = true
                        break
                    }
                }
                if (!touchesContrastingExterior) {
                    fillMask[idx] = true
                    fillCount++
                }
            }
        }

        if (fillCount == 0) return null

        var modifiedPixels = 0
        for (y in clipY0 until clipY1) {
            val rowOffset = y * roiW
            for (x in clipX0 until clipX1) {
                val idx = rowOffset + x
                if (fillMask[idx] && roiPixels[idx] != bgColor) {
                    roiPixels[idx] = bgColor
                    modifiedPixels++
                }
            }
        }

        val tightenedBox = computeTightenedBubbleLayoutBox(
            exteriorMask = exteriorMask,
            roiW = roiW,
            roiLeft = roiLeft,
            roiTop = roiTop,
            blockRect = blockRect,
            rx0 = rx0,
            ry0 = ry0,
            rx1 = rx1,
            ry1 = ry1,
            cx0 = cx0,
            cy0 = cy0,
            cx1 = cx1,
            cy1 = cy1,
        )

        val fgColor = explicitTextColor?.let(::withOpaqueAlpha) ?: adaptiveTextColor(bgMeanLum)
        return InpaintResult(
            mode = InpaintMode.BUBBLE_INTERIOR_FILL,
            layoutBox = tightenedBox,
            backgroundColor = bgColor,
            textColor = fgColor,
            strokeColor = bgColor,
            modifiedPixelCount = modifiedPixels,
            backgroundLuminance = bgMeanLum,
            backgroundStdDev = bgStdDev,
            needsClutterGlow = false,
        )
    }

    private fun sampleInnerCoreBubbleBackground(
        roiPixels: IntArray,
        roiW: Int,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        cx0: Int,
        cy0: Int,
        cx1: Int,
        cy1: Int,
    ): Int {
        val bucketCounts = IntArray(512)
        val bucketSumR = LongArray(512)
        val bucketSumG = LongArray(512)
        val bucketSumB = LongArray(512)
        var coreTotal = 0

        for (y in cy0 until cy1) {
            val rowOffset = y * roiW
            for (x in cx0 until cx1) {
                val argb = roiPixels[rowOffset + x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                val bucket = ((r shr 5) shl 6) or ((g shr 5) shl 3) or (b shr 5)
                bucketCounts[bucket]++
                bucketSumR[bucket] += r.toLong()
                bucketSumG[bucket] += g.toLong()
                bucketSumB[bucket] += b.toLong()
                coreTotal++
            }
        }

        var topBucket = 0
        var topCount = 0
        var bestBrightBucket = -1
        var bestBrightCount = 0

        for (i in bucketCounts.indices) {
            val c = bucketCounts[i]
            if (c <= 0) continue
            if (c > topCount) {
                topCount = c
                topBucket = i
            }
            val meanR = (bucketSumR[i] / c).toInt()
            val meanG = (bucketSumG[i] / c).toInt()
            val meanB = (bucketSumB[i] / c).toInt()
            if (luminance(meanR, meanG, meanB) >= 205f && c > bestBrightCount) {
                bestBrightCount = c
                bestBrightBucket = i
            }
        }

        if (topCount == 0) return LIGHT_STROKE_COLOR

        var chosenBucket = topBucket
        val topR = (bucketSumR[topBucket] / topCount).toInt()
        val topG = (bucketSumG[topBucket] / topCount).toInt()
        val topB = (bucketSumB[topBucket] / topCount).toInt()
        val topLum = luminance(topR, topG, topB)

        // Guard small speech bubbles with a bold centered glyph so thick black ink isn't mistaken for dark bg.
        if (
            topLum < 55f &&
            bestBrightBucket >= 0 &&
            bestBrightCount >= (coreTotal * 0.22f).toInt()
        ) {
            var ringBright = 0
            var ringDark = 0
            for (y in ry0 until ry1) {
                val rowOffset = y * roiW
                val inCoreY = y in cy0 until cy1
                for (x in rx0 until rx1) {
                    if (inCoreY && x in cx0 until cx1) continue
                    val pLum = pixelLuminance(roiPixels[rowOffset + x])
                    if (pLum >= 200f) {
                        ringBright++
                    } else if (pLum <= 60f) {
                        ringDark++
                    }
                }
            }
            if (ringBright > ringDark) {
                chosenBucket = bestBrightBucket
            }
        }

        val chosenCount = bucketCounts[chosenBucket].coerceAtLeast(1)
        val r = (bucketSumR[chosenBucket] / chosenCount).toInt().coerceIn(0, 255)
        val g = (bucketSumG[chosenBucket] / chosenCount).toInt().coerceIn(0, 255)
        val b = (bucketSumB[chosenBucket] / chosenCount).toInt().coerceIn(0, 255)
        return packRgb(r, g, b)
    }

    private fun findLargestMatchingCoreComponent(
        roiPixels: IntArray,
        roiW: Int,
        roiArea: Int,
        cx0: Int,
        cy0: Int,
        cx1: Int,
        cy1: Int,
        bgColor: Int,
        tolerance: Int,
        queue: IntArray,
    ): IntArray? {
        val visited = BooleanArray(roiArea)
        var bestComponent: IntArray? = null
        var bestSize = 0
        val coreArea = max(1, (cx1 - cx0) * (cy1 - cy0))
        val minRequiredSeed = max(4, coreArea / 12)

        for (y in cy0 until cy1) {
            val rowOffset = y * roiW
            for (x in cx0 until cx1) {
                val startIdx = rowOffset + x
                if (visited[startIdx] || !colorMatches(roiPixels[startIdx], bgColor, tolerance)) {
                    continue
                }
                var head = 0
                var tail = 0
                visited[startIdx] = true
                queue[tail++] = startIdx

                while (head < tail) {
                    val cur = queue[head++]
                    val px = cur % roiW
                    val py = cur / roiW
                    for (d in 0 until 4) {
                        val nx = px + DX4[d]
                        val ny = py + DY4[d]
                        if (nx !in cx0 until cx1 || ny !in cy0 until cy1) continue
                        val nIdx = ny * roiW + nx
                        if (!visited[nIdx] && colorMatches(roiPixels[nIdx], bgColor, tolerance)) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }

                if (tail > bestSize) {
                    bestSize = tail
                    bestComponent = queue.copyOf(tail)
                }
            }
        }

        return if (bestSize >= minRequiredSeed) bestComponent else null
    }

    private fun countTouchedRoiEdges(mask: BooleanArray, roiW: Int, roiH: Int): Int {
        var topTouched = false
        var bottomTouched = false
        var leftTouched = false
        var rightTouched = false

        for (x in 0 until roiW) {
            if (mask[x]) topTouched = true
            if (mask[(roiH - 1) * roiW + x]) bottomTouched = true
        }
        for (y in 0 until roiH) {
            if (mask[y * roiW]) leftTouched = true
            if (mask[y * roiW + (roiW - 1)]) rightTouched = true
        }

        var count = 0
        if (topTouched) count++
        if (bottomTouched) count++
        if (leftTouched) count++
        if (rightTouched) count++
        return count
    }

    private fun looksLikeHalftoneScreentone(
        interiorBgMask: BooleanArray,
        exteriorMask: BooleanArray,
        roiW: Int,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        queue: IntArray,
    ): Boolean {
        val visited = BooleanArray(interiorBgMask.size)
        var totalComponents = 0
        var tinyDotComponents = 0
        var tinyDotPixels = 0

        for (y in ry0 until ry1) {
            val rowOffset = y * roiW
            for (x in rx0 until rx1) {
                val startIdx = rowOffset + x
                if (visited[startIdx] || interiorBgMask[startIdx] || exteriorMask[startIdx]) {
                    continue
                }
                totalComponents++
                var head = 0
                var tail = 0
                visited[startIdx] = true
                queue[tail++] = startIdx

                while (head < tail) {
                    val cur = queue[head++]
                    val px = cur % roiW
                    val py = cur / roiW
                    for (d in 0 until 8) {
                        val nx = px + DX8[d]
                        val ny = py + DY8[d]
                        if (nx !in rx0 until rx1 || ny !in ry0 until ry1) continue
                        val nIdx = ny * roiW + nx
                        if (!visited[nIdx] && !interiorBgMask[nIdx] && !exteriorMask[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }

                if (tail <= HALFTONE_TINY_DOT_MAX_AREA) {
                    tinyDotComponents++
                    tinyDotPixels += tail
                }
            }
        }

        if (tinyDotComponents < HALFTONE_MIN_TINY_COMPONENTS) return false
        val rectArea = max(1, (rx1 - rx0) * (ry1 - ry0))
        val tinyCompRatio = tinyDotComponents.toFloat() / max(1, totalComponents).toFloat()
        val tinyPixelRatio = tinyDotPixels.toFloat() / rectArea.toFloat()
        return tinyCompRatio >= HALFTONE_TINY_COMPONENT_RATIO || tinyPixelRatio >= HALFTONE_TINY_PIXEL_RATIO
    }

    private fun computeTightenedBubbleLayoutBox(
        exteriorMask: BooleanArray,
        roiW: Int,
        roiLeft: Int,
        roiTop: Int,
        blockRect: NormalizedBox,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        cx0: Int,
        cy0: Int,
        cx1: Int,
        cy1: Int,
    ): NormalizedBox {
        var rowLeftSum = 0f
        var rowRightSum = 0f
        var validRows = 0

        for (y in cy0 until cy1) {
            val rowOffset = y * roiW
            var firstX = -1
            var lastX = -1
            for (x in rx0 until rx1) {
                if (!exteriorMask[rowOffset + x]) {
                    if (firstX < 0) firstX = x
                    lastX = x
                }
            }
            if (firstX >= 0 && lastX > firstX) {
                rowLeftSum += firstX.toFloat()
                rowRightSum += (lastX + 1).toFloat()
                validRows++
            }
        }

        var colTopSum = 0f
        var colBottomSum = 0f
        var validCols = 0

        for (x in cx0 until cx1) {
            var firstY = -1
            var lastY = -1
            for (y in ry0 until ry1) {
                if (!exteriorMask[y * roiW + x]) {
                    if (firstY < 0) firstY = y
                    lastY = y
                }
            }
            if (firstY >= 0 && lastY > firstY) {
                colTopSum += firstY.toFloat()
                colBottomSum += (lastY + 1).toFloat()
                validCols++
            }
        }

        if (validRows == 0 || validCols == 0) return blockRect

        var newLeft = (roiLeft + rowLeftSum / validRows).coerceIn(blockRect.left, blockRect.right)
        var newRight = (roiLeft + rowRightSum / validRows).coerceIn(newLeft, blockRect.right)
        var newTop = (roiTop + colTopSum / validCols).coerceIn(blockRect.top, blockRect.bottom)
        var newBottom = (roiTop + colBottomSum / validCols).coerceIn(newTop, blockRect.bottom)

        val minWidth = blockRect.width * MIN_TIGHTENED_LAYOUT_RATIO
        if (newRight - newLeft < minWidth) {
            val mid = ((newLeft + newRight) * 0.5f).coerceIn(
                blockRect.left + minWidth * 0.5f,
                blockRect.right - minWidth * 0.5f,
            )
            newLeft = (mid - minWidth * 0.5f).coerceAtLeast(blockRect.left)
            newRight = (mid + minWidth * 0.5f).coerceAtMost(blockRect.right)
        }

        val minHeight = blockRect.height * MIN_TIGHTENED_LAYOUT_RATIO
        if (newBottom - newTop < minHeight) {
            val mid = ((newTop + newBottom) * 0.5f).coerceIn(
                blockRect.top + minHeight * 0.5f,
                blockRect.bottom - minHeight * 0.5f,
            )
            newTop = (mid - minHeight * 0.5f).coerceAtLeast(blockRect.top)
            newBottom = (mid + minHeight * 0.5f).coerceAtMost(blockRect.bottom)
        }

        return NormalizedBox(
            left = newLeft,
            top = newTop,
            right = newRight,
            bottom = newBottom,
        )
    }

    private fun inpaintFloatingTextStrokes(
        roiPixels: IntArray,
        roiW: Int,
        roiH: Int,
        blockRect: NormalizedBox,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        explicitBackgroundColor: Int?,
        explicitTextColor: Int?,
    ): InpaintResult {
        val roiArea = roiW * roiH
        val rectW = rx1 - rx0
        val rectH = ry1 - ry0

        val lum = FloatArray(roiArea)
        for (i in 0 until roiArea) {
            lum[i] = pixelLuminance(roiPixels[i])
        }

        val lumIntegral = buildLuminanceIntegral(lum, roiW, roiH)
        val globalBgLum = estimateMedianBackgroundLuminance(lum, roiW, roiH, rx0, ry0, rx1, ry1)
        val protectedBorderMask = detectStructuralPanelBorders(lum, roiW, roiH, globalBgLum)

        // 1. Segment candidate ink pixels vs local non-ink background inside rect (+2px margin).
        val sx0 = (rx0 - 3).coerceAtLeast(0)
        val sy0 = (ry0 - 3).coerceAtLeast(0)
        val sx1 = (rx1 + 3).coerceAtMost(roiW)
        val sy1 = (ry1 + 3).coerceAtMost(roiH)
        val winRadius = max(7, min(roiW, roiH) / 7)

        val rawCandidateMask = BooleanArray(roiArea)
        val detectDarkStrokes = globalBgLum >= 95f
        val detectBrightStrokes = globalBgLum < 130f
        val isDarkBgScene = globalBgLum < 110f

        for (y in sy0 until sy1) {
            val rowOffset = y * roiW
            for (x in sx0 until sx1) {
                val idx = rowOffset + x
                if (protectedBorderMask[idx]) continue
                val pLum = lum[idx]
                val localMean = queryLocalMeanLuminance(lumIntegral, roiW, roiH, x, y, winRadius)

                val isDarkInk = detectDarkStrokes && (
                    pLum <= min(105f, localMean - 26f) ||
                        (pLum <= 55f && localMean >= 80f)
                    )
                val isBrightInk = detectBrightStrokes && (
                    if (isDarkBgScene) {
                        pLum >= max(globalBgLum + 20f, localMean + 16f) ||
                            pLum >= globalBgLum + 32f
                    } else {
                        pLum >= max(160f, localMean + 28f) ||
                            (pLum >= 205f && localMean <= 165f)
                    }
                    )
                if (isDarkInk || isBrightInk) {
                    rawCandidateMask[idx] = true
                }
            }
        }

        // 2. Filter connected components so isolated tiny halftone screentone dots and external artwork stay intact.
        val strokeMask = filterGlyphStrokeComponents(
            rawCandidateMask = rawCandidateMask,
            roiW = roiW,
            roiH = roiH,
            rx0 = rx0,
            ry0 = ry0,
            rx1 = rx1,
            ry1 = ry1,
            sx0 = sx0,
            sy0 = sy0,
            sx1 = sx1,
            sy1 = sy1,
        )

        // 3. Absorb adjacent pure-white outline halo (lum > 240) touching dark ink when local bg lum < 220
        // (and dark outline touching white ink on dark/mid backgrounds).
        val haloBoxX0 = (rx0 - 3).coerceAtLeast(0)
        val haloBoxY0 = (ry0 - 3).coerceAtLeast(0)
        val haloBoxX1 = (rx1 + 3).coerceAtMost(roiW)
        val haloBoxY1 = (ry1 + 3).coerceAtMost(roiH)

        if (globalBgLum < 220f) {
            val haloSteps = ((min(rectW, rectH) * 0.055f).roundToInt()).coerceIn(3, 6)
            absorbAdjacentHalo(
                strokeMask = strokeMask,
                protectedBorderMask = protectedBorderMask,
                lum = lum,
                lumIntegral = lumIntegral,
                roiW = roiW,
                roiH = roiH,
                bx0 = haloBoxX0,
                by0 = haloBoxY0,
                bx1 = haloBoxX1,
                by1 = haloBoxY1,
                winRadius = winRadius,
                steps = haloSteps,
                absorbWhiteHalo = true,
            )
        }
        if (globalBgLum in 40f..145f) {
            absorbAdjacentHalo(
                strokeMask = strokeMask,
                protectedBorderMask = protectedBorderMask,
                lum = lum,
                lumIntegral = lumIntegral,
                roiW = roiW,
                roiH = roiH,
                bx0 = haloBoxX0,
                by0 = haloBoxY0,
                bx1 = haloBoxX1,
                by1 = haloBoxY1,
                winRadius = winRadius,
                steps = 3,
                absorbWhiteHalo = false,
            )
        }
        if (isDarkBgScene) {
            absorbBrightStrokeFringesOnDarkBg(
                strokeMask = strokeMask,
                protectedBorderMask = protectedBorderMask,
                lum = lum,
                globalBgLum = globalBgLum,
                roiW = roiW,
                roiH = roiH,
                bx0 = haloBoxX0,
                by0 = haloBoxY0,
                bx1 = haloBoxX1,
                by1 = haloBoxY1,
                steps = 3,
            )
        } else if (globalBgLum >= 220f) {
            absorbDarkStrokeFringesOnBrightBg(
                strokeMask = strokeMask,
                protectedBorderMask = protectedBorderMask,
                lum = lum,
                globalBgLum = globalBgLum,
                roiW = roiW,
                roiH = roiH,
                bx0 = haloBoxX0,
                by0 = haloBoxY0,
                bx1 = haloBoxX1,
                by1 = haloBoxY1,
                steps = 3,
            )
        }

        // 4. Dilate 2-4px to erase anti-aliased stroke fringes while keeping protected panel borders untouched.
        val baseDilation = ((min(rectW, rectH) * 0.026f).roundToInt()).coerceIn(2, 4)
        val dilationRadius = if (isDarkBgScene) max(3, baseDilation) else baseDilation
        val finalMask = dilateStrokeMask(
            strokeMask = strokeMask,
            protectedBorderMask = protectedBorderMask,
            roiW = roiW,
            roiH = roiH,
            bx0 = haloBoxX0,
            by0 = haloBoxY0,
            bx1 = haloBoxX1,
            by1 = haloBoxY1,
            radius = dilationRadius,
        )

        // 5. Inpaint ONLY masked pixels via wavefront initialization + Dirichlet harmonic boundary diffusion.
        val modifiedPixels = diffuseMaskedPixels(
            roiPixels = roiPixels,
            mask = finalMask,
            roiW = roiW,
            roiH = roiH,
        )

        // 6. Measure post-inpaint local background luminance & clutter variance for adaptive Chinese typography.
        val postStats = computeRegionLuminanceStats(roiPixels, roiW, rx0, ry0, rx1, ry1)
        val bgColor = explicitBackgroundColor?.let(::withOpaqueAlpha) ?: postStats.averageColor
        val fgColor = explicitTextColor?.let(::withOpaqueAlpha) ?: adaptiveTextColor(postStats.meanLum)
        val strokeColor = explicitBackgroundColor?.let(::withOpaqueAlpha) ?: contrastingStrokeForText(fgColor)
        val needsClutterGlow = postStats.stdDevLum >= EXTREME_CLUTTER_STD_DEV_THRESHOLD

        return InpaintResult(
            mode = InpaintMode.STROKE_MASK_INPAINT,
            layoutBox = blockRect,
            backgroundColor = bgColor,
            textColor = fgColor,
            strokeColor = strokeColor,
            modifiedPixelCount = modifiedPixels,
            backgroundLuminance = postStats.meanLum,
            backgroundStdDev = postStats.stdDevLum,
            needsClutterGlow = needsClutterGlow,
        )
    }

    private fun detectStructuralPanelBorders(
        lum: FloatArray,
        roiW: Int,
        roiH: Int,
        globalBgLum: Float,
    ): BooleanArray {
        val protected = BooleanArray(roiW * roiH)
        // Only treat runs significantly darker than the background as structural black panel borders;
        // on dark-gray scenes (e.g. #3A3A3A bgLum=58), the background itself must never be locked as a border.
        val darkThreshold = min(82f, globalBgLum - 22f)
        if (darkThreshold < 8f) return protected
        val minVerticalLen = max(10, (roiH * 0.45f).roundToInt())
        val maxVerticalThick = max(10, roiW / 6)

        for (x in 0 until roiW) {
            var y = 0
            while (y < roiH) {
                if (lum[y * roiW + x] > darkThreshold) {
                    y++
                    continue
                }
                val runStart = y
                while (y < roiH && lum[y * roiW + x] <= darkThreshold) {
                    y++
                }
                val runEnd = y
                val runLen = runEnd - runStart
                val touchesEdge = runStart == 0 || runEnd == roiH
                if (touchesEdge && runLen >= minVerticalLen) {
                    val midY = (runStart + runEnd) / 2
                    var leftX = x
                    while (leftX > 0 && lum[midY * roiW + (leftX - 1)] <= darkThreshold) leftX--
                    var rightX = x
                    while (rightX < roiW - 1 && lum[midY * roiW + (rightX + 1)] <= darkThreshold) rightX++
                    if (rightX - leftX + 1 <= maxVerticalThick) {
                        for (py in runStart until runEnd) {
                            protected[py * roiW + x] = true
                        }
                    }
                }
            }
        }

        val minHorizontalLen = max(10, (roiW * 0.45f).roundToInt())
        val maxHorizontalThick = max(10, roiH / 6)

        for (y in 0 until roiH) {
            val rowOffset = y * roiW
            var x = 0
            while (x < roiW) {
                if (lum[rowOffset + x] > darkThreshold) {
                    x++
                    continue
                }
                val runStart = x
                while (x < roiW && lum[rowOffset + x] <= darkThreshold) {
                    x++
                }
                val runEnd = x
                val runLen = runEnd - runStart
                val touchesEdge = runStart == 0 || runEnd == roiW
                if (touchesEdge && runLen >= minHorizontalLen) {
                    val midX = (runStart + runEnd) / 2
                    var topY = y
                    while (topY > 0 && lum[(topY - 1) * roiW + midX] <= darkThreshold) topY--
                    var botY = y
                    while (botY < roiH - 1 && lum[(botY + 1) * roiW + midX] <= darkThreshold) botY++
                    if (botY - topY + 1 <= maxHorizontalThick) {
                        for (px in runStart until runEnd) {
                            protected[rowOffset + px] = true
                        }
                    }
                }
            }
        }

        return protected
    }

    private fun filterGlyphStrokeComponents(
        rawCandidateMask: BooleanArray,
        roiW: Int,
        roiH: Int,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        sx0: Int,
        sy0: Int,
        sx1: Int,
        sy1: Int,
    ): BooleanArray {
        val roiArea = roiW * roiH
        val visited = BooleanArray(roiArea)
        val confirmedStrokes = BooleanArray(roiArea)
        val queue = IntArray(roiArea)
        val smallPunctuationCandidates = ArrayList<IntArray>()

        val minDim = min(rx1 - rx0, ry1 - ry0)
        val minStrokeArea = if (minDim < 36) 6 else 10
        val minStrokeSpan = if (minDim < 36) 4 else 5

        for (y in sy0 until sy1) {
            val rowOffset = y * roiW
            for (x in sx0 until sx1) {
                val startIdx = rowOffset + x
                if (visited[startIdx] || !rawCandidateMask[startIdx]) continue

                var head = 0
                var tail = 0
                visited[startIdx] = true
                queue[tail++] = startIdx

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var insideRectCount = 0

                while (head < tail) {
                    val cur = queue[head++]
                    val px = cur % roiW
                    val py = cur / roiW
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                    if (py < minY) minY = py
                    if (py > maxY) maxY = py
                    if (px in rx0 until rx1 && py in ry0 until ry1) {
                        insideRectCount++
                    }

                    for (d in 0 until 8) {
                        val nx = px + DX8[d]
                        val ny = py + DY8[d]
                        if (nx !in sx0 until sx1 || ny !in sy0 until sy1) continue
                        val nIdx = ny * roiW + nx
                        if (!visited[nIdx] && rawCandidateMask[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }

                if (insideRectCount * 2 < tail) {
                    // Predominantly outside rect -> surrounding artwork, leave untouched.
                    continue
                }

                val span = max(maxX - minX + 1, maxY - minY + 1)
                if (tail >= minStrokeArea || span >= minStrokeSpan) {
                    for (i in 0 until tail) {
                        val idx = queue[i]
                        val px = idx % roiW
                        val py = idx / roiW
                        if (px in rx0 until rx1 && py in ry0 until ry1) {
                            confirmedStrokes[idx] = true
                        }
                    }
                } else if (tail >= 3 && insideRectCount == tail) {
                    smallPunctuationCandidates.add(queue.copyOf(tail))
                }
            }
        }

        // Keep genuine dakuten / small punctuation dots close to main strokes, but never periodic halftone dot grids.
        if (smallPunctuationCandidates.size in 1..22) {
            for (smallComp in smallPunctuationCandidates) {
                val nearConfirmed = smallComp.any { idx ->
                    val px = idx % roiW
                    val py = idx / roiW
                    isWithinDistanceOfMask(confirmedStrokes, roiW, roiH, px, py, radius = 5)
                }
                if (nearConfirmed) {
                    for (idx in smallComp) {
                        confirmedStrokes[idx] = true
                    }
                }
            }
        }

        return confirmedStrokes
    }

    private fun isWithinDistanceOfMask(
        mask: BooleanArray,
        roiW: Int,
        roiH: Int,
        cx: Int,
        cy: Int,
        radius: Int,
    ): Boolean {
        val y0 = (cy - radius).coerceAtLeast(0)
        val y1 = (cy + radius).coerceAtMost(roiH - 1)
        val x0 = (cx - radius).coerceAtLeast(0)
        val x1 = (cx + radius).coerceAtMost(roiW - 1)
        for (y in y0..y1) {
            val rowOffset = y * roiW
            for (x in x0..x1) {
                if (mask[rowOffset + x]) return true
            }
        }
        return false
    }

    private fun absorbAdjacentHalo(
        strokeMask: BooleanArray,
        protectedBorderMask: BooleanArray,
        lum: FloatArray,
        lumIntegral: DoubleArray,
        roiW: Int,
        roiH: Int,
        bx0: Int,
        by0: Int,
        bx1: Int,
        by1: Int,
        winRadius: Int,
        steps: Int,
        absorbWhiteHalo: Boolean,
    ) {
        var frontier = ArrayList<Int>()
        for (y in by0 until by1) {
            val rowOffset = y * roiW
            for (x in bx0 until bx1) {
                val idx = rowOffset + x
                if (!strokeMask[idx]) continue
                val matchesSeedPolarity = if (absorbWhiteHalo) lum[idx] <= 125f else lum[idx] >= 150f
                if (matchesSeedPolarity) {
                    frontier.add(idx)
                }
            }
        }

        repeat(steps) {
            if (frontier.isEmpty()) return
            val nextFrontier = ArrayList<Int>()
            for (cur in frontier) {
                val x = cur % roiW
                val y = cur / roiW
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in bx0 until bx1 || ny !in by0 until by1) continue
                    val nIdx = ny * roiW + nx
                    if (strokeMask[nIdx] || protectedBorderMask[nIdx]) continue

                    val nLum = lum[nIdx]
                    val localMean = queryLocalMeanLuminance(lumIntegral, roiW, roiH, nx, ny, winRadius)
                    val shouldAbsorb = if (absorbWhiteHalo) {
                        nLum > 240f && localMean < 220f
                    } else {
                        nLum < 22f && localMean > 42f
                    }
                    if (shouldAbsorb) {
                        strokeMask[nIdx] = true
                        nextFrontier.add(nIdx)
                    }
                }
            }
            frontier = nextFrontier
        }
    }

    private fun absorbBrightStrokeFringesOnDarkBg(
        strokeMask: BooleanArray,
        protectedBorderMask: BooleanArray,
        lum: FloatArray,
        globalBgLum: Float,
        roiW: Int,
        roiH: Int,
        bx0: Int,
        by0: Int,
        bx1: Int,
        by1: Int,
        steps: Int,
    ) {
        val fringeFloor = globalBgLum + 8f
        var frontier = ArrayList<Int>()
        for (y in by0 until by1) {
            val rowOffset = y * roiW
            for (x in bx0 until bx1) {
                val idx = rowOffset + x
                if (strokeMask[idx]) {
                    frontier.add(idx)
                }
            }
        }
        repeat(steps) {
            if (frontier.isEmpty()) return
            val next = ArrayList<Int>()
            for (cur in frontier) {
                val x = cur % roiW
                val y = cur / roiW
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in bx0 until bx1 || ny !in by0 until by1) continue
                    val nIdx = ny * roiW + nx
                    if (strokeMask[nIdx] || protectedBorderMask[nIdx]) continue
                    if (lum[nIdx] >= fringeFloor) {
                        strokeMask[nIdx] = true
                        next.add(nIdx)
                    }
                }
            }
            frontier = next
        }
    }

    private fun absorbDarkStrokeFringesOnBrightBg(
        strokeMask: BooleanArray,
        protectedBorderMask: BooleanArray,
        lum: FloatArray,
        globalBgLum: Float,
        roiW: Int,
        roiH: Int,
        bx0: Int,
        by0: Int,
        bx1: Int,
        by1: Int,
        steps: Int,
    ) {
        val fringeCeiling = globalBgLum - 8f
        var frontier = ArrayList<Int>()
        for (y in by0 until by1) {
            val rowOffset = y * roiW
            for (x in bx0 until bx1) {
                val idx = rowOffset + x
                if (strokeMask[idx]) {
                    frontier.add(idx)
                }
            }
        }
        repeat(steps) {
            if (frontier.isEmpty()) return
            val next = ArrayList<Int>()
            for (cur in frontier) {
                val x = cur % roiW
                val y = cur / roiW
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in bx0 until bx1 || ny !in by0 until by1) continue
                    val nIdx = ny * roiW + nx
                    if (strokeMask[nIdx] || protectedBorderMask[nIdx]) continue
                    if (lum[nIdx] <= fringeCeiling) {
                        strokeMask[nIdx] = true
                        next.add(nIdx)
                    }
                }
            }
            frontier = next
        }
    }

    private fun dilateStrokeMask(
        strokeMask: BooleanArray,
        protectedBorderMask: BooleanArray,
        roiW: Int,
        roiH: Int,
        bx0: Int,
        by0: Int,
        bx1: Int,
        by1: Int,
        radius: Int,
    ): BooleanArray {
        val dilated = BooleanArray(roiW * roiH)
        val rSqLimit = radius * radius + 1
        for (y in by0 until by1) {
            val rowOffset = y * roiW
            for (x in bx0 until bx1) {
                if (!strokeMask[rowOffset + x]) continue
                val ny0 = (y - radius).coerceAtLeast(by0)
                val ny1 = (y + radius).coerceAtMost(by1 - 1)
                val nx0 = (x - radius).coerceAtLeast(bx0)
                val nx1 = (x + radius).coerceAtMost(bx1 - 1)
                for (ny in ny0..ny1) {
                    val dy = ny - y
                    val nRow = ny * roiW
                    for (nx in nx0..nx1) {
                        val dx = nx - x
                        if (dx * dx + dy * dy <= rSqLimit) {
                            val nIdx = nRow + nx
                            if (!protectedBorderMask[nIdx]) {
                                dilated[nIdx] = true
                            }
                        }
                    }
                }
            }
        }
        return dilated
    }

    private fun diffuseMaskedPixels(
        roiPixels: IntArray,
        mask: BooleanArray,
        roiW: Int,
        roiH: Int,
    ): Int {
        val roiArea = roiW * roiH
        var maskedCount = 0
        for (i in 0 until roiArea) {
            if (mask[i]) maskedCount++
        }
        if (maskedCount == 0 || maskedCount == roiArea) return 0

        // 1. Wavefront BFS seed from immediate unmasked Dirichlet boundary pixels.
        val resolved = BooleanArray(roiArea) { idx -> !mask[idx] }
        val waveQueue = IntArray(maskedCount)
        var head = 0
        var tail = 0

        for (y in 0 until roiH) {
            val rowOffset = y * roiW
            for (x in 0 until roiW) {
                val idx = rowOffset + x
                if (!mask[idx]) continue
                var hasUnmaskedNeighbor = false
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx in 0 until roiW && ny in 0 until roiH && !mask[ny * roiW + nx]) {
                        hasUnmaskedNeighbor = true
                        break
                    }
                }
                if (hasUnmaskedNeighbor) {
                    waveQueue[tail++] = idx
                    // Temporarily mark queued via mask check; resolved flips once RGB is initialized
                }
            }
        }

        val queued = BooleanArray(roiArea)
        for (i in 0 until tail) {
            queued[waveQueue[i]] = true
        }

        while (head < tail) {
            val ringEnd = tail
            // Compute average of already-resolved neighbors for the current wavefront ring
            for (qPos in head until ringEnd) {
                val idx = waveQueue[qPos]
                val x = idx % roiW
                val y = idx / roiW
                var sumR = 0
                var sumG = 0
                var sumB = 0
                var weightSum = 0
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in 0 until roiW || ny !in 0 until roiH) continue
                    val nIdx = ny * roiW + nx
                    if (!resolved[nIdx]) continue
                    val w = if (d < 4) 3 else 2
                    val argb = roiPixels[nIdx]
                    sumR += ((argb shr 16) and 0xFF) * w
                    sumG += ((argb shr 8) and 0xFF) * w
                    sumB += (argb and 0xFF) * w
                    weightSum += w
                }
                if (weightSum > 0) {
                    roiPixels[idx] = packRgb(sumR / weightSum, sumG / weightSum, sumB / weightSum)
                }
            }
            // Mark ring resolved and enqueue next inner ring
            for (qPos in head until ringEnd) {
                val idx = waveQueue[qPos]
                resolved[idx] = true
                val x = idx % roiW
                val y = idx / roiW
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in 0 until roiW || ny !in 0 until roiH) continue
                    val nIdx = ny * roiW + nx
                    if (mask[nIdx] && !queued[nIdx]) {
                        queued[nIdx] = true
                        waveQueue[tail++] = nIdx
                    }
                }
            }
            head = ringEnd
        }

        // 2. Alternating forward/backward Gauss-Seidel harmonic smoothing over masked pixels only.
        for (iter in 0 until HARMONIC_DIFFUSION_ITERATIONS) {
            val indicesRange = if (iter % 2 == 0) {
                0 until tail
            } else {
                (tail - 1) downTo 0
            }
            for (qPos in indicesRange) {
                val idx = waveQueue[qPos]
                val x = idx % roiW
                val y = idx / roiW
                var sumR = 0
                var sumG = 0
                var sumB = 0
                var weightSum = 0
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx !in 0 until roiW || ny !in 0 until roiH) continue
                    val w = if (d < 4) 3 else 2
                    val argb = roiPixels[ny * roiW + nx]
                    sumR += ((argb shr 16) and 0xFF) * w
                    sumG += ((argb shr 8) and 0xFF) * w
                    sumB += (argb and 0xFF) * w
                    weightSum += w
                }
                if (weightSum > 0) {
                    roiPixels[idx] = packRgb(sumR / weightSum, sumG / weightSum, sumB / weightSum)
                }
            }
        }

        return tail
    }

    private fun buildLuminanceIntegral(
        lum: FloatArray,
        roiW: Int,
        roiH: Int,
    ): DoubleArray {
        val stride = roiW + 1
        val integral = DoubleArray(stride * (roiH + 1))
        for (y in 0 until roiH) {
            var rowSum = 0.0
            val srcRow = y * roiW
            val prevIntRow = y * stride
            val curIntRow = (y + 1) * stride
            for (x in 0 until roiW) {
                rowSum += lum[srcRow + x].toDouble()
                integral[curIntRow + x + 1] = integral[prevIntRow + x + 1] + rowSum
            }
        }
        return integral
    }

    private fun queryLocalMeanLuminance(
        integral: DoubleArray,
        roiW: Int,
        roiH: Int,
        cx: Int,
        cy: Int,
        radius: Int,
    ): Float {
        val x0 = (cx - radius).coerceAtLeast(0)
        val y0 = (cy - radius).coerceAtLeast(0)
        val x1 = (cx + radius + 1).coerceAtMost(roiW)
        val y1 = (cy + radius + 1).coerceAtMost(roiH)
        val count = max(1, (x1 - x0) * (y1 - y0))
        val stride = roiW + 1
        val sum = integral[y1 * stride + x1] -
            integral[y0 * stride + x1] -
            integral[y1 * stride + x0] +
            integral[y0 * stride + x0]
        return (sum / count.toDouble()).toFloat()
    }

    private fun estimateMedianBackgroundLuminance(
        lum: FloatArray,
        roiW: Int,
        roiH: Int,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
    ): Float {
        val hist = IntArray(256)
        var totalWeight = 0
        for (y in 0 until roiH) {
            val rowOffset = y * roiW
            val inRectY = y in ry0 until ry1
            for (x in 0 until roiW) {
                val inRect = inRectY && x in rx0 until rx1
                val weight = if (inRect) 1 else 2
                val bin = lum[rowOffset + x].roundToInt().coerceIn(0, 255)
                hist[bin] += weight
                totalWeight += weight
            }
        }
        if (totalWeight == 0) return 255f
        val half = totalWeight / 2
        var cumulative = 0
        for (bin in 0..255) {
            cumulative += hist[bin]
            if (cumulative >= half) return bin.toFloat()
        }
        return 255f
    }

    private data class RegionLuminanceStats(
        val meanLum: Float,
        val stdDevLum: Float,
        val averageColor: Int,
    )

    private fun computeRegionLuminanceStats(
        roiPixels: IntArray,
        roiW: Int,
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
    ): RegionLuminanceStats {
        var count = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var lumSum = 0.0
        var lumSqSum = 0.0

        for (y in ry0 until ry1) {
            val rowOffset = y * roiW
            for (x in rx0 until rx1) {
                val argb = roiPixels[rowOffset + x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                sumR += r.toLong()
                sumG += g.toLong()
                sumB += b.toLong()
                val l = luminance(r, g, b).toDouble()
                lumSum += l
                lumSqSum += l * l
                count++
            }
        }
        if (count == 0) {
            return RegionLuminanceStats(
                meanLum = 255f,
                stdDevLum = 0f,
                averageColor = LIGHT_STROKE_COLOR,
            )
        }
        val mean = lumSum / count.toDouble()
        val variance = (lumSqSum / count.toDouble() - mean * mean).coerceAtLeast(0.0)
        val avgColor = packRgb(
            (sumR / count).toInt().coerceIn(0, 255),
            (sumG / count).toInt().coerceIn(0, 255),
            (sumB / count).toInt().coerceIn(0, 255),
        )
        return RegionLuminanceStats(
            meanLum = mean.toFloat(),
            stdDevLum = sqrt(variance).toFloat(),
            averageColor = avgColor,
        )
    }

    fun adaptiveTextColor(localLuminance: Float): Int {
        return if (localLuminance >= ADAPTIVE_LIGHT_BG_THRESHOLD_LUM) {
            DARK_INK_COLOR
        } else {
            LIGHT_INK_COLOR
        }
    }

    fun contrastingStrokeForText(textColor: Int): Int {
        return if (pixelLuminance(textColor) < 128f) {
            LIGHT_STROKE_COLOR
        } else {
            DARK_STROKE_COLOR
        }
    }

    private fun colorMatches(a: Int, b: Int, tolerance: Int): Boolean {
        val dr = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
        if (dr > tolerance) return false
        val dg = abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
        if (dg > tolerance) return false
        val db = abs((a and 0xFF) - (b and 0xFF))
        return db <= tolerance
    }

    private fun withOpaqueAlpha(color: Int): Int {
        return (0xFF shl 24) or (color and 0x00FFFFFF)
    }

    private fun packRgb(r: Int, g: Int, b: Int): Int {
        return (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }

    internal fun pixelLuminance(argb: Int): Float {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return luminance(r, g, b)
    }

    private fun luminance(r: Int, g: Int, b: Int): Float {
        return 0.299f * r + 0.587f * g + 0.114f * b
    }
}
