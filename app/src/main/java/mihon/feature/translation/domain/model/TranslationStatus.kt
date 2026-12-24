package mihon.feature.translation.domain.model

import androidx.compose.runtime.Immutable

@Immutable
sealed interface TranslationStatus {
    val progress: Float?
        get() = null

    enum class UnavailableReason {
        OCR_MODELS_PENDING,
        LOCAL_MODEL_PENDING,
    }

    data object Idle : TranslationStatus
    data object Queued : TranslationStatus
    data class Detecting(
        override val progress: Float? = null,
    ) : TranslationStatus
    data class Translating(
        val engineLabel: String,
        val isLocalFallback: Boolean = false,
        override val progress: Float? = null,
    ) : TranslationStatus
    data object Rendering : TranslationStatus
    data object NoText : TranslationStatus
    data class Ready(
        val engineUsed: String,
        val isLocalFallback: Boolean = false,
    ) : TranslationStatus
    data class Unavailable(
        val reason: String = "",
        val kind: UnavailableReason = UnavailableReason.OCR_MODELS_PENDING,
        override val progress: Float? = null,
    ) : TranslationStatus
    data class Error(
        val message: String,
        val isContentFiltered: Boolean = false,
        val failure: TranslationFailure? = null,
    ) : TranslationStatus
}
