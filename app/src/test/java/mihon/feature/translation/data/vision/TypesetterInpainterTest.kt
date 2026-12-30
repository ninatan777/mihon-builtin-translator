package mihon.feature.translation.data.vision

import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import mihon.feature.translation.data.vision.TypesetterInpainter.InpaintMode
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import org.junit.jupiter.api.Test

class TypesetterInpainterTest {

    @Test
    fun `Mode A erases enclosed bubble glyphs while preserving 100 percent of curved black bubble borders`() {
        val imgW = 140
        val imgH = 200
        val outsideGray = 0xFF7A7A7A.toInt()
        val borderBlack = 0xFF050505.toInt()
        val bubbleWhite = 0xFFFFFFFF.toInt()
        val glyphInk = 0xFF141414.toInt()

        val pixels = IntArray(imgW * imgH)
        val borderIndices = ArrayList<Int>()
        val outsideIndices = ArrayList<Int>()
        val glyphIndices = ArrayList<Int>()

        val cx = 70.0
        val cy = 100.0
        val rx = 44.0
        val ry = 72.0

        for (y in 0 until imgH) {
            for (x in 0 until imgW) {
                val idx = y * imgW + x
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                val normDistSq = dx * dx + dy * dy
                when {
                    normDistSq > 1.08 -> {
                        pixels[idx] = outsideGray
                        outsideIndices.add(idx)
                    }
                    normDistSq >= 0.88 -> {
                        pixels[idx] = borderBlack
                        borderIndices.add(idx)
                    }
                    else -> {
                        // Draw two vertical Japanese glyph stroke columns inside the oval interior
                        val isStroke1 = x in 54..57 && y in 48..148 && (y % 18) !in 14..17
                        val isStroke2 = x in 78..81 && y in 52..144 && (y % 20) !in 15..19
                        if (isStroke1 || isStroke2) {
                            pixels[idx] = glyphInk
                            glyphIndices.add(idx)
                        } else {
                            pixels[idx] = bubbleWhite
                        }
                    }
                }
            }
        }

        // Detection box intentionally overlaps the curved oval border on all 4 corners and sides
        val block = TextBlock(
            id = 1,
            left = 22f,
            top = 24f,
            right = 118f,
            bottom = 176f,
            isVertical = true,
            originalText = "おはようございます",
            translatedText = "早上好",
            isFreeText = false,
            isSfx = false,
        )

        val result = TypesetterInpainter.inpaintFullImage(
            pixels = pixels,
            imageWidth = imgW,
            imageHeight = imgH,
            block = block,
        )
        result shouldNotBe null
        val outcome = result!!

        outcome.mode shouldBe InpaintMode.BUBBLE_INTERIOR_FILL
        outcome.modifiedPixelCount shouldBeGreaterThan 0
        outcome.textColor shouldBe TypesetterInpainter.DARK_INK_COLOR

        // 0 curved black bubble border pixels may be eaten!
        borderIndices.size shouldBeGreaterThan 200
        borderIndices.all { pixels[it] == borderBlack } shouldBe true

        // 0 outside artwork pixels may be touched!
        outsideIndices.all { pixels[it] == outsideGray } shouldBe true

        // 100% of enclosed Japanese glyph strokes inside the bubble must be erased to bubbleWhite!
        glyphIndices.size shouldBeGreaterThan 100
        glyphIndices.all { pixels[it] == bubbleWhite } shouldBe true

        // Tightened layout bounds pull inward from curved walls while staying >= 68% of block dimensions
        outcome.layoutBox.width shouldBeLessThan block.width
        outcome.layoutBox.width shouldBeGreaterThanOrEqual (block.width * 0.68f)
        outcome.layoutBox.height shouldBeGreaterThanOrEqual (block.height * 0.68f)
    }

