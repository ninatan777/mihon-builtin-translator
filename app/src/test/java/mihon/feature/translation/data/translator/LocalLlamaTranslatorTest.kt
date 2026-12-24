package mihon.feature.translation.data.translator

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.model.ModelErrorKind
import mihon.feature.translation.data.model.ModelInstallState
import mihon.feature.translation.data.model.TranslationModelId
import mihon.feature.translation.data.model.TranslationModelManager
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LocalLlamaTranslatorTest {

    @TempDir
    lateinit var tempDir: File

    private fun makeValidGgufBytes(): ByteArray {
        val bytes = ByteArray(256) { 0x11 }
        bytes[0] = 'G'.code.toByte()
        bytes[1] = 'G'.code.toByte()
        bytes[2] = 'U'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        return bytes
    }

    @Test
    fun `occupies zero memory until first use translates 1 block per call and auto-unloads after 60s idle`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preferences = TranslationPreferences(InMemoryPreferenceStore())
            val manager = TranslationModelManager(
                modelsDir = File(tempDir, "models"),
                client = OkHttpClient(),
                preferences = preferences,
                parentScope = backgroundScope,
                openUriInputStream = { null },
                dispatcher = dispatcher,
            )

            var loadCount = 0
            var releaseCount = 0
            val receivedPrompts = mutableListOf<String>()

            val fakeBackend = object : LlamaBackend {
                override fun load(modelFile: File, nCtx: Int, threads: Int): LlamaBackend.Session {
                    loadCount++
                    nCtx shouldBe 2048
                    return object : LlamaBackend.Session {
                        override fun complete(
                            prompt: String,
                            stopWords: List<String>,
                            maxTokens: Int,
                            threads: Int,
                            shouldCancel: () -> Boolean,
                        ): LlamaBackend.CompletionOutput {
                            receivedPrompts.add(prompt)
                            return LlamaBackend.CompletionOutput(
                                text = "本地译文_${receivedPrompts.size}<|im_end|>",
                                promptTokens = 30L,
                                completionTokens = 8L,
                            )
                        }

                        override fun release() {
                            releaseCount++
                        }
                    }
                }
            }

            val translator = LocalLlamaTranslator(
                modelManager = manager,
                parentScope = backgroundScope,
                backend = fakeBackend,
                dispatcher = dispatcher,
                idleUnloadTimeout = 60.seconds,
            )

            // 0 RAM at startup before any request
            translator.isLoadedInMemory.value shouldBe false
            loadCount shouldBe 0

            // Rejects non-GGUF SAF import for LOCAL_LLM_SAKURA_1_5B, then accepts valid GGUF header
            val badImport = manager.importModelAwait(TranslationModelId.LOCAL_LLM_SAKURA_1_5B) {
                ByteArrayInputStream(ByteArray(256) { 0x00 })
            }
            badImport shouldBe false
            manager.states.value[TranslationModelId.LOCAL_LLM_SAKURA_1_5B]
                .shouldBeInstanceOf<ModelInstallState.Error>()
                .kind shouldBe ModelErrorKind.INVALID_FILE

            val okImport = manager.importModelAwait(TranslationModelId.LOCAL_LLM_SAKURA_1_5B) {
                ByteArrayInputStream(makeValidGgufBytes())
            }
            okImport shouldBe true
            translator.isLoadedInMemory.value shouldBe false

            // First translation call lazy-loads Sakura-1.5B and runs 1 block per completion call
            val blocks = listOf(
                TextBlock(1, 0f, 0f, 50f, 120f, isVertical = true, originalText = "行くぞ！"),
                TextBlock(2, 60f, 0f, 110f, 120f, isVertical = true, originalText = "待って！"),
            )
            val batch = translator.translatePage(blocks, TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()

            loadCount shouldBe 1
            translator.isLoadedInMemory.value shouldBe true
            receivedPrompts.size shouldBe 2
            batch.engineUsed shouldBe "Sakura-1.5B"
            batch.isLocalFallback shouldBe true
            batch.translations shouldBe mapOf(1 to "本地译文_1", 2 to "本地译文_2")
            batch.promptTokens shouldBe 60L
            batch.completionTokens shouldBe 16L

            // Still resident at 59s, then automatically unloaded after 60s idle
            advanceTimeBy(59.seconds)
            runCurrent()
            translator.isLoadedInMemory.value shouldBe true
            releaseCount shouldBe 0

            advanceTimeBy(2.seconds)
            runCurrent()
            translator.isLoadedInMemory.value shouldBe false
            releaseCount shouldBe 1
        }

    @Test
    fun `unloads on model deletion and maps UnsatisfiedLinkError to LocalModelUnavailable without crashing`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preferences = TranslationPreferences(InMemoryPreferenceStore())
            val manager = TranslationModelManager(
                modelsDir = File(tempDir, "models_jni"),
                client = OkHttpClient(),
                preferences = preferences,
                parentScope = backgroundScope,
                openUriInputStream = { null },
                dispatcher = dispatcher,
            )
            manager.importModelAwait(TranslationModelId.LOCAL_LLM_SAKURA_1_5B) {
                ByteArrayInputStream(makeValidGgufBytes())
            } shouldBe true

            var throwUnsatisfiedLink = false
            var released = 0
            val backend = object : LlamaBackend {
                override fun load(modelFile: File, nCtx: Int, threads: Int): LlamaBackend.Session {
                    if (throwUnsatisfiedLink) {
                        throw UnsatisfiedLinkError("dlopen failed: librnllama.so")
                    }
                    return object : LlamaBackend.Session {
                        override fun complete(
                            prompt: String,
                            stopWords: List<String>,
                            maxTokens: Int,
                            threads: Int,
                            shouldCancel: () -> Boolean,
                        ) = LlamaBackend.CompletionOutput("学长，今天天气真好呢！", 20L, 10L)

                        override fun release() {
                            released++
                        }
                    }
                }
            }

            val translator = LocalLlamaTranslator(
                modelManager = manager,
                parentScope = backgroundScope,
                backend = backend,
                dispatcher = dispatcher,
            )

            val testOk = translator.testLocalModel()
            testOk.isSuccess shouldBe true
            testOk.getOrThrow().translatedSample shouldBe "学长，今天天气真好呢！"
            translator.isLoadedInMemory.value shouldBe true

            // Deleting model immediately triggers registered change listener -> unloadNow()
            manager.deleteModel(TranslationModelId.LOCAL_LLM_SAKURA_1_5B)
            advanceUntilIdle()
            translator.isLoadedInMemory.value shouldBe false
            released shouldBe 1

            // Re-import and simulate UnsatisfiedLinkError
            manager.importModelAwait(TranslationModelId.LOCAL_LLM_SAKURA_1_5B) {
                ByteArrayInputStream(makeValidGgufBytes())
            } shouldBe true
            throwUnsatisfiedLink = true

            val failResult = translator.translatePage(
                listOf(TextBlock(1, 0f, 0f, 50f, 100f, isVertical = true, originalText = "テスト")),
                TranslationContext(),
            ).shouldBeInstanceOf<TranslationBatchResult.Failure>()
            failResult.error.shouldBeInstanceOf<TranslationFailure.LocalModelUnavailable>()
        }
}
