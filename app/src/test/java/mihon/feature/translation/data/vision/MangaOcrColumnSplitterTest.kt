package mihon.feature.translation.data.vision

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import mihon.feature.translation.data.vision.MangaOcrColumnSplitter.SplitAxis
import org.junit.jupiter.api.Test

class MangaOcrColumnSplitterTest {

    @Test
    fun `5-column vertical narration splits RIGHT-TO-LEFT into 2 balanced slices keeping furigana attached`() {
        val cropW = 280
        val cropH = 230
        val gray = FloatArray(cropW * cropH) { 248f }

        // 5 main vertical columns (with realistic 2px intra-glyph stroke gaps) + furigana attached to col #4
        val mainColumns = listOf(
            26..48,
            76..98,
            126..148,
            176..198,
            232..254,
        )
        for (y in 20 until cropH - 20) {
            // Simulate vertical character spacing without creating full-width horizontal gutters
            for ((colIdx, xRange) in mainColumns.withIndex()) {
                if ((y + colIdx * 7) % 19 in 16..18) continue
                for (x in xRange) {
                    // 2px intra-glyph sub-gutter gap inside column (must NOT split a single column)
                    if (x == xRange.first + 10 || x == xRange.first + 11) continue
                    gray[y * cropW + x] = 18f
                }
            }
            // Thin furigana column 3px to the right of column #4 (x in 201..206)
            if (y % 11 !in 8..10) {
                for (x in 201..206) {
                    gray[y * cropW + x] = 24f
                }
            }
        }

        // Note: 230 >= 280 * 0.72, so even when isVertical=false (wider than tall), vertical RTL is chosen!
        val plan = MangaOcrColumnSplitter.planSplit(
            grayPixels = gray,
            cropW = cropW,
            cropH = cropH,
            isVertical = false,
        )
        plan shouldNotBe null
        val resolved = plan!!
        resolved.axis shouldBe SplitAxis.VERTICAL_COLUMNS_RTL
        resolved.detectedBands shouldBe 5
        resolved.slices shouldHaveSize 2

        val rightSlice = resolved.slices[0]
        val leftSlice = resolved.slices[1]

        // Ordered RIGHT-TO-LEFT for Japanese vertical reading order
        rightSlice.right shouldBe cropW
        leftSlice.left shouldBe 0
        rightSlice.left shouldBeGreaterThan leftSlice.left

        val minAllowedWidth = (cropW * 0.18f).toInt()
        rightSlice.width shouldBeGreaterThanOrEqual minAllowedWidth
        leftSlice.width shouldBeGreaterThanOrEqual minAllowedWidth

        // Cut sits cleanly inside either gutter [99..125] or gutter [149..175], never crossing column or furigana ink!
        val validCutInGutter2 = rightSlice.left in 99..125 && leftSlice.right in 99..126
        val validCutInGutter3 = rightSlice.left in 149..175 && leftSlice.right in 149..176
        (validCutInGutter2 || validCutInGutter3) shouldBe true

        // Extracted 224x224 slices retain crisp ink contrast for Manga-OCR
        val right224 = MangaOcrColumnSplitter.extractSliceGrayscale224(gray, cropW, cropH, rightSlice)
        val left224 = MangaOcrColumnSplitter.extractSliceGrayscale224(gray, cropW, cropH, leftSlice)
        MangaOcrPostProcessor.hasSufficientInkContrast(right224) shouldBe true
        MangaOcrPostProcessor.hasSufficientInkContrast(left224) shouldBe true
    }

    @Test
    fun `7-column inverse white-on-black narration splits RIGHT-TO-LEFT into 3 balanced slices`() {
        val cropW = 440
        val cropH = 220
        val gray = FloatArray(cropW * cropH) { 12f }

        // 7 vertical white-ink columns on dark background
        val colStarts = listOf(22, 82, 142, 202, 262, 322, 382)
        for (y in 18 until cropH - 18) {
            for ((i, x0) in colStarts.withIndex()) {
                if ((y + i * 5) % 17 in 14..16) continue
                for (x in x0 until (x0 + 32)) {
                    gray[y * cropW + x] = 242f
                }
            }
        }

        val plan = MangaOcrColumnSplitter.planSplit(
            grayPixels = gray,
            cropW = cropW,
            cropH = cropH,
            isVertical = true,
        )
        plan shouldNotBe null
        val resolved = plan!!
        resolved.axis shouldBe SplitAxis.VERTICAL_COLUMNS_RTL
        resolved.detectedBands shouldBe 7
        resolved.slices shouldHaveSize 3

        // Strict RIGHT-TO-LEFT ordering across all 3 slices
        resolved.slices[0].right shouldBe cropW
        resolved.slices[2].left shouldBe 0
        resolved.slices[0].left shouldBeGreaterThan resolved.slices[1].left
        resolved.slices[1].left shouldBeGreaterThan resolved.slices[2].left

        val minSpan = (cropW * 0.18f).toInt()
        for (slice in resolved.slices) {
            slice.width shouldBeGreaterThanOrEqual minSpan
        }
    }

