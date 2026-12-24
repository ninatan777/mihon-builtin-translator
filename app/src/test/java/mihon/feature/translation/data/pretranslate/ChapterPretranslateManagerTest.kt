package mihon.feature.translation.data.pretranslate

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationCoordinator.DirectPageTranslationOutcome
import mihon.feature.translation.data.TranslationPreferences
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class ChapterPretranslateManagerTest {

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
            )

            preferences.isCacheProtected(42L) shouldBe false

            val added = manager.enqueue(mangaId = 42L, chapterIds = listOf(101L, 102L, 101L))
            added shouldBe 2
            startWorkerCalls shouldBe 1
            // Manga is automatically added to cache whitelist so pre-translated pages are protected
            preferences.isCacheProtected(42L) shouldBe true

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

            // Progress clears to null once pending queue finishes
            manager.progress.value shouldBe null

            // Cancel clears queued items and invokes worker cancellation
            manager.enqueue(mangaId = 42L, chapterIds = listOf(103L)) shouldBe 1
            manager.progress.value?.isRunning shouldBe true
            manager.cancel()
            cancelWorkerCalls shouldBe 1
            manager.progress.value shouldBe null
        }
}
