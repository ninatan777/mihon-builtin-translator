package mihon.feature.translation.domain.engine

import android.graphics.Bitmap
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock

interface ImageTypesetter {
    suspend fun render(
        original: Bitmap,
        blocks: List<TextBlock>,
        fontScale: Float,
        sfxMode: SfxTranslationMode = SfxTranslationMode.TRANSLATE_ALL,
    ): Bitmap
}
