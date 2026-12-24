package mihon.feature.translation.data.pretranslate

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.feature.translation.data.TranslationCache
import mihon.feature.translation.data.TranslationCoordinator.DirectPageTranslationOutcome
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.domain.model.PageTranslationMeta
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class ChapterPretranslateManagerTest {

    @TempDir
    lateinit var tempDir: File

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `enqueue auto-whitelists manga executes sequentially skips cached and failed pages and clears on finish`() =
        runTest {
            val preferences = TranslationPreferences(InMemoryPreferenceStore())
            var startWorkerCalls = 0
            var cancelWorkerCalls = 0

            val runner = object : ChapterPretranslateManager.PretranslateChapterRunner {
                override suspend fun resolveMangaTitle(mangaId: Long): String = "Test Pretranslate Manga"

                override suspend fun runChapter(
                    mangaId: Long,
                    mangaTitle: String,
                    chapterId: Long,
                    onChapterStarted: (chapterName: String, totalPages: Int) -> Unit,
                    onPageProgress: (
                        chapterName: String,
                        pageNumber: Int,
                        totalPages: Int,
                        outcome: DirectPageTranslationOutcome?,
                    ) -> Unit,
                ) {
                    val chapterName = "Chapter $chapterId"
                    onChapterStarted(chapterName, 3)
                    onPageProgress(
                        chapterName,
                        1,
                        3,
                        DirectPageTranslationOutcome.Translated("deepseek-chat", false, listOf("a => b"), true),
                    )
                    onPageProgress(
                        chapterName,
                        2,
                        3,
                        DirectPageTranslationOutcome.Failed("Single page network timeout"),
                    )
                    onPageProgress(
                        chapterName,
                        3,
                        3,
                        DirectPageTranslationOutcome.Translated("deepseek-chat", false, listOf("c => d"), false),
                    )
                }
            }

            val manager = ChapterPretranslateManager(
                preferences = preferences,
                chapterRunner = runner,
                startWorker = { startWorkerCalls++ },
                cancelWorker = { cancelWorkerCalls++ },
                parentScope = backgroundScope,
            )

            preferences.isCacheProtected(42L) shouldBe false

            val added = manager.enqueue(mangaId = 42L, chapterIds = listOf(101L, 102L, 101L))
            added shouldBe 2
            startWorkerCalls shouldBe 1
            // Manga is automatically added to cache whitelist so pre-translated pages are protected
            preferences.isCacheProtected(42L) shouldBe true
            manager.chapterStates.value[101L] shouldBe ChapterPretranslateState.Queued
            manager.chapterStates.value[102L] shouldBe ChapterPretranslateState.Queued

            val observedProgress = mutableListOf<PretranslateProgress>()
            manager.executePendingQueue { snapshot ->
                observedProgress.add(snapshot)
            }

            observedProgress.shouldNotBeEmpty()
            val lastSnapshot = observedProgress.last()
            lastSnapshot.mangaId shouldBe 42L
            lastSnapshot.mangaTitle shouldBe "Test Pretranslate Manga"
            lastSnapshot.completedChapters shouldBe 2
            lastSnapshot.totalChapters shouldBe 2
            lastSnapshot.skippedCachedPages shouldBe 2
            lastSnapshot.failedPages shouldBe 2
            lastSnapshot.translatedPages shouldBe 2

            // Progress clears to null once pending queue finishes while completed badges remain persisted
            manager.progress.value shouldBe null
            manager.chapterStates.value[101L] shouldBe ChapterPretranslateState.Completed
            manager.chapterStates.value[102L] shouldBe ChapterPretranslateState.Completed

            // Cancel clears queued items while keeping previously completed badges intact
            manager.enqueue(mangaId = 42L, chapterIds = listOf(103L)) shouldBe 1
            manager.chapterStates.value[103L] shouldBe ChapterPretranslateState.Queued
            manager.progress.value?.isRunning shouldBe true
            manager.cancel()
            cancelWorkerCalls shouldBe 1
            manager.progress.value shouldBe null
            manager.chapterStates.value[103L] shouldBe null
            manager.chapterStates.value[101L] shouldBe ChapterPretranslateState.Completed
        }

    @Test
    fun `tracks Queued to Running x-of-y to Completed transitions single-chapter cancel and cache-clear badge reset`() =
        runTest {
            val preferences = TranslationPreferences(InMemoryPreferenceStore())
            val observedChapter201States = ArrayList<ChapterPretranslateState>()

            var managerRef: ChapterPretranslateManager? = null
            val runner = object : ChapterPretranslateManager.PretranslateChapterRunner {
                override suspend fun resolveMangaTitle(mangaId: Long): String = "Badge Manga"

                override suspend fun runChapter(
                    mangaId: Long,
                    mangaTitle: String,
                    chapterId: Long,
                    onChapterStarted: (chapterName: String, totalPages: Int) -> Unit,
                    onPageProgress: (
                        chapterName: String,
                        pageNumber: Int,
                        totalPages: Int,
                        outcome: DirectPageTranslationOutcome?,
                    ) -> Unit,
                ) {
                    val chapterName = "Ch $chapterId"
                    onChapterStarted(chapterName, 2)
                    managerRef?.chapterStates?.value?.get(chapterId)?.let(observedChapter201States::add)

                    onPageProgress(
                        chapterName,
                        1,
                        2,
                        DirectPageTranslationOutcome.Translated("deepseek-chat", false, emptyList(), false),
                    )
                    managerRef?.chapterStates?.value?.get(chapterId)?.let(observedChapter201States::add)

                    onPageProgress(
                        chapterName,
                        2,
                        2,
                        DirectPageTranslationOutcome.Translated("deepseek-chat", false, emptyList(), false),
                    )
                    managerRef?.chapterStates?.value?.get(chapterId)?.let(observedChapter201States::add)
                }
            }

            val manager = ChapterPretranslateManager(
                preferences = preferences,
                chapterRunner = runner,
                startWorker = {},
                cancelWorker = {},
                parentScope = backgroundScope,
            )
            managerRef = manager

            manager.enqueue(mangaId = 77L, chapterIds = listOf(201L, 202L)) shouldBe 2
            manager.chapterStates.value[201L] shouldBe ChapterPretranslateState.Queued
            manager.chapterStates.value[202L] shouldBe ChapterPretranslateState.Queued
            observedChapter201States.add(manager.chapterStates.value.getValue(201L))

            // Single-chapter cancel drops 202L back to Idle before execution while keeping 201L Queued
            manager.cancelChapter(202L)
            manager.chapterStates.value[202L] shouldBe null
            manager.chapterStates.value[201L] shouldBe ChapterPretranslateState.Queued

            manager.executePendingQueue()
            manager.chapterStates.value[201L]?.let(observedChapter201States::add)

            observedChapter201States shouldContain ChapterPretranslateState.Queued
            observedChapter201States shouldContain ChapterPretranslateState.Running(completedPages = 0, totalPages = 2)
            observedChapter201States shouldContain ChapterPretranslateState.Running(completedPages = 1, totalPages = 2)
            observedChapter201States shouldContain ChapterPretranslateState.Running(completedPages = 2, totalPages = 2)
            observedChapter201States.last() shouldBe ChapterPretranslateState.Completed
            preferences.pretranslatedChapterEntries.get() shouldContain "77:201"

            // Also mark a second manga's chapter completed and verify TranslationCache eviction resets badges
            preferences.markChapterPretranslated(mangaId = 88L, chapterId = 301L)
            manager.chapterStates.value[301L] shouldBe ChapterPretranslateState.Completed

            val cache = TranslationCache(
                rootDir = File(tempDir, "cache"),
                indexDir = File(tempDir, "index"),
                json = json,
                scope = backgroundScope,
                formatSize = { "$it B" },
                metaTtl = 30.minutes,
                renderedTtl = 30.minutes,
                saveDelay = Duration.ZERO,
                dispatcher = StandardTestDispatcher(testScheduler),
                protectedIdsProvider = preferences::protectedMangaIdSet,
                onCacheClearedOrEvicted = { evictedIds ->
                    if (evictedIds == null) {
                        preferences.clearAllPretranslatedChapters()
                    } else {
                        preferences.clearPretranslatedChaptersForMangas(evictedIds)
                    }
                },
            )

            cache.putMeta(
                imageHash = "h77",
                configFingerprint = "cfg",
                meta = PageTranslationMeta("h77", emptyList(), "none", 1L),
                mangaId = 77L,
            )
            cache.putMeta(
                imageHash = "h88",
                configFingerprint = "cfg",
                meta = PageTranslationMeta("h88", emptyList(), "none", 1L),
                mangaId = 88L,
            )

            // Evicting manga 77L clears 201L's completed badge while preserving manga 88L's 301L badge
            cache.evictManga(77L)
            manager.chapterStates.value[201L] shouldBe null
            manager.chapterStates.value[301L] shouldBe ChapterPretranslateState.Completed

            // Clearing all cache clears remaining completed badges
            cache.clear(includeProtected = true)
            manager.chapterStates.value[301L] shouldBe null
        }
}
