package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM post-OCR classifier that distinguishes unbubbled narration/monologue/dialogue
 * from true manga sound effects (SFX) among detector `text_free` candidates.
 */
internal object SfxTextClassifier {

    const val MIN_DIALOGUE_CORE_CHARS = 6
    const val NEIGHBOR_DISTANCE_FACTOR = 1.8f

    private val SENTENCE_OR_CLAUSE_PUNCTUATION = setOf(
        '。', '、', '，', '？', '！', '?', '!',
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

    data class ClassificationResult(
        val blocks: List<TextBlock>,
        val bubbleDialogueCount: Int,
        val promotedFreeDialogueCount: Int,
        val retainedSfxCount: Int,
    )

    fun reclassifyBlocks(blocks: List<TextBlock>): ClassificationResult {
        if (blocks.isEmpty()) {
            return ClassificationResult(
                blocks = emptyList(),
                bubbleDialogueCount = 0,
                promotedFreeDialogueCount = 0,
                retainedSfxCount = 0,
            )
        }

        val initialFreeFlags = BooleanArray(blocks.size) { idx -> blocks[idx].isSfx }
        val currentSfxFlags = BooleanArray(blocks.size) { idx ->
            val block = blocks[idx]
            if (!block.isSfx) {
                false
            } else {
                classifyIsSfx(initialIsSfx = true, ocrText = block.originalText)
            }
        }

        // Spatial neighbor pass: promote short adjacent unbubbled dialogue continuation columns
        // (e.g. a second column next to an already-promoted `text_free` monologue) without promoting
        // pure-katakana sound effects drawn beside a character.
        var changed = true
        while (changed) {
            changed = false
            for (i in blocks.indices) {
                if (!currentSfxFlags[i]) continue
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
            if (!initialFreeFlags[idx]) {
                bubbleDialogue++
                block
            } else if (currentSfxFlags[idx]) {
                retainedSfx++
                block
            } else {
                promotedFreeDialogue++
                block.copy(isSfx = false)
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
     * Classifies whether a block is a true sound effect after OCR text is available:
     * - Bubbled text (`!initialIsSfx`) is always dialogue (`false`).
     * - Unbubbled `text_free` (`initialIsSfx`) is promoted to dialogue/narration (`false`) when [ocrText]
     *   contains any CJK ideograph (Kanji), has at least [MIN_DIALOGUE_CORE_CHARS] non-punctuation/non-whitespace
     *   core characters, includes sentence/clause punctuation (`。`, `、`, `？`, `！`, `?`, `!`, `「`, `」`, etc.),
     *   or combines a Katakana word stem with a grammatical Hiragana particle/ending (e.g. `ブラが…`, `パンツを`).
     * - Short pure-kana / katakana / symbol strings without Kanji or grammatical particles remain `true` (SFX).
     */
    fun classifyIsSfx(initialIsSfx: Boolean, ocrText: String): Boolean {
        if (!initialIsSfx) return false
        val trimmed = ocrText.trim()
        if (trimmed.isEmpty()) return true

        var coreCharCount = 0
        var seenKatakanaStem = false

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
                if (coreCharCount >= MIN_DIALOGUE_CORE_CHARS) return false
            }
        }
        return true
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

    internal fun isCjkIdeograph(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0xF900..0xFAFF ||
            code == 0x3005
    }
}
