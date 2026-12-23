package mihon.feature.translation.data.translator

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.domain.engine.TextTranslator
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
}