    @Test
    fun `wide multi-line horizontal paragraph splits TOP-TO-BOTTOM into balanced strips`() {
        val cropW = 340
        val cropH = 190
        val gray = FloatArray(cropW * cropH) { 250f }

        // 4 horizontal lines of dense Japanese recap text
        val lineRanges = listOf(
            20..38,
            62..80,
            104..122,
            146..164,
        )
        for ((lineIdx, yRange) in lineRanges.withIndex()) {
            for (x in 22 until cropW - 22) {
                if ((x + lineIdx * 9) % 21 in 18..20) continue
                for (y in yRange) {
                    gray[y * cropW + x] = 15f
                }
            }
        }

        val plan = MangaOcrColumnSplitter.planSplit(
            grayPixels = gray,
            cropW = cropW,
            cropH = cropH,
            isVertical = false,
        )
        plan shouldNotBe null
        val resolved = plan!!
        resolved.axis shouldBe SplitAxis.HORIZONTAL_LINES_TTB
        resolved.detectedBands shouldBe 4
        resolved.slices shouldHaveSize 2

        val topStrip = resolved.slices[0]
        val bottomStrip = resolved.slices[1]
        topStrip.top shouldBe 0
        bottomStrip.bottom shouldBe cropH
        topStrip.top shouldBeLessThan bottomStrip.top
        // Cut sits strictly inside middle horizontal gutter [81..103] without touching line 2 or line 3 ink
        topStrip.bottom shouldBeLessThanOrEqual 103
        bottomStrip.top shouldBeGreaterThanOrEqual 81
    }

    @Test
    fun `single-column crop returns empty slices and trigger or acceptance gates keep ordinary bubbles zero-cost`() {
        val cropW = 200
        val cropH = 240
        val singleColumnGray = FloatArray(cropW * cropH) { 252f }
        for (y in 24 until cropH - 24) {
            for (x in 82..118) {
                singleColumnGray[y * cropW + x] = 14f
            }
        }

        MangaOcrColumnSplitter.planSlices(
            grayPixels = singleColumnGray,
            cropW = cropW,
            cropH = cropH,
            isVertical = true,
        ).shouldBeEmpty()

        // Ordinary small bubble -> never triggers 2nd pass
        MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
            cropWidth = 120,
            cropHeight = 220,
            firstPassRawLength = 30,
            firstPassAvgProb = 0.72f,
            firstPassRejectedAsHallucination = false,
            detScore = 0.92f,
        ) shouldBe false

