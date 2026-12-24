package mihon.feature.translation.data.translator

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationEngineMode
import mihon.feature.translation.domain.model.TranslationFailure

@SingleIn(AppScope::class)
class FallbackTranslator(
    private val preferences: TranslationPreferences,
    private val cloudTranslator: TextTranslator,
    private val localTranslator: TextTranslator,
    private val debugLogger: TranslationDebugLogger? = null,
) : TextTranslator {

    override suspend fun translatePage(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): TranslationBatchResult {
        return translatePage(
            blocks = blocks,
            context = context,
            modeOverride = null,
        )
    }

    suspend fun translatePage(
        blocks: List<TextBlock>,
        context: TranslationContext,
        modeOverride: TranslationEngineMode?,
    ): TranslationBatchResult {
        val mode = modeOverride ?: preferences.engineMode.get()
        debugLogger?.debug(STAGE) { "Routing ${blocks.size} blocks via mode=$mode" }
        return when (mode) {
            TranslationEngineMode.CLOUD_ONLY -> cloudTranslator.translatePage(blocks, context)
            TranslationEngineMode.LOCAL_ONLY -> markAsLocal(localTranslator.translatePage(blocks, context))
            TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK -> {
                when (val cloudResult = cloudTranslator.translatePage(blocks, context)) {
                    is TranslationBatchResult.Success -> cloudResult
                    is TranslationBatchResult.Failure -> {
                        if (!shouldFallbackToLocal(cloudResult.error)) {
                            debugLogger?.warn(STAGE) {
                                "Cloud failed with non-recoverable ${cloudResult.error.javaClass.simpleName}; " +
                                    "skipping local fallback"
                            }
                            return cloudResult
                        }
                        debugLogger?.info(STAGE) {
                            "Cloud failed with ${cloudResult.error.javaClass.simpleName}; trying local fallback"
                        }
                        when (val localResult = markAsLocal(localTranslator.translatePage(blocks, context))) {
                            is TranslationBatchResult.Success -> {
                                debugLogger?.info(STAGE) { "Local fallback succeeded (${localResult.engineUsed})" }
                                localResult
                            }
                            is TranslationBatchResult.Failure -> {
                                debugLogger?.warn(STAGE) {
                                    "Local fallback unavailable/failed: ${localResult.error.javaClass.simpleName}"
                                }
                                // Keep the primary cloud failure visible when the local fallback model isn't installed
                                if (localResult.error is TranslationFailure.LocalModelUnavailable) {
                                    cloudResult
                                } else {
                                    localResult
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun markAsLocal(result: TranslationBatchResult): TranslationBatchResult {
        return when (result) {
            is TranslationBatchResult.Success -> result.copy(isLocalFallback = true)
            is TranslationBatchResult.Failure -> result
        }
    }

    private fun shouldFallbackToLocal(failure: TranslationFailure): Boolean {
        return when (failure) {
            is TranslationFailure.ContentFiltered,
            is TranslationFailure.NetworkError,
            is TranslationFailure.RateLimited,
            -> true
            is TranslationFailure.AuthError,
            is TranslationFailure.ParseError,
            is TranslationFailure.LocalModelUnavailable,
            is TranslationFailure.Unknown,
            -> false
        }
    }

    companion object {
        private const val STAGE = "ROUTER"
    }
}
