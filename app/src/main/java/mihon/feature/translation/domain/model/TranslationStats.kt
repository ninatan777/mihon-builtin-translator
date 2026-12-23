package mihon.feature.translation.domain.model

import androidx.compose.runtime.Immutable

@Immutable
data class TranslationStats(
    val pagesTranslated: Long = 0L,
    val cloudHits: Long = 0L,
    val localFallbackHits: Long = 0L,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
) {
    val totalTokens: Long
        get() = promptTokens + completionTokens
}
