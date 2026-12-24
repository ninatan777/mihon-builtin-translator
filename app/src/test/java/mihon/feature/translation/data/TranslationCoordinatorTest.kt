package mihon.feature.translation.data

import android.graphics.Bitmap
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.feature.translation.data.vision.PlaceholderOcrEngine
import mihon.feature.translation.data.vision.PlaceholderTextDetector
import mihon.feature.translation.domain.engine.ImageTypesetter
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationCoordinatorTest {

    @TempDir
    lateinit var tempDir: File

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun makeChapterPages(chapterId: Long = 100L, count: Int = 4): List<ReaderPage> {
        val readerChapter = ReaderChapter(Chapter.create().copy(id = chapterId, name = "Chapter 1"))
        val pages = (0 until count).map { idx ->
            val originalContent = "original-image-page-$idx".encodeToByteArray()
            ReaderPage(
                index = idx,
                stream = { ByteArrayInputStream(originalContent) },
            ).apply {
                chapter = readerChapter
                status = Page.State.Ready
            }
        }
        readerChapter.state = ReaderChapter.State.Loaded(pages)
        return pages
    }

    private fun TestScope.makeCache(): TranslationCache {
        return TranslationCache(
            rootDir = File(tempDir, "cache"),
            indexDir = File(tempDir, "index"),
            json = json,
            scope = backgroundScope,
            formatSize = { "$it B" },
            metaTtl = 30.minutes,
            renderedTtl = 30.minutes,
            saveDelay = Duration.ZERO,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
    }

    @Test
    fun `emits Unavailable without mutating original stream when M1 placeholder OCR engines are active`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            preloadPages.set(0)
        }
        val coordinator = TranslationCoordinator(
            textDetector = PlaceholderTextDetector(),
            ocrEngine = PlaceholderOcrEngine(),
            textTranslator = mockk(relaxed = true),
            imageTypesetter = mockk(relaxed = true),
            cache = makeCache(),
            preferences = preferences,
            parentScope = backgroundScope,
            dispatcher = dispatcher,
            decodeBitmap = { mockk(relaxed = true) },
            encodeBitmap = { "encoded".encodeToByteArray() },
        )

        val pages = makeChapterPages(count = 2)
        val originalStreamRef = pages[0].stream

        coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 1L, mangaTitle = "Test")
        advanceUntilIdle()

        pages[0].translationStateFlow.value.shouldBeInstanceOf<TranslationStatus.Unavailable>()
        pages[0].stream shouldBe originalStreamRef
        pages[0].effectiveStream(translationEnabled = true)?.invoke()?.use {
            it.readBytes().decodeToString()
        } shouldBe "original-image-page-0"
    }

    @Test
    fun `short-circuits to NoText with zero OCR or LLM calls when detector finds zero blocks`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val detector = mockk<TextDetector>()
        val ocr = mockk<OcrEngine>()
        val translator = mockk<TextTranslator>()
        val typesetter = mockk<ImageTypesetter>()

        every { detector.isAvailable } returns true
        every { ocr.isAvailable } returns true
        coEvery { detector.detect(any()) } returns emptyList()

        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            preloadPages.set(0)
        }
        val coordinator = TranslationCoordinator(
            textDetector = detector,
            ocrEngine = ocr,
            textTranslator = translator,
            imageTypesetter = typesetter,
            cache = makeCache(),
            preferences = preferences,
            parentScope = backgroundScope,
            dispatcher = dispatcher,
            decodeBitmap = { mockk(relaxed = true) },
            encodeBitmap = { "encoded".encodeToByteArray() },
        )

        val pages = makeChapterPages(count = 1)
        coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 1L, mangaTitle = "Test")
        advanceUntilIdle()

        pages[0].translationStateFlow.value shouldBe TranslationStatus.NoText
        coVerify(exactly = 0) { val _ = ocr.recognize(any(), any(), any()) }
        coVerify(exactly = 0) { val _ = translator.translatePage(any(), any()) }
        coVerify(exactly = 0) { val _ = typesetter.render(any(), any(), any(), any()) }
    }

    @Test
    fun `executes full pipeline caches meta and rendered re-renders on fontScale change and toggles original`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()
            val fakeBitmap = mockk<Bitmap>(relaxed = true)

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true

            val detected = listOf(
                TextBlock(1, 10f, 10f, 60f, 150f, isVertical = true, originalText = ""),
                TextBlock(2, 80f, 10f, 120f, 150f, isVertical = true, originalText = "", isSfx = true),
                TextBlock(3, 140f, 10f, 180f, 150f, isVertical = true, originalText = "", isSfx = true),
            )
            val recognized = listOf(
                TextBlock(1, 10f, 10f, 60f, 150f, isVertical = true, originalText = "行くぞ！"),
                TextBlock(2, 80f, 10f, 120f, 150f, isVertical = true, originalText = "……隣かぁ", isSfx = true),
                TextBlock(3, 140f, 10f, 180f, 150f, isVertical = true, originalText = "ゴゴゴ", isSfx = true),
            )

            val observedOcrProgress = mutableListOf<Float>()
            coEvery { detector.detect(any()) } returns detected
            coEvery { ocr.recognize(any(), any(), any()) } answers {
                val cb = thirdArg<((Float) -> Unit)?>()
                cb?.invoke(0.5f)
                observedOcrProgress.add(0.5f)
                cb?.invoke(1.0f)
                observedOcrProgress.add(1.0f)
                recognized
            }
            val capturedContexts = mutableListOf<TranslationContext>()
            val capturedTranslatedInputs = mutableListOf<List<TextBlock>>()
            coEvery { translator.translatePage(capture(capturedTranslatedInputs), capture(capturedContexts)) } answers {
                TranslationBatchResult.Success(
                    translations = mapOf(
                        1 to "出发吧！",
                        2 to "……在隔壁啊",
                    ),
                    engineUsed = "deepseek-chat",
                    promptTokens = 50L,
                    completionTokens = 12L,
                )
            }
            coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(1)
                sfxMode.set(SfxTranslationMode.SPEECH_ONLY_KEEP_SFX)
            }
            val coordinator = TranslationCoordinator(
                textDetector = detector,
                ocrEngine = ocr,
                textTranslator = translator,
                imageTypesetter = typesetter,
                cache = makeCache(),
                preferences = preferences,
                parentScope = backgroundScope,
                dispatcher = dispatcher,
                decodeBitmap = { fakeBitmap },
                encodeBitmap = { "translated-image-bytes".encodeToByteArray() },
            )

            val pages = makeChapterPages(count = 3)
            val page0OriginalStream = pages[0].stream

            // Translates current page (0) and preload page (1)
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 7L, mangaTitle = "Adventure")
            advanceUntilIdle()

            pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            pages[0].stream shouldBe page0OriginalStream

            // OCR runs on all 3 detected blocks first; unbubbled Kanji monologue (#2) is promoted to dialogue
            // while true katakana SFX (#3) is skipped before LLM under SPEECH_ONLY_KEEP_SFX
            coVerify(exactly = 2) {
                val _ = ocr.recognize(any(), match { blocks -> blocks.size == 3 }, any())
            }
            capturedTranslatedInputs.first().map { it.id } shouldBe listOf(1, 2)
            capturedTranslatedInputs.first().all { !it.isSfx } shouldBe true
            observedOcrProgress shouldContain 0.5f
            observedOcrProgress shouldContain 1.0f

            // Selecting page 2 receives sliding 1-2 page dialogue context from pages 0 and 1
            coordinator.onPageSelected(pages, currentIndex = 2, mangaId = 7L, mangaTitle = "Adventure")
            advanceUntilIdle()
            pages[2].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            capturedContexts.last().previousPagesContext shouldContain "行くぞ！ => 出发吧！"

            // Effective stream returns translated bytes, and toggleShowOriginal flips cleanly back to original
            pages[0].effectiveStream(translationEnabled = true)?.invoke()?.use {
                it.readBytes().decodeToString()
            } shouldBe "translated-image-bytes"

            coordinator.toggleShowOriginal(pages[0]) shouldBe true
            pages[0].effectiveStream(translationEnabled = true)?.invoke()?.use {
                it.readBytes().decodeToString()
            } shouldBe "original-image-page-0"

            coordinator.toggleShowOriginal(pages[0]) shouldBe false

            // Changing fontScale re-renders from cached meta WITHOUT calling detector, OCR, or translator again
            preferences.fontScale.set(1.25f)
            coordinator.refreshRenderedPages(pages, currentIndex = 0, mangaId = 7L, mangaTitle = "Adventure")
            advanceUntilIdle()

            coVerify(exactly = 3) { val _ = detector.detect(any()) }
            coVerify(exactly = 3) { val _ = translator.translatePage(any(), any()) }
            coVerify(exactly = 5) { val _ = typesetter.render(any(), any(), any(), any()) }
            preferences.getStats().pagesTranslated shouldBe 3L
            preferences.getStats().totalTokens shouldBe 186L
        }
}
