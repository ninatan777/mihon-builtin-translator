package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure JVM post-OCR 3-layer classifier that distinguishes dialogue/monologue/narration
 * from stylized hand-drawn sound effects (SFX) and short vocalizations.
 */
internal object SfxTextClassifier {

    const val MIN_DIALOGUE_CORE_CHARS = 6
    const val NEIGHBOR_DISTANCE_FACTOR = 1.8f

    const val GIANT_SFX_MAX_CORE_LEN = 5
    const val GIANT_SFX_MAX_KANJI = 1
    const val GIANT_SFX_FREE_TEXT_PAGE_WIDTH_RATIO = 0.11f
    const val GIANT_SFX_BUBBLE_PAGE_WIDTH_RATIO = 0.16f

    const val DISTORTED_BUBBLE_SFX_OCR_CONFIDENCE_LIMIT = 0.78f
    const val DISTORTED_BUBBLE_SFX_MAX_CORE_LEN = 5

    // Exclamation and question marks (!/！/?/？) are intentionally excluded so stylized SFX
    // like "ゴッ!!" or "ドーン！？" are never promoted to dialogue in `text_free`.
    private val SENTENCE_OR_CLAUSE_PUNCTUATION = setOf(
        '。', '、', '，',
        '「', '」', '『', '』', '（', '）', '(', ')',
    )

    private val GRAMMATICAL_HIRAGANA = setOf(
        'が', 'は', 'を', 'に', 'の', 'で', 'と', 'も', 'へ',
        'よ', 'ね', 'か', 'な', 'て', 'た', 'だ', 'わ', 'さ',
        'ぞ', 'ぜ', 'け', 'ま', 'す', 'る', 'い', 'ら', 'れ', 'ば',
    )

    private val SMALL_HIRAGANA_SFX_SUFFIXES = setOf(
        'っ', 'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'ゃ', 'ゅ', 'ょ', 'ゎ',
    )

    private val SMALL_HIRAGANA_VOWELS = setOf('ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ')

    private val FULL_HIRAGANA_VOWELS = setOf('あ', 'い', 'う', 'え', 'お')

    private val VOCAL_BREATH_STARTERS = setOf(
        'あ', 'い', 'う', 'え', 'お', 'ん',
        'は', 'ひ', 'ふ', 'へ', 'ほ',
        'く', 'ち',
        'ぎ', 'ぐ', 'げ',
        'ぜ', 'ぞ',
        'ぷ', 'ぺ', 'ぴ',
    )

    private val STRIPPABLE_VOCAL_SYMBOLS = setOf(
        'ー', '〜', '～', '~', '—', '―', '–', '-',
        '…', '‥', '⋯', '.', '．', '・',
        '！', '？', '!', '?', '、', '。', '，', '：', '；', ':', ';',
        '♡', '♥', '❤', '♪', '♫', '☆', '★', '※', '＊', '*',
        '「', '」', '『', '』', '（', '）', '(', ')',
        '【', '】', '［', '］', '[', ']', '《', '》', '〈', '〉', '〔', '〕',
        '゛', '゜', '\u3099', '\u309A',
    )

    private val REAL_WORD_EXCLUSIONS = setOf(
        "いい", "いえ", "うえ", "あい", "あう", "おう", "えい",
        "はい", "へい", "ほう", "ふう", "おい", "なに", "だれ",
        "うそ", "いや", "だめ", "ねえ", "もう", "まだ", "いま",
        "ここ", "そこ", "あれ", "これ", "それ", "ただ", "きて",
        "みて", "まて", "すき", "やだ", "うん", "へん", "ほん",
        "ぱん", "ぺん", "ぴん", "そろそろ", "なかなか", "もともと",
        "いろいろ", "それぞれ", "まあまあ", "だんだん", "ぜんぜん",
    )

    data class ClassificationResult(
        val blocks: List<TextBlock>,
        val bubbleDialogueCount: Int,
        val promotedFreeDialogueCount: Int,
        val retainedSfxCount: Int,
    )

