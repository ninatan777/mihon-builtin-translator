package mihon.feature.translation.data.vision

import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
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

        // Improbable 50-char hallucinated paragraph on a medium-confidence free-text strip (detScore < 0.80 -> 0.88)
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "あ".repeat(50),
            avgTokenProb = 0.72f,
            isFreeText = true,
            detScore = 0.75f,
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

    @Test
    fun `hasSufficientInkContrast rejects uniform black edge-bleed white and dark dust while accepting real text`() {
        val size = 224
        val area = size * size

        // 1) Pure solid black panel border -> false
        val pureBlack = FloatArray(area) { 0f }
        MangaOcrPostProcessor.hasSufficientInkContrast(pureBlack) shouldBe false

        // 2) Pure solid black with bright white outer panel edge bleed in outer 9% margin -> false
        val blackWithOuterEdgeBleed = FloatArray(area) { idx ->
            val x = idx % size
            val y = idx / size
            if (x < 20 || x >= size - 20 || y < 20 || y >= size - 20) 255f else 4f
        }
        MangaOcrPostProcessor.hasSufficientInkContrast(blackWithOuterEdgeBleed) shouldBe false

        // 3) Pure solid white margin (both 0..255 and -1..1 normalized) -> false
        MangaOcrPostProcessor.hasSufficientInkContrast(FloatArray(area) { 255f }) shouldBe false
        MangaOcrPostProcessor.hasSufficientInkContrast(FloatArray(area) { 1f }) shouldBe false

        // 4) Solid black border with 8% dark gray dust/compression specks (no bright white strokes > 120) -> false
        val noisyBlackDust = FloatArray(area) { idx ->
            if (idx % 12 == 0) 78f else 6f
        }
        MangaOcrPostProcessor.hasSufficientInkContrast(noisyBlackDust) shouldBe false

        // 5) Real black-on-white speech bubble text (both 0..255 and -1..1 normalized) -> true
        val blackOnWhite = FloatArray(area) { idx ->
            val x = idx % size
            val y = idx / size
            val inStrokeBand = x in 70..150 && y in 50..175 && ((x + y) % 5 == 0)
            if (inStrokeBand) 16f else 248f
        }
        MangaOcrPostProcessor.hasSufficientInkContrast(blackOnWhite) shouldBe true
        val blackOnWhiteNormalized = FloatArray(area) { i -> (blackOnWhite[i] / 255f - 0.5f) / 0.5f }
        MangaOcrPostProcessor.hasSufficientInkContrast(blackOnWhiteNormalized) shouldBe true

        // 6) Real white-on-black reversed narration text -> true
        val whiteOnBlack = FloatArray(area) { idx ->
            val x = idx % size
            val y = idx / size
            val inWhiteStrokes = x in 72..152 && y in 48..176 && ((x * 3 + y) % 6 == 0)
            if (inWhiteStrokes) 238f else 10f
        }
        MangaOcrPostProcessor.hasSufficientInkContrast(whiteOnBlack) shouldBe true
    }

    @Test
    fun `3-tier 2D det and ocr gate rescues furigana dialogue while blocking border hallucinations`() {
        // Tier 1 (detScore >= 0.80 -> min ocr 0.65): rescues genuine furigana dialogue (det=0.94, ocr=0.78)
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "鬼舞辻無惨が言ってたように…",
            avgTokenProb = 0.78f,
            isFreeText = true,
            detScore = 0.94f,
        ) shouldBe false

        // Tier 2 (0.65 <= detScore < 0.80 -> min ocr 0.80): blocks 0.76, allows 0.82
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "謎の背景模様",
            avgTokenProb = 0.76f,
            isFreeText = true,
            detScore = 0.72f,
        ) shouldBe true

        MangaOcrPostProcessor.isLikelyHallucination(
            text = "ブラが…",
            avgTokenProb = 0.82f,
            isFreeText = true,
            detScore = 0.78f,
        ) shouldBe false

        // Tier 3 (detScore < 0.65 -> min ocr 0.85): keeps all curtain/border hallucinations dead
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "カーテンのシワA",
            avgTokenProb = 0.71f,
            isFreeText = true,
            detScore = 0.57f,
        ) shouldBe true

        MangaOcrPostProcessor.isLikelyHallucination(
            text = "カーテンのシワB",
            avgTokenProb = 0.73f,
            isFreeText = true,
            detScore = 0.43f,
        ) shouldBe true

        MangaOcrPostProcessor.isLikelyHallucination(
            text = "カーテンのシワC",
            avgTokenProb = 0.83f,
            isFreeText = true,
            detScore = 0.57f,
        ) shouldBe true

        // Crisp real unbubbled dialogue (ocr >= 0.85) passes even at modest detScore (0.55)
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "……隣かぁ",
            avgTokenProb = 0.92f,
            isFreeText = true,
            detScore = 0.55f,
        ) shouldBe false
    }

    @Test
    fun `calibrated long free-text gate accepts high-det large narration while blocking low-det and tiny strips`() {
        val narration74Chars = "かつて世界を滅ぼしかけた魔王との決戦から十年が過ぎ去り人々はようやく穏やかな日常を取り戻しつつあったのだ"

        // 1) High-det (0.90 >= 0.85) + large box (220x260 = 57,200 >= 25,000) relaxes threshold to 0.70 -> accepted!
        MangaOcrPostProcessor.isLikelyHallucination(
            text = narration74Chars,
            avgTokenProb = 0.74f,
            isFreeText = true,
            boxWidth = 220f,
            boxHeight = 260f,
            detScore = 0.90f,
        ) shouldBe false

        // Below 0.70 still rejected even on large high-det box
        MangaOcrPostProcessor.isLikelyHallucination(
            text = narration74Chars,
            avgTokenProb = 0.68f,
            isFreeText = true,
            boxWidth = 220f,
            boxHeight = 260f,
            detScore = 0.90f,
        ) shouldBe true

        // 2) detScore in 0.80..0.85 (or smaller area < 25,000) uses 0.78 threshold
        MangaOcrPostProcessor.isLikelyHallucination(
            text = narration74Chars,
            avgTokenProb = 0.75f,
            isFreeText = true,
            boxWidth = 100f,
            boxHeight = 180f,
            detScore = 0.88f,
        ) shouldBe true

        MangaOcrPostProcessor.isLikelyHallucination(
            text = narration74Chars,
            avgTokenProb = 0.80f,
            isFreeText = true,
            boxWidth = 100f,
            boxHeight = 180f,
            detScore = 0.82f,
        ) shouldBe false

        // 3) detScore in 0.75..0.80 on large box (>= 25,000) relaxes to 0.80 (rescues P4 det=0.79, ocr=0.87!)
        MangaOcrPostProcessor.isLikelyHallucination(
            text = narration74Chars,
            avgTokenProb = 0.87f,
            isFreeText = true,
            boxWidth = 259f,
            boxHeight = 774f,
            detScore = 0.79f,
        ) shouldBe false

        // Below 0.75 keeps strict 0.88 threshold so curtain/border gibberish stays blocked
        MangaOcrPostProcessor.isLikelyHallucination(
            text = narration74Chars,
            avgTokenProb = 0.85f,
            isFreeText = true,
            boxWidth = 240f,
            boxHeight = 260f,
            detScore = 0.74f,
        ) shouldBe true

        // 4) Tiny-box safeguard (area <= 3,200, coreLen > 28, prob < 0.85) remains active
        MangaOcrPostProcessor.isLikelyHallucination(
            text = "あ".repeat(34),
            avgTokenProb = 0.82f,
            isFreeText = true,
            boxWidth = 40f,
            boxHeight = 60f,
            detScore = 0.92f,
        ) shouldBe true
    }

    @Test
    fun `normalizeGrayscaleForOcr auto-inverts light-on-dark stretches low-contrast and keeps normal untouched`() {
        val w = 224
        val h = 224
        val area = w * h

        // 1) White text (236) on #3A3A3A dark gray background (58) -> inverted to ~8 black ink on ~248 white paper
        val darkGrayBio = FloatArray(area) { idx ->
            val x = idx % w
            val y = idx / h
            val isWhiteStroke = x in 36..188 && y in 40..184 && (y % 24 in 0..7) && (x % 9 != 0)
            if (isWhiteStroke) 236f else 58f
        }
        val inverted = MangaOcrPostProcessor.normalizeGrayscaleForOcr(darkGrayBio, w, h)
        // Outer dark-gray background pixel becomes ~248 white paper
        inverted[5 * w + 5] shouldBeGreaterThanOrEqual 244f
        inverted[5 * w + 5] shouldBeLessThanOrEqual 250f
        // Bright white glyph pixel (y=48 -> 48 % 24 == 0, x=50 -> 50 % 9 != 0) becomes ~8 black ink
        inverted[48 * w + 50] shouldBeGreaterThanOrEqual 6f
        inverted[48 * w + 50] shouldBeLessThanOrEqual 14f

        // 2) Faded low-contrast dark-on-light scan (ink=85, bg=195, span=110 in 20..175) -> stretched to [0..255]
        val fadedLight = FloatArray(area) { idx ->
            val x = idx % w
            val y = idx / h
            val isFadedInk = x in 50..170 && y in 50..170 && ((x + y) % 7 == 0)
            if (isFadedInk) 85f else 195f
        }
        val stretched = MangaOcrPostProcessor.normalizeGrayscaleForOcr(fadedLight, w, h)
        stretched[5 * w + 5] shouldBeGreaterThanOrEqual 250f
        stretched[60 * w + 66] shouldBeLessThanOrEqual 10f

        // 3) Normal high-contrast black-on-white (ink=14, bg=250, span=236 > 175) -> untouched reference
        val crispNormal = FloatArray(area) { idx ->
            val x = idx % w
            val y = idx / h
            if (x in 50..170 && y in 50..170 && (x % 6 == 0)) 14f else 250f
        }
        val untouched = MangaOcrPostProcessor.normalizeGrayscaleForOcr(crispNormal, w, h)
        untouched shouldBeSameInstanceAs crispNormal
    }
}
