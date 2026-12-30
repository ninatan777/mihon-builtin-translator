package mihon.feature.translation.data

import android.graphics.Bitmap
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.vision.PlaceholderOcrEngine
import mihon.feature.translation.data.vision.PlaceholderTextDetector
import mihon.feature.translation.domain.engine.ImageTypesetter
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationCacheAutoCleanPolicy
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationStatus
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import java.io.ByteArrayInputStream
import java.io.File
import java.time.ZoneOffset
import kotlin.coroutines.CoroutineContext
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

    @Test
    fun `late cancellation from a previous book leaves the new page queued`() = runTest {
        val standard = StandardTestDispatcher(testScheduler)
        var delayCleanup = false
        var cleanup: Runnable? = null
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (delayCleanup) {
                    delayCleanup = false
                    cleanup = block
                } else {
                    standard.dispatch(context, block)
                }
            }
        }
        val coordinator = makeUnavailableCoordinator(dispatcher)
        coordinator.beginMangaSession(1L)
        runCurrent()

        delayCleanup = true
        coordinator.cancelAll()
        val page = makeChapterPages(count = 1).single().apply { status = Page.State.Queue }
        coordinator.onPageSelected(listOf(page), currentIndex = 0, mangaId = 2L, mangaTitle = "Second")
        runCurrent()
        page.translationStateFlow.value shouldBe TranslationStatus.Queued

        requireNotNull(cleanup).run()
        runCurrent()
        page.translationStateFlow.value shouldBe TranslationStatus.Queued
        page.status = Page.State.Ready
        advanceUntilIdle()
        page.translationStateFlow.value.shouldBeInstanceOf<TranslationStatus.Unavailable>()
    }

    @Test
    fun `a jump between dequeue and processing cancels the page waiting for an image`() = runTest {
        val pages = makeChapterPages(count = 3)
        pages.first().status = Page.State.Queue
        val standard = StandardTestDispatcher(testScheduler)
        lateinit var coordinator: TranslationCoordinator
        var jumped = false
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                standard.dispatch(context, block)
                if (!jumped && pages.first().translationStateFlow.value == TranslationStatus.Queued) {
                    // Queue the worker and the jump behind the same lock, in that order.
                    jumped = true
                    coordinator.onPageSelected(pages, currentIndex = 2, mangaId = 1L, mangaTitle = "Jump")
                    runCurrent()
                }
            }
        }
        coordinator = makeUnavailableCoordinator(dispatcher)
        coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 1L, mangaTitle = "Jump")
        advanceUntilIdle()

        jumped shouldBe true
        pages.last().translationStateFlow.value.shouldBeInstanceOf<TranslationStatus.Unavailable>()
        pages.first().translationStateFlow.value shouldBe TranslationStatus.Idle
    }

    private fun TestScope.makeUnavailableCoordinator(dispatcher: CoroutineDispatcher): TranslationCoordinator {
        return TranslationCoordinator(
            textDetector = PlaceholderTextDetector(),
            ocrEngine = PlaceholderOcrEngine(),
            textTranslator = mockk(relaxed = true),
            imageTypesetter = mockk(relaxed = true),
            cache = makeCache(),
            preferences = TranslationPreferences(InMemoryPreferenceStore()),
            parentScope = backgroundScope,
            dispatcher = dispatcher,
        )
    }

    @Test
    fun `isolates dialogue context across manga switches and guards against late responses or stale onCleared`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()
            val fakeBitmap = mockk<Bitmap>(relaxed = true)

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true
            coEvery { detector.warmUp() } returns Unit
            coEvery { ocr.warmUp() } returns Unit
            coEvery { detector.closeSessions() } returns Unit
            coEvery { ocr.closeSessions() } returns Unit
            coEvery { detector.detect(any()) } returns listOf(
                TextBlock(1, 10f, 10f, 60f, 140f, isVertical = true, originalText = ""),
            )
            coEvery { ocr.recognize(any(), any(), any()) } answers {
                listOf(TextBlock(1, 10f, 10f, 60f, 140f, isVertical = true, originalText = "先輩、急ごう！"))
            }
            coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

            val bookADeferredPage1 = CompletableDeferred<TranslationBatchResult>()
            val bookBCapturedContexts = mutableListOf<TranslationContext>()

            coEvery { translator.translatePage(any(), any()) } coAnswers {
                val ctx = secondArg<TranslationContext>()
                if (ctx.mangaTitle == "Book A_slow") {
                    bookADeferredPage1.await()
                } else if (ctx.mangaTitle == "Book A") {
                    TranslationBatchResult.Success(
                        translations = mapOf(1 to "前辈，快走吧！"),
                        engineUsed = "deepseek-chat",
                    )
                } else {
                    bookBCapturedContexts.add(ctx)
                    TranslationBatchResult.Success(
                        translations = mapOf(1 to "第二本书的台词"),
                        engineUsed = "deepseek-chat",
                    )
                }
            }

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
                decodeBitmap = { fakeBitmap },
                encodeBitmap = { "rendered".encodeToByteArray() },
            )

            // 1. Translate Book A page 0 so Book A records dialogue history at (mangaId=101, chapterId=100, page=0)
            val tokenA = coordinator.beginMangaSession(mangaId = 101L)
            val bookAPages = makeChapterPages(chapterId = 100L, count = 2)
            coordinator.onPageSelected(bookAPages, currentIndex = 0, mangaId = 101L, mangaTitle = "Book A")
            advanceUntilIdle()
            bookAPages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")

            // 2. Start an in-flight slow request on Book A page 1
            coordinator.onPageSelected(bookAPages, currentIndex = 1, mangaId = 101L, mangaTitle = "Book A_slow")
            runCurrent()

            // 3. Before Book A finishes, user opens Book B (mangaId=202, even with identical chapterId=100!)
            val tokenB = coordinator.beginMangaSession(mangaId = 202L)
            // Book A's old Activity onCleared() runs AFTER Book B started — must NOT cancel Book B!
            coordinator.endMangaSession(sessionToken = tokenA, mangaId = 101L)

            // Unblock any dangling Book A response
            bookADeferredPage1.complete(
                TranslationBatchResult.Success(
                    translations = mapOf(1 to "来自旧书的延迟响应"),
                    engineUsed = "deepseek-chat",
                ),
            )

            val bookBPages = listOf(0, 1).map { idx ->
                ReaderPage(
                    index = idx,
                    stream = { ByteArrayInputStream("book-b-image-$idx".encodeToByteArray()) },
                ).apply {
                    chapter = ReaderChapter(Chapter.create().copy(id = 100L, name = "Ch 1"))
                    status = Page.State.Ready
                }
            }
            // Translate Book B page 1 directly: prior context from Book A page 0 MUST NOT bleed into Book B!
            coordinator.onPageSelected(bookBPages, currentIndex = 1, mangaId = 202L, mangaTitle = "Book B")
            advanceUntilIdle()

            bookBPages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            bookBCapturedContexts.single().previousPagesContext.shouldBeEmpty()
            bookAPages[1].translatedStream shouldBe null

            coordinator.endMangaSession(sessionToken = tokenB, mangaId = 202L)
            advanceUntilIdle()
        }

    @Test
    fun `applies auto-clean policies on reader exit and manga switch while preserving whitelisted manga`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val detector = mockk<TextDetector>()
        val ocr = mockk<OcrEngine>()
        val translator = mockk<TextTranslator>()
        val typesetter = mockk<ImageTypesetter>()
        val fakeBitmap = mockk<Bitmap>(relaxed = true)

        every { detector.isAvailable } returns true
        every { ocr.isAvailable } returns true
        coEvery { detector.warmUp() } returns Unit
        coEvery { ocr.warmUp() } returns Unit
        coEvery { detector.closeSessions() } returns Unit
        coEvery { ocr.closeSessions() } returns Unit
        coEvery { detector.detect(any()) } returns listOf(
            TextBlock(1, 10f, 10f, 60f, 140f, isVertical = true, originalText = ""),
        )
        coEvery { ocr.recognize(any(), any(), any()) } returns listOf(
            TextBlock(1, 10f, 10f, 60f, 140f, isVertical = true, originalText = "テスト"),
        )
        coEvery { translator.translatePage(any(), any()) } returns TranslationBatchResult.Success(
            translations = mapOf(1 to "测试"),
            engineUsed = "deepseek-chat",
        )
        coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            preloadPages.set(0)
            cacheAutoCleanPolicy.set(TranslationCacheAutoCleanPolicy.ON_READER_EXIT_CURRENT_MANGA)
            setCacheProtected(mangaId = 202L, protected = true)
        }
        val cache = makeCache()
        val coordinator = TranslationCoordinator(
            textDetector = detector,
            ocrEngine = ocr,
            textTranslator = translator,
            imageTypesetter = typesetter,
            cache = cache,
            preferences = preferences,
            parentScope = backgroundScope,
            dispatcher = dispatcher,
            decodeBitmap = { fakeBitmap },
            encodeBitmap = { ByteArray(600) { 0x11 } },
        )

        // Unprotected Book 101 -> cache is cleaned on exit
        val token101 = coordinator.beginMangaSession(101L)
        val pages101 = listOf(
            ReaderPage(index = 0, stream = { ByteArrayInputStream("m101-p0".encodeToByteArray()) }).apply {
                chapter = ReaderChapter(Chapter.create().copy(id = 1L))
                status = Page.State.Ready
            },
        )
        coordinator.onPageSelected(pages101, currentIndex = 0, mangaId = 101L, mangaTitle = "Unprotected")
        advanceUntilIdle()
        cache.cachedMangaSummary()[101L] shouldNotBe null

        coordinator.endMangaSession(token101, mangaId = 101L)
        advanceUntilIdle()
        cache.cachedMangaSummary()[101L] shouldBe null

        // Whitelisted Book 202 -> cache is preserved on exit AND on switch to Book 303!
        val token202 = coordinator.beginMangaSession(202L)
        val pages202 = listOf(
            ReaderPage(index = 0, stream = { ByteArrayInputStream("m202-p0".encodeToByteArray()) }).apply {
                chapter = ReaderChapter(Chapter.create().copy(id = 2L))
                status = Page.State.Ready
            },
        )
        coordinator.onPageSelected(pages202, currentIndex = 0, mangaId = 202L, mangaTitle = "Protected")
        advanceUntilIdle()
        coordinator.endMangaSession(token202, mangaId = 202L)
        advanceUntilIdle()
        cache.cachedMangaSummary()[202L] shouldNotBe null

        // Switch policy to ON_SWITCH_MANGA_CLEAN_OTHERS: seed unprotected Book 101, then switch to Book 303
        preferences.cacheAutoCleanPolicy.set(TranslationCacheAutoCleanPolicy.ON_SWITCH_MANGA_CLEAN_OTHERS)
        val _ = coordinator.beginMangaSession(101L)
        val pages101Again = listOf(
            ReaderPage(index = 0, stream = { ByteArrayInputStream("m101-p0-again".encodeToByteArray()) }).apply {
                chapter = ReaderChapter(Chapter.create().copy(id = 1L))
                status = Page.State.Ready
            },
        )
        coordinator.onPageSelected(pages101Again, currentIndex = 0, mangaId = 101L, mangaTitle = "Unprotected")
        advanceUntilIdle()
        cache.cachedMangaSummary().keys shouldBe setOf(202L, 101L)

        // Switching to Book 303 evicts unprotected 101L while preserving whitelisted 202L!
        val _ = coordinator.beginMangaSession(303L)
        advanceUntilIdle()
        cache.cachedMangaSummary().keys shouldBe setOf(202L)
    }

    @Test
    fun `preserves short vocalizations before LLM when preserveShortVocals is enabled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val detector = mockk<TextDetector>()
        val ocr = mockk<OcrEngine>()
        val translator = mockk<TextTranslator>()
        val typesetter = mockk<ImageTypesetter>()
        val fakeBitmap = mockk<Bitmap>(relaxed = true)

        every { detector.isAvailable } returns true
        every { ocr.isAvailable } returns true
        coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

        val vocalOnlyBlocks = listOf(
            TextBlock(1, 10f, 10f, 50f, 100f, isVertical = true, originalText = "んっ", isSfx = false),
            TextBlock(2, 70f, 10f, 110f, 120f, isVertical = true, originalText = "はぁ…はぁ…", isSfx = false),
        )
        val mixedBlocks = listOf(
            TextBlock(1, 10f, 10f, 50f, 100f, isVertical = true, originalText = "うううう", isSfx = false),
            TextBlock(2, 80f, 10f, 140f, 180f, isVertical = true, originalText = "大丈夫ですか？", isSfx = false),
        )

        var currentOcrOutput = vocalOnlyBlocks
        coEvery { detector.detect(any()) } answers { currentOcrOutput.map { it.copy(originalText = "") } }
        coEvery { ocr.recognize(any(), any(), any()) } answers { currentOcrOutput }

        val sentToLlm = mutableListOf<List<TextBlock>>()
        coEvery { translator.translatePage(capture(sentToLlm), any()) } answers {
            val blocks = firstArg<List<TextBlock>>()
            TranslationBatchResult.Success(
                translations = blocks.associate { it.id to "译:${it.originalText}" },
                engineUsed = "deepseek-chat",
            )
        }

        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            preloadPages.set(0)
            preserveShortVocals.set(true)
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
            encodeBitmap = { "rendered".encodeToByteArray() },
        )

        val pages = makeChapterPages(chapterId = 77L, count = 2)

        // Page 0 has only short vocalizations -> NoText with 0 LLM calls
        coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 9L, mangaTitle = "VocalTest")
        advanceUntilIdle()
        pages[0].translationStateFlow.value shouldBe TranslationStatus.NoText
        coVerify(exactly = 0) { val _ = translator.translatePage(any(), any()) }

        // Page 1 has "うううう" + "大丈夫ですか？" -> only "大丈夫ですか？" is sent to LLM
        currentOcrOutput = mixedBlocks
        coordinator.onPageSelected(pages, currentIndex = 1, mangaId = 9L, mangaTitle = "VocalTest")
        advanceUntilIdle()
        pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
        sentToLlm.single().map { it.originalText } shouldBe listOf("大丈夫ですか？")

        // Turning preserveShortVocals OFF invalidates configFingerprint and translates Page 0's vocalizations
        currentOcrOutput = vocalOnlyBlocks
        preferences.preserveShortVocals.set(false)
        coordinator.refreshRenderedPages(pages, currentIndex = 0, mangaId = 9L, mangaTitle = "VocalTest")
        advanceUntilIdle()
        pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
        sentToLlm.last().map { it.originalText } shouldBe listOf("んっ", "はぁ…はぁ…")
    }

    @Test
    fun `skips pure punctuation blocks even when preserveShortVocals is off and shares translatePageDirect cache`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()
            val fakeBitmap = mockk<Bitmap>(relaxed = true) {
                every { width } returns 800
                every { height } returns 1200
            }

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true
            coEvery { detector.warmUp() } returns Unit
            coEvery { ocr.warmUp() } returns Unit
            coEvery { detector.closeSessions() } returns Unit
            coEvery { ocr.closeSessions() } returns Unit

            val rawBlocks = listOf(
                TextBlock(1, 20f, 20f, 60f, 100f, isVertical = true, originalText = "……"),
                TextBlock(2, 80f, 20f, 120f, 100f, isVertical = true, originalText = "！？"),
                TextBlock(3, 150f, 20f, 220f, 180f, isVertical = true, originalText = "行くぞ！"),
            )
            val sentToLlm = mutableListOf<List<TextBlock>>()

            coEvery { detector.detect(any()) } returns rawBlocks
            coEvery { ocr.recognize(any(), any(), any()) } returns rawBlocks
            coEvery { translator.translatePage(any(), any()) } answers {
                val blocks = firstArg<List<TextBlock>>()
                sentToLlm.add(blocks)
                TranslationBatchResult.Success(
                    translations = blocks.associate { it.id to "走吧！" },
                    engineUsed = "deepseek-chat",
                )
            }
            coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(0)
                preserveShortVocals.set(false)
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
                encodeBitmap = { "rendered-direct".encodeToByteArray() },
            )

            val pages = makeChapterPages(chapterId = 88L, count = 1)

            // 1) Background pre-translate runs full pipeline, filtering out "……" and "！？" before LLM
            val firstOutcome = coordinator.translatePageDirect(
                page = pages[0],
                mangaId = 55L,
                mangaTitle = "DirectManga",
            )
            val translatedOutcome =
                firstOutcome.shouldBeInstanceOf<TranslationCoordinator.DirectPageTranslationOutcome.Translated>()
            translatedOutcome.fromCache shouldBe false
            translatedOutcome.dialogueLines shouldContain "行くぞ！ => 走吧！"
            sentToLlm.single().map { it.originalText } shouldBe listOf("行くぞ！")

            // 2) Second direct call hits rendered cache immediately with 0 extra LLM calls
            val secondOutcome = coordinator.translatePageDirect(
                page = pages[0],
                mangaId = 55L,
                mangaTitle = "DirectManga",
            ).shouldBeInstanceOf<TranslationCoordinator.DirectPageTranslationOutcome.Translated>()
            secondOutcome.fromCache shouldBe true
            sentToLlm.size shouldBe 1

            // 3) Opening the pre-translated page in the live reader hits the shared cache immediately
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 55L, mangaTitle = "DirectManga")
            advanceUntilIdle()
            pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            sentToLlm.size shouldBe 1
        }

    @Test
    fun `extends preload past NoText pages only for already-Ready images and enforces +4 extension cap`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true

            val dialogueBlock = TextBlock(
                id = 1,
                left = 20f,
                top = 20f,
                right = 120f,
                bottom = 200f,
                isVertical = true,
                originalText = "台詞があります",
            )

            // Track which page indices have text via distinct fake Bitmap instances per page
            val bitmapsByPageIndex = HashMap<Int, Bitmap>()
            val noTextPageIndices = HashSet<Int>()

            fun bitmapForBytes(bytes: ByteArray): Bitmap {
                val pageIdx = bytes.decodeToString().substringAfterLast('-').toInt()
                return bitmapsByPageIndex.getOrPut(pageIdx) {
                    mockk(relaxed = true) {
                        every { width } returns 800
                        every { height } returns 1200
                    }
                }
            }

            coEvery { detector.detect(any()) } answers {
                val bmp = firstArg<Bitmap>()
                val idx = bitmapsByPageIndex.entries.first { it.value === bmp }.key
                if (idx in noTextPageIndices) emptyList() else listOf(dialogueBlock)
            }
            coEvery { ocr.recognize(any(), any(), any()) } returns listOf(dialogueBlock)
            coEvery { translator.translatePage(any(), any()) } returns TranslationBatchResult.Success(
                translations = mapOf(1 to "有台词"),
                engineUsed = "deepseek-chat",
            )
            coEvery { typesetter.render(any(), any(), any(), any()) } answers { firstArg() }

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(2)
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
                decodeBitmap = ::bitmapForBytes,
                encodeBitmap = { "rendered".encodeToByteArray() },
            )

            // Subcase A: Pages 1 and 2 are NoText, while Page 3 & 4 are still downloading -> do NOT stall/enqueue P3/P4
            val downloadingChapter = makeChapterPages(chapterId = 301L, count = 6)
            noTextPageIndices.clear()
            noTextPageIndices.addAll(listOf(1, 2))
            downloadingChapter[3].status = Page.State.DownloadImage
            downloadingChapter[4].status = Page.State.DownloadImage

            coordinator.onPageSelected(downloadingChapter, currentIndex = 0, mangaId = 12L, mangaTitle = "Lookahead")
            advanceUntilIdle()

            downloadingChapter[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            downloadingChapter[1].translationStateFlow.value shouldBe TranslationStatus.NoText
            downloadingChapter[2].translationStateFlow.value shouldBe TranslationStatus.NoText
            downloadingChapter[3].translationStateFlow.value shouldBe TranslationStatus.Idle
            downloadingChapter[4].translationStateFlow.value shouldBe TranslationStatus.Idle

            // Subcase B: Pages 1 and 2 are NoText, Pages 3 and 4 are already Ready -> extends lookahead to P3 and P4
            val readyChapter = makeChapterPages(chapterId = 302L, count = 6)
            coordinator.onPageSelected(readyChapter, currentIndex = 0, mangaId = 12L, mangaTitle = "Lookahead")
            advanceUntilIdle()

            readyChapter[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            readyChapter[1].translationStateFlow.value shouldBe TranslationStatus.NoText
            readyChapter[2].translationStateFlow.value shouldBe TranslationStatus.NoText
            readyChapter[3].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            readyChapter[4].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            // Stop once preloadPages (2) non-NoText lookahead pages (P3 & P4) are ready -> P5 remains Idle
            readyChapter[5].translationStateFlow.value shouldBe TranslationStatus.Idle

            // Subcase C: +4 safety cap (preloadPages=2 -> max index = 0 + 2 + 4 = 6; index 7 is never scanned)
            val allIllustrationsChapter = makeChapterPages(chapterId = 303L, count = 9).onEach { p ->
                val uniqueBytes = "ch303-unique-page-${p.index}".encodeToByteArray()
                p.stream = { ByteArrayInputStream(uniqueBytes) }
            }
            noTextPageIndices.clear()
            noTextPageIndices.addAll(1..6)

            coordinator.onPageSelected(
                allIllustrationsChapter,
                currentIndex = 0,
                mangaId = 12L,
                mangaTitle = "Lookahead",
            )
            advanceUntilIdle()

            for (idx in 1..6) {
                allIllustrationsChapter[idx].translationStateFlow.value shouldBe TranslationStatus.NoText
            }
            allIllustrationsChapter[7].translationStateFlow.value shouldBe TranslationStatus.Idle
            allIllustrationsChapter[8].translationStateFlow.value shouldBe TranslationStatus.Idle
        }

    @Test
    fun `keeps currentIndex minus 1 alive in grace window and saves meta under NonCancellable on cancellation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()
            val fakeBitmap = mockk<Bitmap>(relaxed = true) {
                every { width } returns 800
                every { height } returns 1200
            }

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true
            val block = TextBlock(
                id = 1,
                left = 20f,
                top = 20f,
                right = 100f,
                bottom = 200f,
                isVertical = true,
                originalText = "大切な台詞",
            )
            coEvery { detector.detect(any()) } returns listOf(block)
            coEvery { ocr.recognize(any(), any(), any()) } returns listOf(block)
            coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

            val page0Gate = CompletableDeferred<TranslationBatchResult>()
            var cancelRightAsSuccessReturns = false
            coEvery { translator.translatePage(any(), any()) } coAnswers {
                val ctx = secondArg<TranslationContext>()
                if (ctx.mangaTitle == "GraceTest" && !page0Gate.isCompleted) {
                    page0Gate.await()
                } else if (cancelRightAsSuccessReturns) {
                    // Simulate coroutine cancellation landing at the exact moment cloud HTTP 200 returns Success
                    currentCoroutineContext().job.cancel()
                    TranslationBatchResult.Success(
                        translations = mapOf(1 to "取消瞬间的珍贵译文"),
                        engineUsed = "deepseek-chat",
                        promptTokens = 88L,
                        completionTokens = 22L,
                    )
                } else {
                    TranslationBatchResult.Success(
                        translations = mapOf(1 to "重要台词"),
                        engineUsed = "deepseek-chat",
                    )
                }
            }

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(0)
            }
            val cache = makeCache()
            val coordinator = TranslationCoordinator(
                textDetector = detector,
                ocrEngine = ocr,
                textTranslator = translator,
                imageTypesetter = typesetter,
                cache = cache,
                preferences = preferences,
                parentScope = backgroundScope,
                dispatcher = dispatcher,
                decodeBitmap = { fakeBitmap },
                encodeBitmap = { "rendered".encodeToByteArray() },
            )

            // 1) Start Page 0 in-flight, then turn forward 1 page to Page 1 -> Page 0 (currentIndex - 1) stays alive!
            val pages = makeChapterPages(chapterId = 404L, count = 4)
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 77L, mangaTitle = "GraceTest")
            runCurrent()
            pages[0].translationStateFlow.value.shouldBeInstanceOf<TranslationStatus.Translating>()

            coordinator.onPageSelected(pages, currentIndex = 1, mangaId = 77L, mangaTitle = "GraceTest")
            runCurrent()
            // Page 0 was NOT cancelled because currentIndex - 1 is inside the 1-page grace window
            pages[0].translationStateFlow.value.shouldBeInstanceOf<TranslationStatus.Translating>()

            page0Gate.complete(
                TranslationBatchResult.Success(
                    translations = mapOf(1 to "第零页译文"),
                    engineUsed = "deepseek-chat",
                ),
            )
            advanceUntilIdle()
            pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")

            // 2) If cancellation lands right as translatePage returns Success, meta is STILL saved under NonCancellable
            cancelRightAsSuccessReturns = true
            val page3OriginalBytes = "original-image-page-3".encodeToByteArray()
            val page3Hash = page3OriginalBytes.toByteString().sha256().hex()
            val configFp = preferences.configFingerprint(mangaTitle = "CancelSave", mangaId = 77L)

            coordinator.onPageSelected(pages, currentIndex = 3, mangaId = 77L, mangaTitle = "CancelSave")
            advanceUntilIdle()

            // UI job exited cleanly via cancellation without installing rendered image, YET meta cache is persisted!
            pages[3].translationStateFlow.value shouldBe TranslationStatus.Idle
            val savedMeta = cache.getMeta(imageHash = page3Hash, configFingerprint = configFp, mangaId = 77L)
            savedMeta shouldNotBe null
            savedMeta!!.blocks.single().translatedText shouldBe "取消瞬间的珍贵译文"
            preferences.getStats().promptTokens shouldBe 88L
            preferences.getStats().completionTokens shouldBe 22L
        }

    @Test
    fun `auto-skips Chinese pages filters Chinese credit blocks allows manual retranslate and handles all-blank LLM`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()
            val fakeBitmap = mockk<Bitmap>(relaxed = true) {
                every { width } returns 800
                every { height } returns 1200
            }

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true
            coEvery { typesetter.render(any(), any(), any(), any()) } returns fakeBitmap

            val chinesePageBlocks = listOf(
                TextBlock(1, 20f, 20f, 90f, 220f, isVertical = true, originalText = "你们现在打算去哪里啊？"),
                TextBlock(2, 120f, 20f, 190f, 220f, isVertical = true, originalText = "我觉得这样已经没有问题了！"),
            )
            val mixedCreditAndJpBlocks = listOf(
                TextBlock(1, 20f, 20f, 80f, 220f, isVertical = true, originalText = "本汉化仅供学习交流禁止转载"),
                TextBlock(2, 120f, 20f, 190f, 220f, isVertical = true, originalText = "おはよう、先輩！"),
            )
            val shortJpKanjiBlock = listOf(
                TextBlock(1, 20f, 20f, 90f, 160f, isVertical = true, originalText = "生徒会長"),
            )

            var activeOcrOutput = chinesePageBlocks
            var returnAllBlankFromCloud = false
            val sentToTranslator = mutableListOf<List<TextBlock>>()

            coEvery { detector.detect(any()) } answers { activeOcrOutput.map { it.copy(originalText = "") } }
            coEvery { ocr.recognize(any(), any(), any()) } answers { activeOcrOutput }
            coEvery { translator.translatePage(capture(sentToTranslator), any()) } answers {
                val inputBlocks = firstArg<List<TextBlock>>()
                val translations = if (returnAllBlankFromCloud) {
                    inputBlocks.associate { it.id to "" }
                } else {
                    inputBlocks.associate { it.id to "译:${it.originalText}" }
                }
                TranslationBatchResult.Success(
                    translations = translations,
                    engineUsed = "deepseek-chat",
                )
            }

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(0)
            }
            val cache = makeCache()
            val coordinator = TranslationCoordinator(
                textDetector = detector,
                ocrEngine = ocr,
                textTranslator = translator,
                imageTypesetter = typesetter,
                cache = cache,
                preferences = preferences,
                parentScope = backgroundScope,
                dispatcher = dispatcher,
                decodeBitmap = { fakeBitmap },
                encodeBitmap = { "rendered-zh-test".encodeToByteArray() },
            )

            val pages = makeChapterPages(chapterId = 505L, count = 3)

            // 1) Already-Chinese page -> skipped with 0 API calls, 0 typesetter calls, meta engineUsed="skip-zh"
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 88L, mangaTitle = "ZhSkip")
            advanceUntilIdle()
            pages[0].translationStateFlow.value shouldBe TranslationStatus.NoText
            pages[0].translatedStream shouldBe null
            sentToTranslator.shouldBeEmpty()
            coVerify(exactly = 0) { val _ = typesetter.render(any(), any(), any(), any()) }

            val p0Hash = "original-image-page-0".encodeToByteArray().toByteString().sha256().hex()
            val configFp = preferences.configFingerprint(mangaTitle = "ZhSkip", mangaId = 88L)
            cache.getMeta(p0Hash, configFp, mangaId = 88L)?.engineUsed shouldBe
                TranslationCoordinator.SKIP_CHINESE_ENGINE_TAG

            // Manual Retranslate (bypassCache = true) bypasses the Chinese skip guard as user escape hatch
            coordinator.retranslatePage(pages[0], mangaId = 88L, mangaTitle = "ZhSkip")
            advanceUntilIdle()
            pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            sentToTranslator.size shouldBe 1

            // 2) Mixed raw JP page with Chinese scanlation credit block -> credit filtered out before LLM
            sentToTranslator.clear()
            activeOcrOutput = mixedCreditAndJpBlocks
            coordinator.onPageSelected(pages, currentIndex = 1, mangaId = 88L, mangaTitle = "ZhSkip")
            advanceUntilIdle()
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            sentToTranslator.single().map { it.originalText } shouldBe listOf("おはよう、先輩！")

            // 3) Cloud LLM returning all "" blank translations -> NoText without painting over original artwork
            sentToTranslator.clear()
            activeOcrOutput = shortJpKanjiBlock
            returnAllBlankFromCloud = true
            val renderCallsBeforeP2 = 2
            coordinator.onPageSelected(pages, currentIndex = 2, mangaId = 88L, mangaTitle = "ZhSkip")
            advanceUntilIdle()
            sentToTranslator.single().map { it.originalText } shouldBe listOf("生徒会長")
            pages[2].translationStateFlow.value shouldBe TranslationStatus.NoText
            pages[2].translatedStream shouldBe null
            coVerify(exactly = renderCallsBeforeP2) { val _ = typesetter.render(any(), any(), any(), any()) }
        }

    @Test
    fun `speculatively prefetches next page OCR during cloud wait while keeping dialogue context sequential`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true
            coEvery { detector.warmUp() } returns Unit
            coEvery { ocr.warmUp() } returns Unit
            coEvery { detector.closeSessions() } returns Unit
            coEvery { ocr.closeSessions() } returns Unit

            val visionBitmaps = ArrayList<Bitmap>()
            fun makePageBitmap(bytes: ByteArray): Bitmap {
                val pageIdx = bytes.decodeToString().substringAfterLast('-').toInt()
                return mockk<Bitmap>(relaxed = true) {
                    every { width } returns if (pageIdx == 2) 4000 else 900
                    every { height } returns if (pageIdx == 2) 3500 else 1300
                }.also { visionBitmaps.add(it) }
            }

            var ocrCalls = 0
            coEvery { detector.detect(any()) } returns listOf(
                TextBlock(1, 20f, 20f, 100f, 220f, isVertical = true, originalText = ""),
            )
            coEvery { ocr.recognize(any(), any(), any()) } answers {
                ocrCalls++
                val text = if (ocrCalls == 1) "一ページ目の台詞" else "二ページ目の台詞"
                listOf(TextBlock(1, 20f, 20f, 100f, 220f, isVertical = true, originalText = text))
            }
            coEvery { typesetter.render(any(), any(), any(), any()) } answers { firstArg() }

            val page0CloudGate = CompletableDeferred<TranslationBatchResult>()
            val capturedContexts = ArrayList<TranslationContext>()
            var cloudCalls = 0
            coEvery { translator.translatePage(any(), capture(capturedContexts)) } coAnswers {
                cloudCalls++
                if (cloudCalls == 1) {
                    page0CloudGate.await()
                } else {
                    TranslationBatchResult.Success(
                        translations = mapOf(1 to "第二页的台词"),
                        engineUsed = "deepseek-chat",
                    )
                }
            }

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(1)
                debugLogEnabled.set(true)
            }
            val logger = TranslationDebugLogger(
                preferences = preferences,
                parentScope = backgroundScope,
                isDebugBuild = true,
                ioDispatcher = dispatcher,
                appendLineToFile = { _, _ -> },
                locationInfoProvider = {
                    TranslationDebugLogger.LogLocationInfo(isCustom = false, path = "mem")
                },
                nowEpochMs = { 1_700_000_000_000L },
                zoneId = ZoneOffset.UTC,
            )
            val coordinator = TranslationCoordinator(
                textDetector = detector,
                ocrEngine = ocr,
                textTranslator = translator,
                imageTypesetter = typesetter,
                cache = makeCache(),
                preferences = preferences,
                parentScope = backgroundScope,
                dispatcher = dispatcher,
                decodeBitmap = ::makePageBitmap,
                encodeBitmap = { "rendered-overlap".encodeToByteArray() },
                debugLogger = logger,
                isLowRamDevice = { false },
            )

            val pages = makeChapterPages(chapterId = 606L, count = 3)
            val nextStream = requireNotNull(pages[1].stream)
            val translationCallsAtRead = mutableListOf<Int>()
            pages[1].stream = {
                translationCallsAtRead += cloudCalls
                nextStream()
            }
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 31L, mangaTitle = "Overlap")
            runCurrent()

            // On the test dispatcher the current translation must yield before the next stream opens.
            translationCallsAtRead shouldBe listOf(1)
            // While Page 0 is still waiting on Cloud API, Page 1's vision stage has ALREADY finished & recycled!
            pages[0].translationStateFlow.value.shouldBeInstanceOf<TranslationStatus.Translating>()
            cloudCalls shouldBe 1
            coVerify(exactly = 2) { val _ = detector.detect(any()) }
            coVerify(exactly = 2) { val _ = ocr.recognize(any(), any(), any()) }
            visionBitmaps.size shouldBe 2
            verify(exactly = 1) { visionBitmaps[0].recycle() }
            verify(exactly = 1) { visionBitmaps[1].recycle() }

            // Release Page 0's cloud translation -> Page 1 hits preparedOcrCache with Page 0's sequential context
            page0CloudGate.complete(
                TranslationBatchResult.Success(
                    translations = mapOf(1 to "第一页的台词"),
                    engineUsed = "deepseek-chat",
                ),
            )
            advanceUntilIdle()

            pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            // Zero redundant detect/OCR calls on Page 1
            coVerify(exactly = 2) { val _ = detector.detect(any()) }
            coVerify(exactly = 2) { val _ = ocr.recognize(any(), any(), any()) }
            capturedContexts.size shouldBe 2
            capturedContexts[1].previousPagesContext shouldContain "一ページ目の台詞 => 第一页的台词"
            logger.formatAllEntries() shouldContain "[COORD][P2] Speculative OCR prefetch hit"

            // Oversized (>12MP: 4000x3500 = 14MP) Page 2 is skipped by speculative prefetch
            val page1Gate = CompletableDeferred<TranslationBatchResult>()
            val pagesOversized = makeChapterPages(chapterId = 607L, count = 3)
            coEvery { translator.translatePage(any(), any()) } coAnswers { page1Gate.await() }
            coordinator.onPageSelected(pagesOversized, currentIndex = 1, mangaId = 31L, mangaTitle = "Oversized")
            runCurrent()
            // Only Page 1 ran detect; 14MP Page 2 was NOT speculatively OCR'd
            coVerify(exactly = 3) { val _ = detector.detect(any()) }
            page1Gate.complete(
                TranslationBatchResult.Success(translations = mapOf(1 to "完成"), engineUsed = "deepseek-chat"),
            )
            advanceUntilIdle()
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `only waits for in-flight OCR when the next page still has the same content`(imageChanged: Boolean) =
        runTest {
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val nextOcrStarted = CompletableDeferred<Unit>()
            val finishNextOcr = CompletableDeferred<Unit>()
            var ocrCalls = 0
            coEvery { ocr.recognize(any(), any(), any()) } coAnswers {
                val attempt = ++ocrCalls
                if (attempt == 2) {
                    nextOcrStarted.complete(Unit)
                    finishNextOcr.await()
                }
                secondArg<List<TextBlock>>().map { it.copy(originalText = "もうすぐ着くよ$attempt") }
            }
            val translated = mutableListOf<String>()
            coEvery { translator.translatePage(any(), any()) } coAnswers {
                translated += firstArg<List<TextBlock>>().single().originalText
                if (translated.size == 1) nextOcrStarted.await()
                TranslationBatchResult.Success(mapOf(1 to "马上就到"), "cloud")
            }

            val coordinator = makePrefetchCoordinator(ocr, translator)
            val pages = makeChapterPages(count = 2)
            var reads = 0
            pages[1].stream = {
                reads++
                val image = if (imageChanged && reads > 1) "updated" else "original"
                ByteArrayInputStream(image.encodeToByteArray())
            }
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 31L, mangaTitle = "Overlap")
            runCurrent()

            pages[0].translationStateFlow.value shouldBe TranslationStatus.Ready("cloud")
            reads shouldBe 2
            translated.size shouldBe if (imageChanged) 2 else 1
            finishNextOcr.complete(Unit)
            advanceUntilIdle()

            val expectedCalls = if (imageChanged) 3 else 2
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("cloud")
            ocrCalls shouldBe expectedCalls
            translated shouldBe listOf("もうすぐ着くよ1", "もうすぐ着くよ$expectedCalls")
        }

    @Test
    fun `jumping away and back does not reopen a cancelled read until it finishes`() = runTest {
        val ocr = mockk<OcrEngine>()
        val translator = mockk<TextTranslator>()
        val allowTranslation = CompletableDeferred<Unit>()
        coEvery { ocr.recognize(any(), any(), any()) } answers {
            secondArg<List<TextBlock>>().map { it.copy(originalText = "もうすぐ着くよ") }
        }
        coEvery { translator.translatePage(any(), any()) } coAnswers {
            allowTranslation.await()
            TranslationBatchResult.Success(mapOf(1 to "马上就到"), "cloud")
        }
        val coordinator = makePrefetchCoordinator(ocr, translator)
        val pages = makeChapterPages(count = 4)
        pages[2].status = Page.State.Queue
        val stream = requireNotNull(pages[1].stream)
        var reads = 0
        var readsBeforeRelease = 0
        var jumpState: TranslationStatus? = null
        pages[1].stream = {
            if (++reads == 1) {
                // Advance the other jobs while this non-suspending read is still open.
                allowTranslation.complete(Unit)
                runCurrent()
                coordinator.onPageSelected(pages, currentIndex = 3, mangaId = 31L, mangaTitle = "Jump")
                runCurrent()
                jumpState = pages[3].translationStateFlow.value
                coordinator.onPageSelected(pages, currentIndex = 1, mangaId = 31L, mangaTitle = "Jump")
                runCurrent()
                readsBeforeRelease = reads
            }
            stream()
        }

        coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 31L, mangaTitle = "Jump")
        advanceUntilIdle()

        jumpState shouldBe TranslationStatus.Ready("cloud")
        readsBeforeRelease shouldBe 1
        reads shouldBe 2
        pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("cloud")
        coVerify(exactly = 3) { val _ = ocr.recognize(any(), any(), any()) }
    }

    private fun TestScope.makePrefetchCoordinator(ocr: OcrEngine, translator: TextTranslator): TranslationCoordinator {
        val detector = mockk<TextDetector>()
        val typesetter = mockk<ImageTypesetter>()
        every { detector.isAvailable } returns true
        every { ocr.isAvailable } returns true
        coEvery { detector.detect(any()) } returns listOf(
            TextBlock(1, 20f, 20f, 100f, 220f, isVertical = true, originalText = ""),
        )
        coEvery { typesetter.render(any(), any(), any(), any()) } answers { firstArg() }
        return TranslationCoordinator(
            textDetector = detector,
            ocrEngine = ocr,
            textTranslator = translator,
            imageTypesetter = typesetter,
            cache = makeCache(),
            preferences = TranslationPreferences(InMemoryPreferenceStore()).apply { preloadPages.set(1) },
            parentScope = backgroundScope,
            dispatcher = StandardTestDispatcher(testScheduler),
            decodeBitmap = {
                mockk<Bitmap>(relaxed = true) {
                    every { width } returns 900
                    every { height } returns 1300
                }
            },
            encodeBitmap = { "rendered".encodeToByteArray() },
            isLowRamDevice = { false },
        )
    }

    @Test
    fun `warms up ONNX asynchronously on beginMangaSession and unloads after 120s idle unless resumed`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true
            coEvery { detector.warmUp() } returns Unit
            coEvery { ocr.warmUp() } returns Unit
            coEvery { detector.closeSessions() } returns Unit
            coEvery { ocr.closeSessions() } returns Unit

            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                debugLogEnabled.set(true)
            }
            val logger = TranslationDebugLogger(
                preferences = preferences,
                parentScope = backgroundScope,
                isDebugBuild = true,
                ioDispatcher = dispatcher,
                appendLineToFile = { _, _ -> },
                locationInfoProvider = {
                    TranslationDebugLogger.LogLocationInfo(isCustom = false, path = "mem")
                },
                nowEpochMs = { 1_700_000_000_000L },
                zoneId = ZoneOffset.UTC,
            )
            val coordinator = TranslationCoordinator(
                textDetector = detector,
                ocrEngine = ocr,
                textTranslator = mockk(relaxed = true),
                imageTypesetter = mockk(relaxed = true),
                cache = makeCache(),
                preferences = preferences,
                parentScope = backgroundScope,
                dispatcher = dispatcher,
                debugLogger = logger,
            )

            // 1) beginMangaSession triggers async warmup when models are available
            val token1 = coordinator.beginMangaSession(mangaId = 501L)
            runCurrent()
            coVerify(exactly = 1) { detector.warmUp() }
            coVerify(exactly = 1) { ocr.warmUp() }

            // 2) Ending session schedules 120s idle timer, but reopening at 90s cancels the unload
            coordinator.endMangaSession(sessionToken = token1, mangaId = 501L)
            advanceTimeBy(90_000L)
            runCurrent()
            coVerify(exactly = 0) { detector.closeSessions() }
            coVerify(exactly = 0) { ocr.closeSessions() }

            val token2 = coordinator.beginMangaSession(mangaId = 501L)
            advanceTimeBy(60_000L)
            runCurrent()
            coVerify(exactly = 0) { detector.closeSessions() }
            coVerify(exactly = 0) { ocr.closeSessions() }

            // 3) Ending session and remaining idle for full 120s unloads ONNX vision sessions
            coordinator.endMangaSession(sessionToken = token2, mangaId = 501L)
            advanceTimeBy(119_000L)
            runCurrent()
            coVerify(exactly = 0) { detector.closeSessions() }

            advanceTimeBy(1_000L)
            runCurrent()
            coVerify(exactly = 1) { detector.closeSessions() }
            coVerify(exactly = 1) { ocr.closeSessions() }
            logger.formatAllEntries() shouldContain "[COORD] Unloaded idle ONNX vision sessions"
        }

    @Test
    fun `prioritizeCurrentPage preempts grace-window page keeping completed meta and no-ops when already active`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val detector = mockk<TextDetector>()
            val ocr = mockk<OcrEngine>()
            val translator = mockk<TextTranslator>()
            val typesetter = mockk<ImageTypesetter>()

            every { detector.isAvailable } returns true
            every { ocr.isAvailable } returns true

            val block = TextBlock(
                id = 1,
                left = 20f,
                top = 20f,
                right = 120f,
                bottom = 200f,
                isVertical = true,
                originalText = "優先テスト",
            )
            val bitmapsByIdx = HashMap<Int, Bitmap>()
            fun bitmapForBytes(bytes: ByteArray): Bitmap {
                val idx = bytes.decodeToString().substringAfterLast('-').toInt()
                return bitmapsByIdx.getOrPut(idx) {
                    mockk<Bitmap>(relaxed = true) {
                        every { width } returns 800
                        every { height } returns 1200
                    }
                }
            }

            coEvery { detector.detect(any()) } returns listOf(block)
            coEvery { ocr.recognize(any(), any(), any()) } returns listOf(block)
            coEvery { typesetter.render(any(), any(), any(), any()) } answers { firstArg() }

            val p0CloudStarted = CompletableDeferred<Unit>()
            val p1CloudGate = CompletableDeferred<Unit>()
            var p0Calls = 0
            var p1Calls = 0

            coEvery { translator.translatePage(any(), any()) } coAnswers {
                // Distinguish P0 vs P1 by order: P0 enters first and suspends until cancelled
                if (p0Calls == 0) {
                    p0Calls++
                    p0CloudStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        // Simulate HTTP 200 completing right as cancellation arrives -> NonCancellable saves meta
                        TranslationBatchResult.Success(mapOf(1 to "第1页已返回"), "deepseek-chat")
                    }
                } else {
                    p1Calls++
                    p1CloudGate.await()
                    TranslationBatchResult.Success(mapOf(1 to "第2页优先完成"), "deepseek-chat")
                }
            }

            val cache = makeCache()
            val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
                preloadPages.set(1)
            }
            val coordinator = TranslationCoordinator(
                textDetector = detector,
                ocrEngine = ocr,
                textTranslator = translator,
                imageTypesetter = typesetter,
                cache = cache,
                preferences = preferences,
                parentScope = backgroundScope,
                dispatcher = dispatcher,
                decodeBitmap = ::bitmapForBytes,
                encodeBitmap = { "rendered-prio".encodeToByteArray() },
            )

            val pages = makeChapterPages(chapterId = 777L, count = 3)
            // 1) Select P0 -> P0 becomes active and awaits slow cloud call
            coordinator.onPageSelected(pages, currentIndex = 0, mangaId = 88L, mangaTitle = "PrioManga")
            runCurrent()
            p0CloudStarted.await()

            // 2) Swipe to P1 -> P0 stays alive in currentIndex-1 grace window, P1 is Queued
            coordinator.onPageSelected(pages, currentIndex = 1, mangaId = 88L, mangaTitle = "PrioManga")
            runCurrent()
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Queued

            // 3) User taps Queued pill on P1 -> preempts P0 (returning true) and starts P1 immediately!
            val preempted = coordinator.prioritizeCurrentPage(
                chapterPages = pages,
                currentIndex = 1,
                mangaId = 88L,
                mangaTitle = "PrioManga",
            )
            preempted shouldBe true
            runCurrent()

            // P0's completed HTTP 200 meta was preserved by NonCancellable while P0 status reset cleanly to Idle
            val p0Hash = pages[0].stream!!().use { it.readBytes() }.toByteString().sha256().hex()
            val cfgFp = preferences.configFingerprint("PrioManga", mangaId = 88L)
            cache.getMeta(p0Hash, cfgFp, mangaId = 88L)?.blocks?.single()?.translatedText shouldBe "第1页已返回"
            pages[0].translationStateFlow.value shouldBe TranslationStatus.Idle

            // 4) Tapping pill again while P1 is ALREADY active returns false without restarting P1
            val duplicateTap = coordinator.prioritizeCurrentPage(
                chapterPages = pages,
                currentIndex = 1,
                mangaId = 88L,
                mangaTitle = "PrioManga",
            )
            duplicateTap shouldBe false
            p1Calls shouldBe 1

            p1CloudGate.complete(Unit)
            advanceUntilIdle()
            pages[1].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
            pages[2].translationStateFlow.value shouldBe TranslationStatus.Ready("deepseek-chat")
        }
}
