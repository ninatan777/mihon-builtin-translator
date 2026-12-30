package mihon.feature.translation.data.translator

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.ContentFilterFallbackStrategy
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationEngineMode
import mihon.feature.translation.domain.model.TranslationFailure
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class FallbackTranslatorTest {

    private val blocks = listOf(
        TextBlock(1, 0f, 0f, 50f, 100f, isVertical = true, originalText = "テスト"),
    )
    private val context = TranslationContext()

    private fun setup(
        mode: TranslationEngineMode,
        cloud: TextTranslator = mockk(),
        local: TextTranslator = mockk(),
    ): Triple<FallbackTranslator, TextTranslator, TextTranslator> {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            engineMode.set(mode)
        }
        return Triple(FallbackTranslator(preferences, cloud, local), cloud, local)
    }

    @Test
    fun `CLOUD_ONLY calls only cloud translator even on ContentFiltered`() = runTest {
        val (router, cloud, local) = setup(TranslationEngineMode.CLOUD_ONLY)
        coEvery { cloud.translatePage(blocks, context) } returns
            TranslationBatchResult.Failure(TranslationFailure.ContentFiltered())

        val result = router.translatePage(blocks, context)

        result.shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.ContentFiltered>()
        coVerify(exactly = 1) { val _ = cloud.translatePage(blocks, context) }
        coVerify(exactly = 0) { val _ = local.translatePage(any(), any()) }
    }

    @Test
    fun `LOCAL_ONLY calls only local translator and stub returns LocalModelUnavailable`() = runTest {
        val (router, cloud, _) = setup(
            mode = TranslationEngineMode.LOCAL_ONLY,
            local = LocalFallbackTranslatorStub(),
        )

        val result = router.translatePage(blocks, context)

        result.shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.LocalModelUnavailable>()
        coVerify(exactly = 0) { val _ = cloud.translatePage(any(), any()) }
    }

    @Test
    fun `CLOUD_WITH_LOCAL_FALLBACK falls back to local on ContentFiltered NetworkError and RateLimited`() = runTest {
        val recoverableFailures = listOf(
            TranslationFailure.ContentFiltered("filtered"),
            TranslationFailure.NetworkError("offline"),
            TranslationFailure.RateLimited("429"),
        )

        for (failure in recoverableFailures) {
            val (router, cloud, local) = setup(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
            coEvery { cloud.translatePage(blocks, context) } returns TranslationBatchResult.Failure(failure)
            coEvery { local.translatePage(blocks, context) } returns TranslationBatchResult.Success(
                translations = mapOf(1 to "测试"),
                engineUsed = "sakura-1.5b",
            )

            val result = router.translatePage(blocks, context)
            val success = result.shouldBeInstanceOf<TranslationBatchResult.Success>()
            success.translations[1] shouldBe "测试"
            success.engineUsed shouldBe "sakura-1.5b"
            success.isLocalFallback shouldBe true
            coVerify(exactly = 1) { val _ = local.translatePage(blocks, context) }
        }
    }

    @Test
    fun `CLOUD_WITH_LOCAL_FALLBACK preserves cloud failure when local model is unavailable`() = runTest {
        val (router, cloud, _) = setup(
            mode = TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK,
            local = LocalFallbackTranslatorStub(),
        )
        coEvery { cloud.translatePage(blocks, context) } returns
            TranslationBatchResult.Failure(TranslationFailure.ContentFiltered("provider risk"))

        val result = router.translatePage(blocks, context)

        val failure = result.shouldBeInstanceOf<TranslationBatchResult.Failure>()
        failure.error.shouldBeInstanceOf<TranslationFailure.ContentFiltered>()
    }

    @Test
    fun `CLOUD_WITH_LOCAL_FALLBACK does not fall back on AuthError or ParseError`() = runTest {
        for (failure in listOf(TranslationFailure.AuthError(), TranslationFailure.ParseError())) {
            val (router, cloud, local) = setup(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
            coEvery { cloud.translatePage(blocks, context) } returns TranslationBatchResult.Failure(failure)

            val result = router.translatePage(blocks, context)

            result.shouldBeInstanceOf<TranslationBatchResult.Failure>().error shouldBe failure
            coVerify(exactly = 0) { val _ = local.translatePage(any(), any()) }
        }
    }

    @Test
    fun `SMART_SPLIT_HYBRID isolates filtered bubble merges clean cloud with local Sakura and sums tokens`() =
        runTest {
            val eightBlocks = (1..8).map { id ->
                TextBlock(id, 0f, 0f, 50f, 100f, isVertical = true, originalText = "台詞_$id")
            }
            val cloud = mockk<TextTranslator>()
            val local = mockk<TextTranslator>()
            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                engineMode.set(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
                contentFilterFallbackStrategy.set(ContentFilterFallbackStrategy.SMART_SPLIT_HYBRID)
            }
            val router = FallbackTranslator(preferences, cloud, local)

            // Only block #6 triggers ContentFiltered on cloud
            coEvery { cloud.translatePage(any(), any()) } answers {
                val subset = firstArg<List<TextBlock>>()
                if (subset.any { it.id == 6 }) {
                    TranslationBatchResult.Failure(TranslationFailure.ContentFiltered("risk on #6"))
                } else {
                    TranslationBatchResult.Success(
                        translations = subset.associate { it.id to "云端_${it.id}" },
                        engineUsed = "deepseek-chat",
                        promptTokens = 20L,
                        completionTokens = 10L,
                    )
                }
            }
            val localSubsets = mutableListOf<List<TextBlock>>()
            coEvery { local.translatePage(capture(localSubsets), any()) } answers {
                val subset = firstArg<List<TextBlock>>()
                TranslationBatchResult.Success(
                    translations = subset.associate { it.id to "本地_${it.id}" },
                    engineUsed = "Sakura-1.5B",
                    promptTokens = 15L,
                    completionTokens = 5L,
                )
            }

            val result = router.translatePage(eightBlocks, context)
                .shouldBeInstanceOf<TranslationBatchResult.Success>()

            // Depth 1: [1..4] cloud ok, [5..8] filtered -> Depth 2: [5..6] filtered (leaf size<=2), [7..8] cloud ok
            result.engineUsed shouldBe "deepseek-chat + Sakura-1.5B"
            result.isLocalFallback shouldBe true
            localSubsets.single().map { it.id } shouldBe listOf(5, 6)
            result.translations[1] shouldBe "云端_1"
            result.translations[4] shouldBe "云端_4"
            result.translations[5] shouldBe "本地_5"
            result.translations[6] shouldBe "本地_6"
            result.translations[7] shouldBe "云端_7"
            result.translations[8] shouldBe "云端_8"
            result.promptTokens shouldBe 55L
            result.completionTokens shouldBe 25L
        }

    @Test
    fun `SMART_SPLIT_HYBRID circuit breaker trips when both halves are filtered avoiding further cloud calls`() =
        runTest {
            val eightBlocks = (1..8).map { id ->
                TextBlock(id, 0f, 0f, 50f, 100f, isVertical = true, originalText = "台詞_$id")
            }
            val cloud = mockk<TextTranslator>()
            val local = mockk<TextTranslator>()
            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                engineMode.set(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
                contentFilterFallbackStrategy.set(ContentFilterFallbackStrategy.SMART_SPLIT_HYBRID)
            }
            val router = FallbackTranslator(preferences, cloud, local)

            // Both #2 (left half) and #7 (right half) trigger ContentFiltered -> circuit breaker trips at depth 1!
            coEvery { cloud.translatePage(any(), any()) } answers {
                val subset = firstArg<List<TextBlock>>()
                if (subset.any { it.id == 2 || it.id == 7 }) {
                    TranslationBatchResult.Failure(TranslationFailure.ContentFiltered("both halves filtered"))
                } else {
                    TranslationBatchResult.Success(
                        translations = subset.associate { it.id to "云端_${it.id}" },
                        engineUsed = "deepseek-chat",
                    )
                }
            }
            coEvery { local.translatePage(any(), any()) } answers {
                val subset = firstArg<List<TextBlock>>()
                TranslationBatchResult.Success(
                    translations = subset.associate { it.id to "本地_${it.id}" },
                    engineUsed = "Sakura-1.5B",
                )
            }

            val result = router.translatePage(eightBlocks, context)
                .shouldBeInstanceOf<TranslationBatchResult.Success>()

            // 1 initial full-page call + 2 depth-1 half calls = 3 total cloud calls (circuit breaker stopped depth 2!)
            coVerify(exactly = 3) { val _ = cloud.translatePage(any(), any()) }
            coVerify(exactly = 1) { val _ = local.translatePage(match { it.size == 8 }, any()) }
            result.engineUsed shouldBe "Sakura-1.5B"
            result.isLocalFallback shouldBe true
            result.translations.size shouldBe 8
        }

    @Test
    fun `a successful half cannot hide a parse failure in the other cloud response`() = runTest {
        val (router, cloud, local) = setup(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
        val page = (1..4).map { blocks.single().copy(id = it) }
        val incomplete = TranslationBatchResult.Failure(TranslationFailure.ParseError())
        coEvery { cloud.translatePage(any(), any()) } returnsMany listOf(
            TranslationBatchResult.Failure(TranslationFailure.ContentFiltered()),
            TranslationBatchResult.Success(mapOf(1 to "甲", 2 to "乙"), "cloud"),
            incomplete,
        )

        router.translatePage(page, context) shouldBe incomplete
        coVerify(exactly = 3) { val _ = cloud.translatePage(any(), any()) }
        coVerify(exactly = 0) { val _ = local.translatePage(any(), any()) }
    }

    @Test
    fun `SMART_SPLIT_HYBRID keeps clean cloud bubbles when local model is not installed after partial cloud success`() =
        runTest {
            val fourBlocks = (1..4).map { id ->
                TextBlock(id, 0f, 0f, 50f, 100f, isVertical = true, originalText = "台詞_$id")
            }
            val cloud = mockk<TextTranslator>()
            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                engineMode.set(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
                contentFilterFallbackStrategy.set(ContentFilterFallbackStrategy.SMART_SPLIT_HYBRID)
            }
            val router = FallbackTranslator(preferences, cloud, LocalFallbackTranslatorStub())

            coEvery { cloud.translatePage(any(), any()) } answers {
                val subset = firstArg<List<TextBlock>>()
                if (subset.any { it.id == 4 }) {
                    TranslationBatchResult.Failure(TranslationFailure.ContentFiltered("filtered #4"))
                } else {
                    TranslationBatchResult.Success(
                        translations = subset.associate { it.id to "云端_${it.id}" },
                        engineUsed = "deepseek-chat",
                    )
                }
            }

            val result = router.translatePage(fourBlocks, context)
                .shouldBeInstanceOf<TranslationBatchResult.Success>()

            result.engineUsed shouldBe "deepseek-chat"
            result.isLocalFallback shouldBe false
            result.translations shouldBe mapOf(1 to "云端_1", 2 to "云端_2")
        }

    @Test
    fun `WHOLE_PAGE_LOCAL skips bisection and routes entire page directly to local on ContentFiltered`() = runTest {
        val fourBlocks = (1..4).map { id ->
            TextBlock(id, 0f, 0f, 50f, 100f, isVertical = true, originalText = "台詞_$id")
        }
        val cloud = mockk<TextTranslator>()
        val local = mockk<TextTranslator>()
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            engineMode.set(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
            contentFilterFallbackStrategy.set(ContentFilterFallbackStrategy.WHOLE_PAGE_LOCAL)
        }
        val router = FallbackTranslator(preferences, cloud, local)

        coEvery { cloud.translatePage(fourBlocks, context) } returns
            TranslationBatchResult.Failure(TranslationFailure.ContentFiltered())
        coEvery { local.translatePage(fourBlocks, context) } returns TranslationBatchResult.Success(
            translations = fourBlocks.associate { it.id to "本地_${it.id}" },
            engineUsed = "Sakura-1.5B",
        )

        val result = router.translatePage(fourBlocks, context)
            .shouldBeInstanceOf<TranslationBatchResult.Success>()

        coVerify(exactly = 1) { val _ = cloud.translatePage(any(), any()) }
        coVerify(exactly = 1) { val _ = local.translatePage(fourBlocks, any()) }
        result.translations.size shouldBe 4
        result.isLocalFallback shouldBe true
    }

    @Test
    fun `treats explicit empty string translation from cloud as handled without triggering local fallback`() =
        runTest {
            val (router, cloud, local) = setup(TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK)
            coEvery { cloud.translatePage(blocks, context) } returns TranslationBatchResult.Success(
                translations = mapOf(1 to ""),
                engineUsed = "deepseek-chat",
            )

            val result = router.translatePage(blocks, context)
                .shouldBeInstanceOf<TranslationBatchResult.Success>()

            result.translations shouldBe mapOf(1 to "")
            result.isLocalFallback shouldBe false
            coVerify(exactly = 0) { val _ = local.translatePage(any(), any()) }
        }
}