    @Test
    fun `legacy unbubbled block with isFreeText false on halftone screentone falls back to Mode B keeping dots`() {
        val imgW = 140
        val imgH = 180
        val paperWhite = 0xFFFAFAFA.toInt()
        val halftoneDot = 0xFF1E1E1E.toInt()
        val glyphStroke = 0xFF101010.toInt()

        val pixels = IntArray(imgW * imgH) { idx ->
            val x = idx % imgW
            val y = idx / imgW
            // Periodic 2x2 halftone dot pattern spaced every 6px
            if ((x % 6) in 0..1 && (y % 6) in 0..1) halftoneDot else paperWhite
        }

        // Record background screentone dots inside rect that sit well away from the Japanese stroke
        val untouchedScreentoneDotIndices = ArrayList<Int>()
        for (y in 40 until 140) {
            for (x in 32 until 52) {
                val idx = y * imgW + x
                if (pixels[idx] == halftoneDot) {
                    untouchedScreentoneDotIndices.add(idx)
                }
            }
        }

        // Draw thick Japanese monologue stroke column at x in 72..77, y in 45..135
        for (y in 45..135) {
            for (x in 72..77) {
                pixels[y * imgW + x] = glyphStroke
            }
        }

        // Simulate a v8 meta-cached block where isFreeText defaulted to false despite sitting on screentone
        val legacyBlock = TextBlock(
            id = 1,
            left = 30f,
            top = 35f,
            right = 110f,
            bottom = 145f,
            isVertical = true,
            originalText = "……隣かぁ",
            translatedText = "……在隔壁啊",
            isFreeText = false,
            isSfx = false,
        )

        val outcome = TypesetterInpainter.inpaintFullImage(
            pixels = pixels,
            imageWidth = imgW,
            imageHeight = imgH,
            block = legacyBlock,
        )!!

        // Must fall through to Mode B instead of punching a solid white hole through the screentone!
        outcome.mode shouldBe InpaintMode.STROKE_MASK_INPAINT
        untouchedScreentoneDotIndices.size shouldBeGreaterThan 30
        untouchedScreentoneDotIndices.all { pixels[it] == halftoneDot } shouldBe true

        // Meanwhile the thick Japanese character stroke itself was erased by boundary diffusion
        for (y in 55..125) {
            TypesetterInpainter.pixelLuminance(pixels[y * imgW + 74]) shouldBeGreaterThanOrEqual 150f
        }
    }

    @Test
    fun `Mode B inpaints dark strokes and white halo over gray clothes while protecting straight panel borders`() {
        val imgW = 150
        val imgH = 200
        val panelBorderBlack = 0xFF080808.toInt()
        val whiteHalo = 0xFFFEFEFE.toInt()
        val darkInk = 0xFF101010.toInt()

        // Smooth mid-gray clothing gradient (luminance ~145..175 < 220)
        val pixels = IntArray(imgW * imgH) { idx ->
            val x = idx % imgW
            val y = idx / imgW
            val shade = (145 + ((x + y) * 30) / (imgW + imgH)).coerceIn(140, 180)
            (0xFF shl 24) or (shade shl 16) or (shade shl 8) or shade
        }
        val originalClothesSnapshot = pixels.copyOf()

        // Straight 3px vertical structural panel border running all the way top-to-bottom at x in 36..38
        val panelBorderIndices = ArrayList<Int>()
        for (y in 0 until imgH) {
            for (x in 36..38) {
                val idx = y * imgW + x
                pixels[idx] = panelBorderBlack
                panelBorderIndices.add(idx)
            }
        }

        // Draw floating Japanese text with a 2px pure-white outline halo (lum > 240) around a 4px dark stroke
        val haloAndStrokeIndices = ArrayList<Int>()
        for (y in 58..132) {
            for (x in 68..79) {
                val idx = y * imgW + x
                val isInnerDarkCore = x in 70..77 && y in 60..130
                pixels[idx] = if (isInnerDarkCore) darkInk else whiteHalo
                haloAndStrokeIndices.add(idx)
            }
        }

        val freeBlock = TextBlock(
            id = 2,
            left = 34f,
            top = 42f,
            right = 112f,
            bottom = 152f,
            isVertical = true,
            originalText = "ブラが…",
            translatedText = "内衣…",
            isFreeText = true,
            isSfx = false,
        )

        val outcome = TypesetterInpainter.inpaintFullImage(
            pixels = pixels,
            imageWidth = imgW,
            imageHeight = imgH,
            block = freeBlock,
        )!!

        outcome.mode shouldBe InpaintMode.STROKE_MASK_INPAINT
        outcome.textColor shouldBe TypesetterInpainter.DARK_INK_COLOR
        outcome.strokeColor shouldBe TypesetterInpainter.LIGHT_STROKE_COLOR

        // Structural straight vertical panel border touching ROI edges stays 100% intact
        panelBorderIndices.all { pixels[it] == panelBorderBlack } shouldBe true

        // Both the dark ink core AND the pure-white (>240) halo were smoothly diffused into mid-gray (~140..185)
        for (idx in haloAndStrokeIndices) {
            val lum = TypesetterInpainter.pixelLuminance(pixels[idx])
            (lum in 130f..192f) shouldBe true
        }

        // Unmasked clothing pixels inside rect away from the stroke remain bit-for-bit identical (no translucent box!)
        for (y in 50..140) {
            for (x in 92..108) {
                val idx = y * imgW + x
                pixels[idx] shouldBe originalClothesSnapshot[idx]
            }
        }
    }

