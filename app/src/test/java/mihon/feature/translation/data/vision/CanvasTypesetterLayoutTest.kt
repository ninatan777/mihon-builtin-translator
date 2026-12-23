package mihon.feature.translation.data.vision

import io.kotest.matchers.floats.shouldBeGreaterThan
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
    fun `maps vertical Chinese punctuation and rotates wave dash`() {
        TypesetterLayout.mapVerticalGlyph('…').char shouldBe '︙'
        TypesetterLayout.mapVerticalGlyph('—').char shouldBe '︱'
        TypesetterLayout.mapVerticalGlyph('「').char shouldBe '﹁'
        TypesetterLayout.mapVerticalGlyph('」').char shouldBe '﹂'
        TypesetterLayout.mapVerticalGlyph('『').char shouldBe '﹃'
        TypesetterLayout.mapVerticalGlyph('』').char shouldBe '﹄'
        TypesetterLayout.mapVerticalGlyph('（').char shouldBe '︵'
        TypesetterLayout.mapVerticalGlyph('）').char shouldBe '︶'

        val wave = TypesetterLayout.mapVerticalGlyph('～')
        wave.char shouldBe '～'
        wave.rotateDegrees shouldBe 90f

        val comma = TypesetterLayout.mapVerticalGlyph('，')
        comma.offsetXFraction shouldBeGreaterThan 0f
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
}
