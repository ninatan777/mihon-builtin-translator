package mihon.feature.translation.domain.engine

import android.graphics.Bitmap
import mihon.feature.translation.domain.model.TextBlock

interface TextDetector {
    val isAvailable: Boolean

    suspend fun detect(bitmap: Bitmap): List<TextBlock>

    suspend fun warmUp() {}

    suspend fun closeSessions() {}
}