    fun reclassifyBlocks(
        blocks: List<TextBlock>,
        pageWidth: Int = 0,
        pageHeight: Int = 0,
    ): ClassificationResult {
        if (blocks.isEmpty()) {
            return ClassificationResult(
                blocks = emptyList(),
                bubbleDialogueCount = 0,
                promotedFreeDialogueCount = 0,
                retainedSfxCount = 0,
            )
        }

        val initialFreeFlags = BooleanArray(blocks.size) { idx ->
            blocks[idx].isFreeText || blocks[idx].isSfx
        }
        val hardStylizedSfxFlags = BooleanArray(blocks.size)
        val currentSfxFlags = BooleanArray(blocks.size) { idx ->
            val block = blocks[idx]
            val initialIsFree = initialFreeFlags[idx]
            if (
                isGiantArtSfx(
                    block = block,
                    initialIsFree = initialIsFree,
                    pageWidth = pageWidth,
                    pageHeight = pageHeight,
                ) ||
                isDistortedBurstBubbleSfx(block)
            ) {
                hardStylizedSfxFlags[idx] = true
                true
            } else if (!initialIsFree) {
                false
            } else {
                classifyIsSfx(initialIsSfx = true, ocrText = block.originalText)
            }
        }

        // Spatial neighbor pass: rescue short adjacent unbubbled dialogue continuation columns
        // unless locked as giant/distorted stylized SFX or pure-katakana SFX.
        var changed = true
        while (changed) {
            changed = false
            for (i in blocks.indices) {
                if (!currentSfxFlags[i] || hardStylizedSfxFlags[i] || !initialFreeFlags[i]) continue
                val candidate = blocks[i]
                if (!isEligibleForNeighborPromotion(candidate.originalText)) continue

                val hasCloseDialogueNeighbor = blocks.indices.any { j ->
                    i != j &&
                        initialFreeFlags[j] &&
                        !currentSfxFlags[j] &&
                        isCloseDialogueNeighbor(anchor = blocks[j], candidate = candidate)
                }
                if (hasCloseDialogueNeighbor) {
                    currentSfxFlags[i] = false
                    changed = true
                }
            }
        }

        var bubbleDialogue = 0
        var promotedFreeDialogue = 0
        var retainedSfx = 0
        val updated = blocks.mapIndexed { idx, block ->
            if (currentSfxFlags[idx]) {
                retainedSfx++
                val shouldMarkFree = block.isFreeText || initialFreeFlags[idx]
                if (block.isSfx && block.isFreeText == shouldMarkFree) {
                    block
                } else {
                    block.copy(isSfx = true, isFreeText = shouldMarkFree)
                }
            } else if (!initialFreeFlags[idx]) {
                bubbleDialogue++
                block
            } else {
                promotedFreeDialogue++
                block.copy(isSfx = false, isFreeText = true)
            }
        }

        return ClassificationResult(
            blocks = updated,
            bubbleDialogueCount = bubbleDialogue,
            promotedFreeDialogueCount = promotedFreeDialogue,
            retainedSfxCount = retainedSfx,
        )
    }

    /**
     * Layer 1 (`text_free` lexical & script rule):
     * - Bubbled text (`!initialIsSfx`) defaults to dialogue (`false`) before Layer 2/3 geometric/confidence checks.
     * - Unbubbled `text_free` (`initialIsSfx`) that consists purely of Katakana + punctuation/symbols/exclamation/
     *   wave/prolonged marks (0 Kanji, 0 Hiragana) ALWAYS stays `true` (SFX, e.g. `ゴッ!!`, `ドドドドドド！！`).
     * - Unbubbled `text_free` is promoted to dialogue (`false`) when [ocrText] contains any CJK ideograph (Kanji),
     *   includes clause/quote punctuation (`。`, `、`, `「`, `」`, etc.), combines a Katakana stem with a grammatical
     *   Hiragana particle/ending (e.g. `ブラが…`, `パンツを`), or has >= [MIN_DIALOGUE_CORE_CHARS] non-pure-Katakana
     *   core characters.
     */
    fun classifyIsSfx(initialIsSfx: Boolean, ocrText: String): Boolean {
        if (!initialIsSfx) return false
        val trimmed = ocrText.trim()
        if (trimmed.isEmpty()) return true

        var coreCharCount = 0
        var seenKatakanaStem = false
        var hasNonKatakanaCoreChar = false

        for (ch in trimmed) {
            if (isCjkIdeograph(ch)) return false
            if (ch in SENTENCE_OR_CLAUSE_PUNCTUATION) return false
            if (isKatakanaStemChar(ch)) {
                seenKatakanaStem = true
            } else if (seenKatakanaStem && ch in GRAMMATICAL_HIRAGANA) {
                return false
            }
            if (ch.isLetterOrDigit()) {
                coreCharCount++
                if (!isAnyKatakanaLetter(ch)) {
                    hasNonKatakanaCoreChar = true
                }
            }
        }

        // L1: pure Katakana + punctuation/prolonged marks in `text_free` ALWAYS stays SFX regardless of length
        if (!hasNonKatakanaCoreChar) return true

        return coreCharCount < MIN_DIALOGUE_CORE_CHARS
    }

