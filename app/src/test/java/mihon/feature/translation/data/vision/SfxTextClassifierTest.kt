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
    fun `promotes unbubbled kana sentences with 6 or more core chars or clause punctuation to dialogue`() {
        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "すごい か…ぜ……ッ",
        ) shouldBe false

        SfxTextClassifier.classifyIsSfx(
            initialIsSfx = true,
            ocrText = "そう、だね",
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
        result.blocks[0].isFreeText shouldBe false
        result.blocks[1].isSfx shouldBe false
        result.blocks[1].isFreeText shouldBe true
        result.blocks[2].isSfx shouldBe true
        result.blocks[2].isFreeText shouldBe true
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

    @Test
    fun `3-layer stylized SFX filter catches pure-katakana exclamations giant art SFX and distorted burst bubbles`() {
        // L1: pure katakana + !/！/?/？ in text_free ALWAYS stays SFX regardless of exclamation marks or length
        SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = "ゴッ!!") shouldBe true
        SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = "ゴッ！！") shouldBe true
        SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = "ドーン！？") shouldBe true
        SfxTextClassifier.classifyIsSfx(initialIsSfx = true, ocrText = "ドドドドドド！！") shouldBe true

        // L2 & L3 via reclassifyBlocks with pageWidth = 1000, pageHeight = 1500
        val blocks = listOf(
            // Giant 1-Kanji art SFX even when misdetected as text_bubble (min(w,h)=180 >= 0.16 * 1000)
            TextBlock(
                id = 1,
                left = 100f,
                top = 100f,
                right = 280f,
                bottom = 320f,
                isVertical = true,
                originalText = "轟！！",
                ocrConfidence = 0.85f,
                isSfx = false,
            ),
            // Giant text_free art SFX (min(w,h)=120 >= 0.11 * 1000)
            TextBlock(
                id = 2,
                left = 350f,
                top = 100f,
                right = 470f,
                bottom = 260f,
                isVertical = true,
                originalText = "ズンッ",
                ocrConfidence = 0.90f,
                isSfx = true,
            ),
            // L3: spiky burst-bubble SFX with distorted lettering (ocrConfidence 0.58 < 0.72, 0 Kanji, coreLen <= 6)
            TextBlock(
                id = 3,
                left = 520f,
                top = 120f,
                right = 590f,
                bottom = 240f,
                isVertical = true,
                originalText = "ガシャン！！",
                ocrConfidence = 0.58f,
                isSfx = false,
            ),
            // Normal crisp speech bubble (w=70 < 160, ocrConfidence=0.94 >= 0.72) -> stays dialogue!
            TextBlock(
                id = 4,
                left = 680f,
                top = 100f,
                right = 750f,
                bottom = 260f,
                isVertical = true,
                originalText = "なに！？",
                ocrConfidence = 0.94f,
                isSfx = false,
            ),
        )

        val result = SfxTextClassifier.reclassifyBlocks(blocks, pageWidth = 1000, pageHeight = 1500)
        result.blocks[0].isSfx shouldBe true
        result.blocks[1].isSfx shouldBe true
        result.blocks[2].isSfx shouldBe true
        result.blocks[3].isSfx shouldBe false
        result.bubbleDialogueCount shouldBe 1
        result.retainedSfxCount shouldBe 3
    }

    @Test
    fun `raised 0_78 L3 spiky-bubble threshold and pure-punctuation symbol skip match field calibration`() {
        val blocks = listOf(
            // Spiky burst-bubble SFX with ocrConfidence = 0.75 (< 0.78), 0 Kanji, coreLen = 4 (<= 5) -> SFX
            TextBlock(
                id = 1,
                left = 80f,
                top = 80f,
                right = 150f,
                bottom = 200f,
                isVertical = true,
                originalText = "ドゴォ！！",
                ocrConfidence = 0.75f,
                isSfx = false,
            ),
            // 6-kana sentence inside bubble at 0.75 (> coreLen 5) -> stays dialogue
            TextBlock(
                id = 2,
                left = 220f,
                top = 80f,
                right = 290f,
                bottom = 240f,
                isVertical = true,
                originalText = "どういうこと？",
                ocrConfidence = 0.75f,
                isSfx = false,
            ),
        )

        val reclassified = SfxTextClassifier.reclassifyBlocks(blocks, pageWidth = 1000, pageHeight = 1500)
        reclassified.blocks[0].isSfx shouldBe true
        reclassified.blocks[1].isSfx shouldBe false

        // Pure punctuation / symbol-only bubbles (`coreLen == 0`)
        for (symbolOnly in listOf("…", "……", "！？", "!?", "♡", "♥♥", "♪", "ーーー", "〜！")) {
            SfxTextClassifier.isPurePunctuationOrSymbol(symbolOnly) shouldBe true
        }
        for (withCoreChars in listOf("あっ！", "え？", "ブラが…", "待って", "12")) {
            SfxTextClassifier.isPurePunctuationOrSymbol(withCoreChars) shouldBe false
        }
    }
}
