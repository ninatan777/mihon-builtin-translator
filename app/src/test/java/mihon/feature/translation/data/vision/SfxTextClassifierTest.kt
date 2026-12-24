package mihon.feature.translation.data.vision

import io.kotest.matchers.shouldBe
import mihon.feature.translation.domain.model.TextBlock
import org.junit.jupiter.api.Test

class SfxTextClassifierTest {

    @Test
    fun `promotes unbubbled Kanji monologues and narration lines to dialogue`() {
        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "よりによって ただでさえ 代えが少ない ブラが…",
        ) shouldBe false

        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "……隣かぁ",
        ) shouldBe false

        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "時々…",
        ) shouldBe false
    }

    @Test
    fun `promotes unbubbled kana sentences with 6 or more core chars or sentence punctuation to dialogue`() {
        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "すごい か…ぜ……ッ",
        ) shouldBe false

        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "えっ！？",
        ) shouldBe false

        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "「あ…」",
        ) shouldBe false
    }

    @Test
    fun `keeps short pure-kana and katakana sound effects without Kanji as true SFX`() {
        val trueSfxSamples = listOf(
            "ビュオオ",
            "パサ…",
            "フワァ〜",
            "んっ",
            "ドキッ",
            "ゴゴゴ",
        )

        for (sample in trueSfxSamples) {
            SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = sample) shouldBe true
        }
    }

    @Test
    fun `always keeps bubbled text as dialogue even when short pure kana`() {
        SfxTextClassifier.classifyIsSfx(initialIsSfx = false, ocrText = "んっ") shouldBe false
        SfxTextClassifier.classifyIsSfx(initialIsSfx = false, ocrText = "ドキッ") shouldBe false
    }

    @Test
    fun `reclassifyBlocks updates flags and reports exact category counts`() {
        val blocks = listOf(
            TextBlock(1, 0f, 0f, 50f, 120f, isVertical = true, originalText = "行くぞ！", isSfx = false),
            TextBlock(2, 60f, 0f, 100f, 120f, isVertical = true, originalText = "……隣かぁ", isSfx = true),
            TextBlock(3, 120f, 0f, 160f, 120f, isVertical = true, originalText = "ビュオオ", isSfx = true),
        )

        val result = SfxTextClassifier.reclassifyBlocks(blocks)

        result.bubbleDialogueCount shouldBe 1
        result.promotedFreeDialogueCount shouldBe 1
        result.retainedSfxCount shouldBe 1
        result.blocks[0].isSfx shouldBe false
        result.blocks[1].isSfx shouldBe false
        result.blocks[2].isSfx shouldBe true
    }
}
