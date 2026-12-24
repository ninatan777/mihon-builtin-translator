package mihon.feature.translation.data.vision

import android.graphics.Bitmap
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.model.TextBlock

/**
 * Unbound vision stubs retained for unit tests when simulating unavailable on-device models.
 * Production DI binds [OnnxTextDetector] and [OnnxMangaOcrEngine].
 */
class PlaceholderTextDetector : TextDetector {
    override val isAvailable: Boolean = false

    override suspend fun detect(bitmap: Bitmap): List<TextBlock> = emptyList()
}

class PlaceholderOcrEngine : OcrEngine {
    override val isAvailable: Boolean = false

    override suspend fun recognize(
        bitmap: Bitmap,
        blocks: List<TextBlock>,
        onProgress: ((Float) -> Unit)?,
    ): List<TextBlock> = blocks
}
