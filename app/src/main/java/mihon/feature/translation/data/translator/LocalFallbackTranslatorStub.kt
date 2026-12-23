package mihon.feature.translation.data.translator

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure

/**
 * Milestone 1 placeholder for the on-device `llama.cpp` + Sakura-1.5B translator introduced in Milestone 3.
 */
@Inject
@SingleIn(AppScope::class)
class LocalFallbackTranslatorStub : TextTranslator {

    override suspend fun translatePage(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): TranslationBatchResult {
        return TranslationBatchResult.Failure(
            TranslationFailure.LocalModelUnavailable(
                "Local Sakura-1.5B model is not installed yet (Milestone 3)",
            ),
        )
    }
}