    /**
     * Layer 2 (giant hand-drawn art SFX): detects oversized decorative sound effects across both `text_free`
     * (`>= 0.11 * pageWidth`) and `text_bubble` (`>= 0.16 * pageWidth`).
     */
    internal fun isGiantArtSfx(
        block: TextBlock,
        initialIsFree: Boolean = block.isSfx,
        pageWidth: Int,
        pageHeight: Int = 0,
    ): Boolean {
        if (pageWidth <= 0 || pageHeight < 0) return false
        val stats = countTextStats(block.originalText)
        if (stats.coreLen == 0 || stats.coreLen > GIANT_SFX_MAX_CORE_LEN) return false
        if (stats.kanjiCount > GIANT_SFX_MAX_KANJI) return false

        val minDim = min(block.width, block.height)
        val perCharScale = sqrt((block.area / max(1, stats.coreLen).toFloat()).toDouble()).toFloat()
        val glyphScale = max(minDim, perCharScale)
        val thresholdRatio = if (initialIsFree) {
            GIANT_SFX_FREE_TEXT_PAGE_WIDTH_RATIO
        } else {
            GIANT_SFX_BUBBLE_PAGE_WIDTH_RATIO
        }
        return glyphScale >= thresholdRatio * pageWidth.toFloat()
    }

    /**
     * Layer 3 (distorted spiky/burst-bubble SFX): catches stylized hand-drawn SFX inside burst bubbles
     * where Manga-OCR confidence is low (`< 0.78`), there is 0 Kanji, and core length is `<= 5`.
     */
    internal fun isDistortedBurstBubbleSfx(block: TextBlock): Boolean {
        if (block.ocrConfidence >= DISTORTED_BUBBLE_SFX_OCR_CONFIDENCE_LIMIT) return false
        val stats = countTextStats(block.originalText)
        if (stats.coreLen == 0 || stats.coreLen > DISTORTED_BUBBLE_SFX_MAX_CORE_LEN) return false
        return stats.kanjiCount == 0
    }

    /**
     * Returns true when [text] contains zero alphanumeric or CJK core characters (e.g. standalone `…`, `！？`, `♡`),
     * so original punctuation/symbol artwork can be kept untouched with zero LLM cost.
     */
    fun isPurePunctuationOrSymbol(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        return countTextStats(trimmed).coreLen == 0
    }

    private data class TextCoreStats(
        val coreLen: Int,
        val kanjiCount: Int,
    )

    private fun countTextStats(text: String): TextCoreStats {
        var coreLen = 0
        var kanjiCount = 0
        for (ch in text) {
            if (isCjkIdeograph(ch)) {
                kanjiCount++
                coreLen++
            } else if (ch.isLetterOrDigit() && ch != 'ー') {
                coreLen++
            }
        }
        return TextCoreStats(coreLen = coreLen, kanjiCount = kanjiCount)
    }

    private fun isEligibleForNeighborPromotion(ocrText: String): Boolean {
        val trimmed = ocrText.trim()
        var coreChars = 0
        var hasFullHiragana = false
        for (ch in trimmed) {
            if (ch.isLetterOrDigit()) {
                coreChars++
            }
            if (ch in '\u3041'..'\u3096' && ch !in SMALL_HIRAGANA_SFX_SUFFIXES) {
                hasFullHiragana = true
            }
        }
        return coreChars >= 2 && hasFullHiragana
    }

    private fun isCloseDialogueNeighbor(anchor: TextBlock, candidate: TextBlock): Boolean {
        val overlapY = min(anchor.bottom, candidate.bottom) - max(anchor.top, candidate.top)
        if (overlapY <= 0f) return false

        val gapX = max(0f, max(anchor.left - candidate.right, candidate.left - anchor.right))
        val gapY = max(0f, max(anchor.top - candidate.bottom, candidate.top - anchor.bottom))
        val maxReach = NEIGHBOR_DISTANCE_FACTOR * max(candidate.width, candidate.height)
        return gapX <= maxReach && gapY <= maxReach
    }

    private fun isKatakanaStemChar(ch: Char): Boolean {
        return ch in '\u30A1'..'\u30FA' && ch != 'ッ'
    }

    private fun isAnyKatakanaLetter(ch: Char): Boolean {
        return ch in '\u30A1'..'\u30FA' || ch == 'ー'
    }

