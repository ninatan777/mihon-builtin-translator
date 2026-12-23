package mihon.feature.translation.domain.model

sealed interface TranslationBatchResult {
    data class Success(
        val translations: Map<Int, String>,
        val engineUsed: String,
        val isLocalFallback: Boolean = false,
        val promptTokens: Long = 0L,
        val completionTokens: Long = 0L,
    ) : TranslationBatchResult {
        fun applyTo(blocks: List<TextBlock>): List<TextBlock> {
            return blocks.map { block ->
                val translated = translations[block.id]
                if (translated != null) block.copy(translatedText = translated) else block
            }
        }
    }

    data class Failure(
        val error: TranslationFailure,
    ) : TranslationBatchResult
}
