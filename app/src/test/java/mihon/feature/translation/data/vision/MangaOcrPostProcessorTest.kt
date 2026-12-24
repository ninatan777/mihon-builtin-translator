package mihon.feature.translation.data.vision

import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MangaOcrPostProcessorTest {

    private val sampleVocab = MangaOcrPostProcessor.parseVocab(
        sequenceOf(
            "[PAD]",
            "[UNK]",
            "[CLS]",
            "[SEP]",
            "[MASK]",
            "行",
            "##く",
            "##ぞ",
            "!",
            "?",
            ".",
            "OK",
            "boy",
            "あ",
            "い",
            "う",
        ),
    )

    @Test
    fun `decodeTokens skips special tokens up to index 4 strips WordPiece prefixes and stops at EOS`() {
        val tokenIds = listOf(
            0, // [PAD]
            2, // [CLS] / BOS
            5, // 行
            6, // ##く
            7, // ##ぞ
            8, // !
            3, // [SEP] / EOS -> stops here
            13, // あ (ignored after EOS)
        )

        val decoded = MangaOcrPostProcessor.decodeTokens(tokenIds, sampleVocab)
        decoded shouldBe "行くぞ！"
    }

    @Test
    fun `normalizeJapaneseText collapses Japanese spaces and dots while keeping ASCII word spaces`() {
        val raw = "　行 く ぞ ...  OK   boy !? "
        val normalized = MangaOcrPostProcessor.normalizeJapaneseText(raw)
        normalized shouldBe "行くぞ…OK boy！？"
    }

    @Test
    fun `shouldStopOnRepetition detects more than 6 identical tokens and n-gram loops`() {
        MangaOcrPostProcessor.shouldStopOnRepetition(listOf(13, 13, 13, 13, 13, 13)) shouldBe false
        MangaOcrPostProcessor.shouldStopOnRepetition(listOf(5, 13, 13, 13, 13, 13, 13, 13)) shouldBe true

        // 3-gram repeated 3 times
        MangaOcrPostProcessor.shouldStopOnRepetition(
            listOf(5, 13, 14, 15, 13, 14, 15, 13, 14, 15),
        ) shouldBe true

        // 2-gram repeated 4 times
        MangaOcrPostProcessor.shouldStopOnRepetition(
            listOf(13, 14, 13, 14, 13, 14, 13, 14),
        ) shouldBe true
    }

    @Test
    fun `decodeTokens trims trailing repetition loops cleanly`() {
        // "行くぞ" followed by 8 repeated "あ" tokens -> trimmed down to 3 "あ"
        val repeatedSingle = listOf(5, 6, 7, 13, 13, 13, 13, 13, 13, 13, 13)
        MangaOcrPostProcessor.decodeTokens(repeatedSingle, sampleVocab) shouldBe "行くぞあああ"

        // "行く" followed by 3x repeated 3-gram ("あいう") -> collapsed to single "あいう"
        val repeatedTrigram = listOf(5, 6, 13, 14, 15, 13, 14, 15, 13, 14, 15)
        MangaOcrPostProcessor.decodeTokens(repeatedTrigram, sampleVocab) shouldBe "行くあいう"
    }

    @Test
    fun `argmaxWithSoftmaxProb computes winning token and numerically stable probability`() {
        val pred = MangaOcrPostProcessor.argmaxWithSoftmaxProb(floatArrayOf(-2f, 5f, 0f, -1f))
        pred.tokenId shouldBe 1
        pred.probability shouldBeGreaterThan 0.98f

        // Extreme logits must never overflow to NaN or Infinity
        val extreme = MangaOcrPostProcessor.argmaxWithSoftmaxProb(floatArrayOf(10_000f, 10_020f, -10_000f))
        extreme.tokenId shouldBe 1
        extreme.probability shouldBeGreaterThan 0.99f
    }

    @Test
    fun `isLikelyHallucination rejects low confidence URLs and curtain gibberish while keeping crisp Japanese`() {
        // Low-confidence curtain fold hallucination on text_free (< 0.65)
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "カードロトアイスクリーム",
            avgTokenProb = 0.52f,
            isFreeText = true,
        ) shouldBe true

        // Low-confidence bubble noise (< 0.45)
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "謎の文字列",
            avgTokenProb = 0.39f,
            isFreeText = false,
        ) shouldBe true

        // Watermark / social-post URL & mixed-case Latin hallucination on curtain stripes
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "この投稿をお気に入り登録 12月13日 Instarkandrom/Hown",
            avgTokenProb = 0.81f,
            isFreeText = true,
        ) shouldBe true

        MangaOcrPostProcessor.isLikelyHallucination(
            text = "詳細は example.jp をご覧ください",
            avgTokenProb = 0.86f,
            isFreeText = false,
        ) shouldBe true

        // Improbable 50-char hallucinated paragraph on a medium-confidence free-text strip
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "あ".repeat(50),
            avgTokenProb = 0.72f,
            isFreeText = true,
        ) shouldBe true

        // Crisp real Japanese unbubbled monologue and dialogue pass cleanly
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "よりによってただでさえ代えが少ない",
            avgTokenProb = 0.93f,
            isFreeText = true,
        ) shouldBe false

        MangaOcrPostProcessor.isLikelyHallucination(
            text = "ブラが…",
            avgTokenProb = 0.91f,
            isFreeText = true,
        ) shouldBe false

        MangaOcrPostProcessor.isLikelyHallucination(
            text = "行くぞ！OK！",
            avgTokenProb = 0.89f,
            isFreeText = false,
        ) shouldBe false
    }
}
