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

    @Test
    fun `promotes katakana noun with hiragana particle like ブラが while keeping katakana sfx suffixes as SFX`() {
        val grammaticalPhrases = listOf(
            "ブラが…",
            "パンツを",
            "スマホは",
            "ダメだ",
            "マジか",
        )
        for (phrase in grammaticalPhrases) {
            SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = phrase) shouldBe false
        }

        val soundEffects = listOf(
            "ビュオオ",
            "パサ…",
            "フワァ〜",
            "フワぁ〜",
            "ビクっ",
            "ドキッ",
        )
        for (sfx in soundEffects) {
            SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = sfx) shouldBe true
        }
    }

    @Test
    fun `reclassifyBlocks rescues adjacent unbubbled dialogue continuation column without promoting katakana SFX`() {
        val blocks = listOf(
            // Main unbubbled monologue column (promoted via Kanji & >=6 core chars)
            TextBlock(
                id = 1,
                left = 540f,
                top = 120f,
                right = 610f,
                bottom = 360f,
                isVertical = true,
                originalText = "よりによって ただでさえ 代えが少ない",
                isSfx = true,
            ),
            // Adjacent left column with katakana noun + hiragana particle
            TextBlock(
                id = 2,
                left = 485f,
                top = 130f,
                right = 525f,
                bottom = 240f,
                isVertical = true,
                originalText = "ブラが…",
                isSfx = true,
            ),
            // Adjacent continuation column (<6 pure hiragana chars, rescued via spatial neighbor!)
            TextBlock(
                id = 3,
                left = 430f,
                top = 135f,
                right = 470f,
                bottom = 245f,
                isVertical = true,
                originalText = "もうやだ…",
                isSfx = true,
            ),
            // Nearby pure-katakana wind SFX must remain true SFX
            TextBlock(
                id = 4,
                left = 360f,
                top = 140f,
                right = 410f,
                bottom = 260f,
                isVertical = true,
                originalText = "ビュオオ",
                isSfx = true,
            ),
        )

        val result = SfxTextClassifier.reclassifyBlocks(blocks)

        result.promotedFreeDialogueCount shouldBe 3
        result.retainedSfxCount shouldBe 1
        result.blocks[0].isSfx shouldBe false
        result.blocks[1].isSfx shouldBe false
        result.blocks[2].isSfx shouldBe false
        result.blocks[3].isSfx shouldBe true
    }

    @Test
    fun `isShortVocalizationOrRepeatedSound matches single-char breaths repeated sounds and panting`() {
        val vocalizations = listOf(
            "ん",
            "んっ",
            "うっ",
            "うぅ",
            "うううう",
            "ウウウウ",
            "ああああ",
            "んんんっ",
            "はぁ…はぁ…",
            "ふぅふぅ",
            "ぜぇぜぇ",
            "びくびく",
            "どきどき",
            "ぷるぷる",
            "くぅぅ",
            "はぁ",
            "ふぅ",
            "ひぃ",
            "んぅ",
            "んあっ",
            "あっ！",
        )
        for (sample in vocalizations) {
            SfxTextClassifier.isShortVocalizationOrRepeatedSound(sample) shouldBe true
        }
    }

    @Test
    fun `isShortVocalizationOrRepeatedSound never matches meaningful Japanese dialogue words or Kanji`() {
        val meaningfulDialogue = listOf(
            "はい",
            "いい",
            "なに",
            "うそ",
            "いや",
            "だめ",
            "やだ",
            "おい",
            "もう",
            "まだ",
            "すき",
            "まて",
            "うん",
            "ブラが…",
            "隣かぁ",
            "待って",
            "OK！",
        )
        for (dialogue in meaningfulDialogue) {
            SfxTextClassifier.isShortVocalizationOrRepeatedSound(dialogue) shouldBe false
        }
    }
}
