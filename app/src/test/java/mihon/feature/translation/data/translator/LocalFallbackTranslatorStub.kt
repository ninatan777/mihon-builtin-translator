package mihon.feature.translation.data.translator

import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure

class LocalFallbackTranslatorStub : TextTranslator {

    override suspend fun translatePage(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): TranslationBatchResult {
        return TranslationBatchResult.Failure(
            TranslationFailure.LocalModelUnavailable(
                "Local Sakura-1.5B model is not installed",
            ),
        )
    }
}
