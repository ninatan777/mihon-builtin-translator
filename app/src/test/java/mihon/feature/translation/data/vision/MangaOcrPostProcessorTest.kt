package mihon.feature.translation.data.vision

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
}