    @Test
    fun `Mode B erases white strokes on dark artwork selecting light ink and respects FLOATING_OUTLINE_NO_ERASE`() {
        val imgW = 120
        val imgH = 160
        val darkBg = 0xFF222228.toInt()
        val whiteInk = 0xFFF4F4F4.toInt()

        val pixels = IntArray(imgW * imgH) { darkBg }
        for (y in 45..115) {
            for (x in 56..61) {
                pixels[y * imgW + x] = whiteInk
            }
        }

        // 1. FLOATING_OUTLINE_NO_ERASE on true SFX keeps artwork completely untouched
        val sfxBlock = TextBlock(
            id = 1,
            left = 30f,
            top = 30f,
            right = 90f,
            bottom = 130f,
            isVertical = true,
            originalText = "ゴゴゴ",
            translatedText = "隆隆隆",
            isFreeText = true,
            isSfx = true,
        )
        val noEraseOutcome = TypesetterInpainter.inpaintFullImage(
            pixels = pixels,
            imageWidth = imgW,
            imageHeight = imgH,
            block = sfxBlock,
            sfxMode = SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE,
        )!!
        noEraseOutcome.mode shouldBe InpaintMode.NO_ERASE_FLOATING
        noEraseOutcome.modifiedPixelCount shouldBe 0
        noEraseOutcome.textColor shouldBe TypesetterInpainter.LIGHT_INK_COLOR
        pixels[80 * imgW + 58] shouldBe whiteInk

        // 2. Normal unbubbled white dialogue on dark background erases white strokes and picks LIGHT_INK_COLOR
        val darkDialogueBlock = sfxBlock.copy(isSfx = false)
        val inpaintOutcome = TypesetterInpainter.inpaintFullImage(
            pixels = pixels,
            imageWidth = imgW,
            imageHeight = imgH,
            block = darkDialogueBlock,
        )!!
        inpaintOutcome.mode shouldBe InpaintMode.STROKE_MASK_INPAINT
        inpaintOutcome.textColor shouldBe TypesetterInpainter.LIGHT_INK_COLOR
        inpaintOutcome.strokeColor shouldBe TypesetterInpainter.DARK_STROKE_COLOR
        TypesetterInpainter.pixelLuminance(pixels[80 * imgW + 58]) shouldBeLessThan 60f
    }

    private fun TypesetterInpainter.inpaintFullImage(
        pixels: IntArray,
        imageWidth: Int,
        imageHeight: Int,
        block: TextBlock,
        sfxMode: SfxTranslationMode = SfxTranslationMode.TRANSLATE_ALL,
    ): TypesetterInpainter.InpaintResult? {
        if (imageWidth <= 1 || imageHeight <= 1 || pixels.size < imageWidth * imageHeight) return null
        val clamped = TypesetterInpainter.NormalizedBox(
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
}