        // Large crisp bubble (prob 0.95) -> never triggers 2nd pass
        MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
            cropWidth = 220,
            cropHeight = 260,
            firstPassRawLength = 34,
            firstPassAvgProb = 0.95f,
            firstPassRejectedAsHallucination = false,
            detScore = 0.94f,
        ) shouldBe false

        // Field case P4 Block #29 (large 5-col narration: det=0.90, 74 chars, ocr=0.74) -> triggers 2nd pass!
        MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
            cropWidth = 240,
            cropHeight = 260,
            firstPassRawLength = 74,
            firstPassAvgProb = 0.74f,
            firstPassRejectedAsHallucination = true,
            detScore = 0.90f,
        ) shouldBe true

        // Field case Block #1 (large recap box: det=0.93, ocr=0.66) -> triggers 2nd pass!
        MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
            cropWidth = 220,
            cropHeight = 250,
            firstPassRawLength = 36,
            firstPassAvgProb = 0.66f,
            firstPassRejectedAsHallucination = false,
            detScore = 0.93f,
        ) shouldBe true

        // Acceptance gate checks: rescues rejected first pass, accepts +0.03 prob jump, or +7 chars at same prob
        MangaOcrColumnSplitter.shouldAcceptSplitResult(
            firstRawText = "断片テキスト",
            firstAvgProb = 0.74f,
            firstRejectedAsHallucination = true,
            splitText = "完全な五列のナレーション文章が綺麗に読めました",
            splitAvgProb = 0.93f,
            splitRejectedAsHallucination = false,
        ) shouldBe true

        MangaOcrColumnSplitter.shouldAcceptSplitResult(
            firstRawText = "あ".repeat(48),
            firstAvgProb = 0.89f,
            firstRejectedAsHallucination = false,
            splitText = "あ".repeat(60),
            splitAvgProb = 0.885f,
            splitRejectedAsHallucination = false,
        ) shouldBe true

        MangaOcrColumnSplitter.shouldAcceptSplitResult(
            firstRawText = "同じ長さのテキスト",
            firstAvgProb = 0.86f,
            firstRejectedAsHallucination = false,
            splitText = "同じ長さのテキスト",
            splitAvgProb = 0.87f,
            splitRejectedAsHallucination = false,
        ) shouldBe false
    }

    @Test
    fun `projection-guided splitter slices square 6-line white-on-dark-gray bios horizontally into 3 bands`() {
        // Mirrors P3 character bio box (162x150 white text on #3A3A3A dark gray = lum 58)
        val cropW = 162
        val cropH = 150
        val gray = FloatArray(cropW * cropH) { 58f }

        val sixLineRanges = listOf(
            12..23,
            34..45,
            56..67,
            78..89,
            100..111,
            122..133,
        )
        for ((lineIdx, yRange) in sixLineRanges.withIndex()) {
            val lineEndX = if (lineIdx == 5) 108 else (cropW - 14)
            for (x in 14 until lineEndX) {
                // Misaligned inter-character gaps across lines so vertical X projection has 0 full-height gutters
                if ((x + lineIdx * 5) % 13 == 0) continue
                for (y in yRange) {
                    gray[y * cropW + x] = 234f
                }
            }
        }

        // Even on a near-square 162x150 crop (where 150 >= 162 * 0.72), projection picks HORIZONTAL_LINES_TTB!
        val plan = MangaOcrColumnSplitter.planSplit(
            grayPixels = gray,
            cropW = cropW,
            cropH = cropH,
            isVertical = false,
        )
        plan shouldNotBe null
        val resolved = plan!!
        resolved.axis shouldBe SplitAxis.HORIZONTAL_LINES_TTB
        resolved.detectedBands shouldBe 6
        resolved.slices shouldHaveSize 3

        // Top-to-bottom ordering across 3 balanced 2-line horizontal strips
        resolved.slices[0].top shouldBe 0
        resolved.slices[2].bottom shouldBe cropH
        resolved.slices[0].top shouldBeLessThan resolved.slices[1].top
        resolved.slices[1].top shouldBeLessThan resolved.slices[2].top

        // Multi-band (>=4 lines) gate triggers on 162x150 (area 24,300 >= 14,000) when prob=0.91 < 0.96,
        // while keeping 2-line ordinary bubbles at false!
        MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
            cropWidth = cropW,
            cropHeight = cropH,
            firstPassRawLength = 42,
            firstPassAvgProb = 0.91f,
            firstPassRejectedAsHallucination = false,
            detScore = 0.94f,
            detectedBands = 6,
        ) shouldBe true

        MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
            cropWidth = cropW,
            cropHeight = cropH,
            firstPassRawLength = 42,
            firstPassAvgProb = 0.91f,
            firstPassRejectedAsHallucination = false,
            detScore = 0.94f,
            detectedBands = 2,
        ) shouldBe false
    }

    @Test
    fun `tall 5-column vertical recap segments each RTL column at inter-character gaps and pads narrow slices`() {
        // Mirrors P4 5-column vertical narration (290x850, height >= 480 and >= 2.0 * width)
        val cropW = 290
        val cropH = 850
        val gray = FloatArray(cropW * cropH) { 252f }

        val columns = listOf(
            24..50,
            78..104,
            132..158,
            186..212,
            240..266,
        )
        for ((colIdx, xRange) in columns.withIndex()) {
            // Leftmost column (#0) is a short trailing tail ("あった。"); other 4 columns span top-to-bottom
            val colEndY = if (colIdx == 0) 190 else (cropH - 30)
            var y = 30
            while (y < colEndY) {
                val charBottom = (y + 24).coerceAtMost(colEndY)
                for (cy in y until charBottom) {
                    for (x in xRange) {
                        gray[cy * cropW + x] = 16f
                    }
                }
                // 9px clean horizontal inter-character gap
                y += 33
            }
        }

        val plan = MangaOcrColumnSplitter.planSplit(
            grayPixels = gray,
            cropW = cropW,
            cropH = cropH,
            isVertical = true,
        )
        plan shouldNotBe null
        val resolved = plan!!
        resolved.axis shouldBe SplitAxis.VERTICAL_COLUMNS_RTL
        resolved.detectedBands shouldBe 5
        // 4 full-height columns * 2 vertical segments + 1 short leftmost column = 9 ordered slices
        resolved.slices shouldHaveSize 9

        // First two slices belong to rightmost column (top half then bottom half)
        resolved.slices[0].left shouldBe resolved.slices[1].left
        resolved.slices[0].top shouldBeLessThan resolved.slices[1].top
        // Last slice is the short leftmost column
        resolved.slices.last().left shouldBe 0
        resolved.slices.last().height shouldBeLessThan 260

        // Narrow slice resized to 224x224 receives clean white left/right margins and passes ink contrast
        val first224 = MangaOcrColumnSplitter.extractSliceGrayscale224(gray, cropW, cropH, resolved.slices[0])
        MangaOcrPostProcessor.hasSufficientInkContrast(first224) shouldBe true
        first224[112 * 224 + 2].toInt() shouldBeGreaterThan 240
    }
}