    /**
     * Identifies single-character or repeated kana vocalizations / exclamations / panting
     * (e.g. `んっ`, `うっ`, `うううう`, `ウウウウ`, `はぁはぁ`, `ふぅふぅ`, `あっ！`) across both bubbled
     * and free-floating text so original manga lettering can be kept intact without consuming LLM tokens.
     */
    fun isShortVocalizationOrRepeatedSound(text: String): Boolean {
        if (text.isBlank()) return false

        val rawHiraganaBuilder = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isWhitespace() || ch == '\u3000' || ch in STRIPPABLE_VOCAL_SYMBOLS) {
                continue
            }
            if (isCjkIdeograph(ch) || isLatinOrDigit(ch)) {
                return false
            }
            val hiragana = toHiraganaOrNull(ch) ?: return false
            rawHiraganaBuilder.append(hiragana)
        }

        if (rawHiraganaBuilder.isEmpty()) return false
        val rawHiragana = rawHiraganaBuilder.toString()

        val rawWithoutSokuonBuilder = StringBuilder(rawHiragana.length)
        val normBuilder = StringBuilder(rawHiragana.length)
        var hasSmallVowel = false

        for (ch in rawHiragana) {
            if (ch == 'っ') continue
            rawWithoutSokuonBuilder.append(ch)
            if (ch in SMALL_HIRAGANA_VOWELS) {
                hasSmallVowel = true
            }
            normBuilder.append(normalizeSmallVowel(ch))
        }

        if (normBuilder.isEmpty()) {
            // Pure glottal stop breath (e.g. "…っ" / "ッ！")
            return true
        }

        val rawWithoutSokuon = rawWithoutSokuonBuilder.toString()
        val norm = normBuilder.toString()

        // Guard real Japanese dialogue words (while allowing breath sighs like "ふぅ" written with small 'ぅ')
        if (rawWithoutSokuon in REAL_WORD_EXCLUSIONS) return false
        val isSmallVowelBreathFuu = hasSmallVowel && rawHiragana[0] in VOCAL_BREATH_STARTERS && norm == "ふう"
        if (norm in REAL_WORD_EXCLUSIONS && !isSmallVowelBreathFuu) {
            return false
        }

        // a) Single-kana core (e.g. ん, んっ, あっ, うっ, えっ, ふっ, はっ, ひっ, くっ, ちっ)
        if (norm.length == 1) return true

        // b) All identical normalized kana repeated >= 2 times (e.g. うううう, ウウウウ, ああああ, んんんっ, うぅ, あぁ)
        if (norm.length >= 2 && norm.all { it == norm[0] }) return true

        // c) Short breath / exclamation (e.g. はぁ, ふぅ, ひぃ, くぅ, くぅぅ, んぅ, んあっ, ぜぇ)
        if (isShortBreathExclamation(rawHiragana)) return true

        // d) Exact repeated 2-kana unit >= 2 times (e.g. はぁはぁ, ふぅふぅ, ぜぇぜぇ, びくびく, どきどき, ぷるぷる)
        if (isRepeatedTwoKanaUnit(norm)) return true

        return false
    }

    private fun isShortBreathExclamation(rawHiragana: String): Boolean {
        if (rawHiragana.length !in 2..8) return false
        val first = rawHiragana[0]
        if (first !in VOCAL_BREATH_STARTERS) return false

        if (first == 'ん' && rawHiragana.length <= 4) {
            val allValidAfterN = (1 until rawHiragana.length).all { idx ->
                val ch = rawHiragana[idx]
                ch in SMALL_HIRAGANA_VOWELS || ch in FULL_HIRAGANA_VOWELS || ch == 'っ' || ch == 'ん'
            }
            if (allValidAfterN) return true
        }

        var sawSmallVowelOrSokuon = false
        for (idx in 1 until rawHiragana.length) {
            val ch = rawHiragana[idx]
            if (ch in SMALL_HIRAGANA_VOWELS || ch == 'っ') {
                sawSmallVowelOrSokuon = true
            } else if (ch != 'ん') {
                return false
            }
        }
        return sawSmallVowelOrSokuon
    }

    private fun isRepeatedTwoKanaUnit(norm: String): Boolean {
        if (norm.length < 4 || norm.length % 2 != 0) return false
        val u0 = norm[0]
        val u1 = norm[1]
        var idx = 2
        while (idx < norm.length) {
            if (norm[idx] != u0 || norm[idx + 1] != u1) return false
            idx += 2
        }
        return true
    }

    private fun toHiraganaOrNull(ch: Char): Char? {
        return when (ch) {
            in '\u3041'..'\u3094' -> ch
            '\u3095' -> 'か'
            '\u3096' -> 'け'
            in '\u30A1'..'\u30F4' -> (ch.code - 0x60).toChar()
            '\u30F5' -> 'か'
            '\u30F6' -> 'け'
            '\u30F7' -> 'わ'
            '\u30FA' -> 'を'
            else -> null
        }
    }

    private fun normalizeSmallVowel(ch: Char): Char {
        return when (ch) {
            'ぁ' -> 'あ'
            'ぃ' -> 'い'
            'ぅ' -> 'う'
            'ぇ' -> 'え'
            'ぉ' -> 'お'
            else -> ch
        }
    }

    private fun isLatinOrDigit(ch: Char): Boolean {
        return ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '0'..'9' ||
            ch in 'Ａ'..'Ｚ' ||
            ch in 'ａ'..'ｚ' ||
            ch in '０'..'９'
    }

    internal fun isCjkIdeograph(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0xF900..0xFAFF ||
            code == 0x3005
    }
}
