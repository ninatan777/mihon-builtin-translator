package mihon.feature.translation.data.translator

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.ContentFilterFallbackStrategy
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
            TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK -> routeCloudWithFallback(blocks, context)
        }
    }

    private suspend fun routeCloudWithFallback(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): TranslationBatchResult {
        when (val cloudResult = cloudTranslator.translatePage(blocks, context)) {
            is TranslationBatchResult.Success -> return cloudResult
            is TranslationBatchResult.Failure -> {
                if (!shouldFallbackToLocal(cloudResult.error)) {
                    debugLogger?.warn(STAGE) {
                        "Cloud failed with non-recoverable ${cloudResult.error.javaClass.simpleName}; " +
                            "skipping local fallback"
                    }
                    return cloudResult
                }

                val strategy = preferences.contentFilterFallbackStrategy.get()
                if (cloudResult.error is TranslationFailure.ContentFiltered &&
                    strategy == ContentFilterFallbackStrategy.SMART_SPLIT_HYBRID &&
                    blocks.size > 1
                ) {
                    return executeSmartSplitHybridFallback(
                        allBlocks = blocks,
                        context = context,
                        initialCloudFailure = cloudResult,
                    )
                }

                debugLogger?.info(STAGE) {
                    "Cloud failed with ${cloudResult.error.javaClass.simpleName}; routing whole page to local"
                }
                return translateWholeSubsetOnLocal(
                    blocks = blocks,
                    context = context,
                    primaryCloudFailure = cloudResult,
                )
            }
        }
    }

    private suspend fun executeSmartSplitHybridFallback(
        allBlocks: List<TextBlock>,
        context: TranslationContext,
        initialCloudFailure: TranslationBatchResult.Failure,
    ): TranslationBatchResult {
        debugLogger?.info(STAGE) {
            "Cloud ContentFiltered on ${allBlocks.size} blocks; starting SMART_SPLIT_HYBRID bisection"
        }

        val state = HybridSplitAccumulator()
        bisectFilteredSubset(
            subset = allBlocks,
            depth = 1,
            context = context,
            acc = state,
        )

        val nonRecoverable = state.abortFailure
        if (nonRecoverable != null && state.cloudTranslations.isEmpty()) {
            return nonRecoverable
        }

        val unhandledFallbackBlocks = state.localFallbackBlocks.filter { block ->
            block.id !in state.cloudTranslations
        }
        if (unhandledFallbackBlocks.isEmpty()) {
            return TranslationBatchResult.Success(
                translations = state.cloudTranslations,
                engineUsed = state.cloudEngineUsed ?: DEFAULT_CLOUD_LABEL,
                isLocalFallback = false,
                promptTokens = state.cloudPromptTokens,
                completionTokens = state.cloudCompletionTokens,
            )
        }

        if (state.cloudTranslations.isEmpty()) {
            return translateWholeSubsetOnLocal(
                blocks = unhandledFallbackBlocks,
                context = context,
                primaryCloudFailure = initialCloudFailure,
            )
        }

        debugLogger?.info(STAGE) {
            "Hybrid split isolated ${unhandledFallbackBlocks.size}/${allBlocks.size} filtered blocks " +
                "for local Sakura-1.5B (${state.cloudTranslations.size} clean cloud blocks retained)"
        }

        return when (val localResult = markAsLocal(localTranslator.translatePage(unhandledFallbackBlocks, context))) {
            is TranslationBatchResult.Success -> {
                val merged = LinkedHashMap<Int, String>(
                    state.cloudTranslations.size + localResult.translations.size,
                )
                merged.putAll(state.cloudTranslations)
                merged.putAll(localResult.translations)

                val cloudName = state.cloudEngineUsed ?: DEFAULT_CLOUD_LABEL
                val hybridEngineLabel = "$cloudName + ${localResult.engineUsed}"
                debugLogger?.info(STAGE) {
                    "Hybrid fallback succeeded ($hybridEngineLabel): " +
                        "cloud=${state.cloudTranslations.size}, local=${localResult.translations.size}"
                }
                TranslationBatchResult.Success(
                    translations = merged,
                    engineUsed = hybridEngineLabel,
                    isLocalFallback = true,
                    promptTokens = state.cloudPromptTokens + localResult.promptTokens,
                    completionTokens = state.cloudCompletionTokens + localResult.completionTokens,
                )
            }
            is TranslationBatchResult.Failure -> {
                debugLogger?.warn(STAGE) {
                    "Local fallback unavailable/failed (${localResult.error.javaClass.simpleName}) after partial " +
                        "cloud success; keeping ${state.cloudTranslations.size} clean cloud blocks and skipping " +
                        "filtered blocks ${unhandledFallbackBlocks.map { it.id }}"
                }
                TranslationBatchResult.Success(
                    translations = state.cloudTranslations,
                    engineUsed = state.cloudEngineUsed ?: DEFAULT_CLOUD_LABEL,
                    isLocalFallback = false,
                    promptTokens = state.cloudPromptTokens,
                    completionTokens = state.cloudCompletionTokens,
                )
            }
        }
    }

    private suspend fun bisectFilteredSubset(
        subset: List<TextBlock>,
        depth: Int,
        context: TranslationContext,
        acc: HybridSplitAccumulator,
    ) {
        if (subset.isEmpty()) return
        if (depth > MAX_SPLIT_DEPTH || subset.size <= 1) {
            acc.localFallbackBlocks.addAll(subset)
            return
        }

        val mid = subset.size / 2
        val leftHalf = subset.subList(0, mid)
        val rightHalf = subset.subList(mid, subset.size)

        val leftResult = cloudTranslator.translatePage(leftHalf, context)
        val rightResult = cloudTranslator.translatePage(rightHalf, context)

        val leftFiltered = leftResult is TranslationBatchResult.Failure &&
            leftResult.error is TranslationFailure.ContentFiltered
        val rightFiltered = rightResult is TranslationBatchResult.Failure &&
            rightResult.error is TranslationFailure.ContentFiltered

        // Anti-waste circuit breaker: if BOTH halves still trigger ContentFiltered, stop splitting
        // and route the entire subset directly to local Sakura-1.5B.
        if (leftFiltered && rightFiltered) {
            debugLogger?.info(STAGE) {
                "Circuit breaker tripped at depth=$depth (both halves ContentFiltered, ${subset.size} blocks) " +
                    "-> routing subset to local"
            }
            acc.localFallbackBlocks.addAll(subset)
            return
        }

        handleHalfOutcome(
            half = leftHalf,
            outcome = leftResult,
            depth = depth,
            context = context,
            acc = acc,
        )
        handleHalfOutcome(
            half = rightHalf,
            outcome = rightResult,
            depth = depth,
            context = context,
            acc = acc,
        )
    }

    private suspend fun handleHalfOutcome(
        half: List<TextBlock>,
        outcome: TranslationBatchResult,
        depth: Int,
        context: TranslationContext,
        acc: HybridSplitAccumulator,
    ) {
        when (outcome) {
            is TranslationBatchResult.Success -> {
                acc.cloudTranslations.putAll(outcome.translations)
                if (acc.cloudEngineUsed == null && outcome.engineUsed.isNotBlank()) {
                    acc.cloudEngineUsed = outcome.engineUsed
                }
                acc.cloudPromptTokens += outcome.promptTokens
                acc.cloudCompletionTokens += outcome.completionTokens
            }
            is TranslationBatchResult.Failure -> {
                when {
                    outcome.error is TranslationFailure.ContentFiltered -> {
                        if (depth >= MAX_SPLIT_DEPTH || half.size <= MIN_LEAF_SUBSET_SIZE) {
                            acc.localFallbackBlocks.addAll(half)
                        } else {
                            bisectFilteredSubset(
                                subset = half,
                                depth = depth + 1,
                                context = context,
                                acc = acc,
                            )
                        }
                    }
                    shouldFallbackToLocal(outcome.error) -> {
                        acc.localFallbackBlocks.addAll(half)
                    }
                    else -> {
                        acc.abortFailure = outcome
                    }
                }
            }
        }
    }

    private suspend fun translateWholeSubsetOnLocal(
        blocks: List<TextBlock>,
        context: TranslationContext,
        primaryCloudFailure: TranslationBatchResult.Failure,
    ): TranslationBatchResult {
        return when (val localResult = markAsLocal(localTranslator.translatePage(blocks, context))) {
            is TranslationBatchResult.Success -> {
                debugLogger?.info(STAGE) { "Local fallback succeeded (${localResult.engineUsed})" }
                localResult
            }
            is TranslationBatchResult.Failure -> {
                debugLogger?.warn(STAGE) {
                    "Local fallback unavailable/failed: ${localResult.error.javaClass.simpleName}"
                }
                if (localResult.error is TranslationFailure.LocalModelUnavailable) {
                    primaryCloudFailure
                } else {
                    localResult
                }
            }
        }
    }

    private class HybridSplitAccumulator {
        val cloudTranslations = LinkedHashMap<Int, String>()
        val localFallbackBlocks = ArrayList<TextBlock>()
        var cloudEngineUsed: String? = null
        var cloudPromptTokens: Long = 0L
        var cloudCompletionTokens: Long = 0L
        var abortFailure: TranslationBatchResult.Failure? = null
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
        private const val DEFAULT_CLOUD_LABEL = "Cloud"
        const val MAX_SPLIT_DEPTH = 3
        const val MIN_LEAF_SUBSET_SIZE = 2
    }
}
