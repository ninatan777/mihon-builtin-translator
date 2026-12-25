package mihon.feature.translation.data.vision

import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import mihon.feature.translation.data.vision.TypesetterLayout.BackingStyle
import mihon.feature.translation.data.vision.TypesetterLayout.TextLayoutPlan
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import org.junit.jupiter.api.Test

class CanvasTypesetterLayoutTest {

    @Test
    fun `detects vertical vs horizontal orientation from flag or tall aspect ratio`() {
        val explicitVertical = TextBlock(
            id = 1,
            left = 0f,
            top = 0f,
            right = 120f,
            bottom = 100f,
            isVertical = true,
            originalText = "あ",
            translatedText = "啊",
        )
        val tallBox = TextBlock(
            id = 2,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 130f,
            isVertical = false,
            originalText = "あ",
            translatedText = "啊",
        )
        val wideBox = TextBlock(
            id = 3,
            left = 0f,
            top = 0f,
            right = 180f,
            bottom = 90f,
            isVertical = false,
            originalText = "あ",
            translatedText = "啊",
        )

        TypesetterLayout.shouldUseVerticalLayout(explicitVertical) shouldBe true
        TypesetterLayout.shouldUseVerticalLayout(tallBox) shouldBe true
        TypesetterLayout.shouldUseVerticalLayout(wideBox) shouldBe false
    }

    @Test
    fun `rotates vertical punctuation 90 degrees with ink-bounds centering and offsets corner marks`() {
        val rotatableChars = listOf(
            '…', '⋯', '—', '–', '―', '~', '～', '〜', 'ー',
            '(', ')', '（', '）', '[', ']',
            '「', '」', '『', '』', '【', '】', '《', '》', '〈', '〉', '〔', '〕',
        )
        for (ch in rotatableChars) {
            val glyph = TypesetterLayout.mapVerticalGlyph(ch)
            glyph.char shouldBe ch
            glyph.rotateDegrees shouldBe 90f
            glyph.centerByInkBounds shouldBe true
        }

        for (corner in listOf('。', '，', '、')) {
            val glyph = TypesetterLayout.mapVerticalGlyph(corner)
            glyph.char shouldBe corner
            glyph.rotateDegrees shouldBe 0f
            glyph.centerByInkBounds shouldBe true
            glyph.offsetXFraction shouldBeGreaterThan 0f
            glyph.offsetYFraction shouldBeLessThan 0f
        }
    }

    @Test
    fun `tightens vertical spacing for consecutive ellipses and consecutive dashes`() {
        val ellipsisCol = TypesetterLayout.wrapVerticalColumns("什么……？", maxCharsPerColumn = 10).single()
        ellipsisCol[0].cellAdvanceFactor shouldBe 1f
        ellipsisCol[2].char shouldBe '…'
        ellipsisCol[3].char shouldBe '…'
        ellipsisCol[2].cellAdvanceFactor shouldBeLessThan 1f
        ellipsisCol[3].cellAdvanceFactor shouldBeLessThan 1f

        val dashCol = TypesetterLayout.wrapVerticalColumns("——等等", maxCharsPerColumn = 10).single()
        dashCol[0].char shouldBe '—'
        dashCol[1].char shouldBe '—'
        dashCol[0].cellAdvanceFactor shouldBeLessThan 1f
        dashCol[1].cellAdvanceFactor shouldBeLessThan 1f

        val singleEllipsisCol = TypesetterLayout.wrapVerticalColumns("是吗…", maxCharsPerColumn = 10).single()
        singleEllipsisCol.last().char shouldBe '…'
        singleEllipsisCol.last().cellAdvanceFactor shouldBe 1f
    }

    @Test
    fun `wraps vertical columns avoiding leading closing punctuation`() {
        // 4 chars + closing exclamation mark with maxCharsPerColumn = 4 carries 1 char so '！' doesn't lead col 2
        val columns = TypesetterLayout.wrapVerticalColumns("真的假的！太好了", maxCharsPerColumn = 4)
        columns.size shouldBe 3
        columns[0].map { it.char }.joinToString("") shouldBe "真的假"
        columns[1].map { it.char }.joinToString("") shouldBe "的！太好"
        columns[2].map { it.char }.joinToString("") shouldBe "了"
    }

