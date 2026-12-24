package mihon.feature.translation.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class TextBlock(
    val id: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val isVertical: Boolean,
    val originalText: String,
    val translatedText: String = "",
    val backgroundColor: Int? = null,
    val textColor: Int? = null,
    val confidence: Float = 1f,
    val ocrConfidence: Float = 1f,
    val isSfx: Boolean = false,
    val isFreeText: Boolean = false,
) {
    val width: Float
        get() = (right - left).coerceAtLeast(0f)

    val height: Float
        get() = (bottom - top).coerceAtLeast(0f)

    val area: Float
        get() = width * height
}
