package mihon.feature.translation.domain.engine

import android.graphics.Bitmap
import mihon.feature.translation.domain.model.TextBlock

interface OcrEngine {
    val isAvailable: Boolean

    suspend fun recognize(
        bitmap: Bitmap,
        blocks: List<TextBlock>,
        onProgress: ((Float) -> Unit)? = null,
    ): List<TextBlock>

    suspend fun warmUp() {}

    suspend fun closeSessions() {}
}