    @Test
    fun `analyzes border pixels for speech bubble vs screentone and respects SFX backing modes`() {
        // White speech bubble with a few black ink border pixels crossing the ring
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val bubbleRing = IntArray(40) { idx -> if (idx < 4) black else white }

        val bubbleSample = TypesetterLayout.analyzeBorderPixels(bubbleRing)
        bubbleSample.isLowVariance shouldBe true
        bubbleSample.dominantColor shouldBe white
        bubbleSample.textColor shouldBe 0xFF181818.toInt()

        // High-variance multi-tone artwork / screentone ring
        val tones = intArrayOf(
            0xFF101010.toInt(),
            0xFF505050.toInt(),
            0xFF909090.toInt(),
            0xFFD0D0D0.toInt(),
            0xFFF8F8F8.toInt(),
            0xFF3070B0.toInt(),
        )
        val artRing = IntArray(60) { idx -> tones[idx % tones.size] }
        val artSample = TypesetterLayout.analyzeBorderPixels(artRing)
        artSample.isLowVariance shouldBe false

        val sfxBlock = TextBlock(
            id = 1,
            left = 10f,
            top = 10f,
            right = 90f,
            bottom = 140f,
            isVertical = true,
            originalText = "ドーン",
            translatedText = "轰隆",
            isSfx = true,
        )
        TypesetterLayout.shouldRenderBlock(sfxBlock, SfxTranslationMode.SPEECH_ONLY_KEEP_SFX) shouldBe false
        TypesetterLayout.shouldRenderBlock(sfxBlock, SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE) shouldBe true
        TypesetterLayout.resolveBackingStyle(
            block = sfxBlock,
            sample = bubbleSample,
            sfxMode = SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE,
        ) shouldBe BackingStyle.FLOATING_STROKE_ONLY
        TypesetterLayout.resolveBackingStyle(
            block = sfxBlock,
            sample = artSample,
            sfxMode = SfxTranslationMode.TRANSLATE_ALL,
        ) shouldBe BackingStyle.SOFT_TRANSLUCENT_WITH_STROKE
    }

    @Test
    fun `binary-searches font size scaled by fontScale without clipping outside box`() {
        val boxWidth = 140f
        val boxHeight = 260f
        val text = "「绝对不会认输的！」我们一起前进吧……"

        val smallPlan = TypesetterLayout.computeOptimalLayout(
            text = text,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
            vertical = true,
            fontScale = 0.75f,
        ).shouldBeInstanceOf<TextLayoutPlan.Vertical>()

        val normalPlan = TypesetterLayout.computeOptimalLayout(
            text = text,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
            vertical = true,
            fontScale = 1.0f,
        ).shouldBeInstanceOf<TextLayoutPlan.Vertical>()

        val largePlan = TypesetterLayout.computeOptimalLayout(
            text = text,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
            vertical = true,
            fontScale = 1.5f,
        ).shouldBeInstanceOf<TextLayoutPlan.Vertical>()

        normalPlan.fontSizePx shouldBeGreaterThan smallPlan.fontSizePx
        largePlan.fontSizePx shouldBeGreaterThan normalPlan.fontSizePx

        // Even at max fontScale = 1.5f, layout must stay within box bounds without clipping
        largePlan.totalWidthPx shouldBeLessThanOrEqual boxWidth
        largePlan.totalHeightPx shouldBeLessThanOrEqual boxHeight

        val horizontalPlan = TypesetterLayout.computeOptimalLayout(
            text = "Hello 世界！这是一段横排漫画台词测试。",
            boxWidth = 240f,
            boxHeight = 110f,
            vertical = false,
            fontScale = 1.0f,
        ).shouldBeInstanceOf<TextLayoutPlan.Horizontal>()

        horizontalPlan.maxLineWidthPx shouldBeLessThanOrEqual 240f
        horizontalPlan.totalHeightPx shouldBeLessThanOrEqual 110f
    }

    @Test
    fun `groups paired vertical punctuation and standalone 2-char digits or uppercase tokens into tate-chu-yoko`() {
        val punctPairs = listOf("！？", "？！", "！！", "？？", "!?", "?!", "!!", "??")
        for (pair in punctPairs) {
            val col = TypesetterLayout.wrapVerticalColumns("真的$pair", maxCharsPerColumn = 10).single()
            col.map { it.text } shouldBe listOf("真", "的", pair)
            val tcy = col.last()
            tcy.isTateChuYoko shouldBe true
            tcy.rotateDegrees shouldBe 0f
            tcy.centerByInkBounds shouldBe true
            tcy.fontScaleFactor shouldBeGreaterThanOrEqual 0.78f
            tcy.fontScaleFactor shouldBeLessThanOrEqual 0.90f
        }

        // Paired closing punctuation obeys kinsoku so "！？" does not start a new vertical column alone
        val kinsokuCols = TypesetterLayout.wrapVerticalColumns("真的吗！？太好了", maxCharsPerColumn = 3)
        kinsokuCols.map { col -> col.map { it.text } } shouldBe listOf(
            listOf("真", "的"),
            listOf("吗", "！？", "太"),
            listOf("好", "了"),
        )

        // Standalone 2-char digits & uppercase tokens merge into 1 horizontal cell
        val tokenCol = TypesetterLayout.wrapVerticalColumns("第18话OK！HP满3D", maxCharsPerColumn = 20).single()
        tokenCol.map { it.text } shouldBe listOf("第", "18", "话", "OK", "！", "HP", "满", "3D")
        val tcyTokens = tokenCol.filter { it.isTateChuYoko }
        tcyTokens.map { it.text } shouldBe listOf("18", "OK", "HP", "3D")
        for (glyph in tcyTokens) {
            glyph.fontScaleFactor shouldBeGreaterThanOrEqual 0.78f
            glyph.fontScaleFactor shouldBeLessThanOrEqual 0.90f
        }

        // 3+ char numbers/acronyms and lowercase words stay ungrouped
        val ungrouped = TypesetterLayout.wrapVerticalColumns("100%与2026年HTML或mp3", maxCharsPerColumn = 30).single()
        ungrouped.none { it.isTateChuYoko } shouldBe true
    }
}
