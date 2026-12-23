package mihon.feature.translation.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class PageTranslationMeta(
    val imageHash: String,
    val blocks: List<TextBlock>,
    val engineUsed: String,
    val translatedAtEpochMs: Long,
    val isLocalFallback: Boolean = false,
)
