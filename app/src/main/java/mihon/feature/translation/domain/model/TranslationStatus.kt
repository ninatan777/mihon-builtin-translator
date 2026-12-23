package mihon.feature.translation.domain.model

import androidx.compose.runtime.Immutable

@Immutable
sealed interface TranslationStatus {
    data object Idle : TranslationStatus
    data object Queued : TranslationStatus
    data object Detecting : TranslationStatus
    data class Translating(
        val engineLabel: String,
        val isLocalFallback: Boolean = false,
    ) : TranslationStatus
    data object Rendering : TranslationStatus
    data object NoText : TranslationStatus
    data class Ready(
        val engineUsed: String,
        val isLocalFallback: Boolean = false,
    ) : TranslationStatus
    data class Unavailable(val reason: String) : TranslationStatus
    data class Error(
        val message: String,
        val isContentFiltered: Boolean = false,
    ) : TranslationStatus
}
