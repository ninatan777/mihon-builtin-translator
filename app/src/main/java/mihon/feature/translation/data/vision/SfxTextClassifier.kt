package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.TextBlock

/**
 * Pure JVM post-OCR classifier that distinguishes unbubbled narration/monologue/dialogue
 * from true manga sound effects (SFX) among detector `text_free` candidates.
 */
internal object SfxTextClassifier {

    const val MIN_DIALOGUE_CORE_CHARS = 6

    private val SENTENCE_OR_CLAUSE_PUNCTUATION = setOf(
        '。', '、', '，', '？', '！', '?', '!',
        '「', '」', '『', '』', '（', '）', '(', ')',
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

        var bubbleDialogue = 0
        var promotedFreeDialogue = 0
        var retainedSfx = 0

        val updated = blocks.map { block ->
            if (!block.isSfx) {
                bubbleDialogue++
                block
            } else {
                val trueSfx = classifyIsSfx(initialIsSfx = true, ocrText = block.originalText)
                if (trueSfx) {
                    retainedSfx++
                    block
                } else {
                    promotedFreeDialogue++
                    block.copy(isSfx = false)
                }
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
     *   core characters, or includes sentence/clause punctuation (`。`, `、`, `？`, `！`, `?`, `!`, `「`, `」`, etc.).
     * - Short pure-kana / katakana / symbol strings without Kanji or sentence punctuation remain `true` (SFX).
     */
    fun classifyIsSfx(initialIsSfx: Boolean, ocrText: String): Boolean {
        if (!initialIsSfx) return false
        val trimmed = ocrText.trim()
        if (trimmed.isEmpty()) return true

        var coreCharCount = 0
        for (ch in trimmed) {
            if (isCjkIdeograph(ch)) return false
            if (ch in SENTENCE_OR_CLAUSE_PUNCTUATION) return false
            if (ch.isLetterOrDigit()) {
                coreCharCount++
                if (coreCharCount >= MIN_DIALOGUE_CORE_CHARS) return false
            }
        }
        return true
    }

    internal fun isCjkIdeograph(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0xF900..0xFAFF ||
            code == 0x3005
    }
}
