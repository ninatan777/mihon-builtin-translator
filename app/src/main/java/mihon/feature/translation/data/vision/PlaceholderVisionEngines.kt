package mihon.feature.translation.data.vision

import android.graphics.Bitmap
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.model.TextBlock

/**
 * Milestone 1 placeholder vision engines; replaced via DI in Milestone 2 by ONNX text detector and Manga-OCR.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PlaceholderTextDetector : TextDetector {
    override val isAvailable: Boolean = false

    override suspend fun detect(bitmap: Bitmap): List<TextBlock> = emptyList()
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PlaceholderOcrEngine : OcrEngine {
    override val isAvailable: Boolean = false

    override suspend fun recognize(bitmap: Bitmap, blocks: List<TextBlock>): List<TextBlock> = blocks
}
