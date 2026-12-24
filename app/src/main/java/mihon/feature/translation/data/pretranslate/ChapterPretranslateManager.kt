package mihon.feature.translation.data.pretranslate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.util.system.cancelNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mihon.data.cache.ChapterCache
import mihon.feature.translation.data.TranslationCoordinator
import mihon.feature.translation.data.TranslationCoordinator.DirectPageTranslationOutcome
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Duration.Companion.seconds

/**
 * Coordinates background full-chapter pre-translation queues, per-chapter progress indicators, and
 * persisted completion badges, automatically whitelisting target manga in [TranslationPreferences] so
 * pre-translated chapters are protected from LRU / auto-clean cache eviction.
 */
@SingleIn(AppScope::class)
class ChapterPretranslateManager internal constructor(
    private val preferences: TranslationPreferences,
    private val chapterRunner: PretranslateChapterRunner,
    private val startWorker: () -> Unit,
    private val cancelWorker: () -> Unit,
    parentScope: CoroutineScope? = null,
    private val debugLogger: TranslationDebugLogger? = null,
) {

    constructor(
        context: Context,
        appScope: CoroutineScope,
        preferences: TranslationPreferences,
        coordinator: TranslationCoordinator,
        getManga: GetManga,
        getChapter: GetChapter,
        sourceManager: SourceManager,
        downloadManager: DownloadManager,
        downloadProvider: DownloadProvider,
        chapterCache: ChapterCache,
        debugLogger: TranslationDebugLogger,
    ) : this(
        preferences = preferences,
        chapterRunner = AndroidPretranslateChapterRunner(
            context = context,
            appScope = appScope,
            coordinator = coordinator,
            getManga = getManga,
            getChapter = getChapter,
            sourceManager = sourceManager,
            downloadManager = downloadManager,
            downloadProvider = downloadProvider,
            chapterCache = chapterCache,
            debugLogger = debugLogger,
        ),
        startWorker = { ChapterPretranslateWorker.start(context) },
        cancelWorker = {
            ChapterPretranslateWorker.stop(context)
            context.cancelNotification(Notifications.ID_TRANSLATION_PROGRESS)
        },
        parentScope = appScope,
        debugLogger = debugLogger,
    )

    internal data class QueuedChapterTarget(
        val mangaId: Long,
        val chapterId: Long,
    )

    internal interface PretranslateChapterRunner {
        suspend fun resolveMangaTitle(mangaId: Long): String?

        suspend fun runChapter(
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
        )
    }

    private val queueLock = Any()
    private val executionMutex = Mutex()
    private val pendingQueue = ArrayDeque<QueuedChapterTarget>()
    private val inFlightChapterStates = LinkedHashMap<Long, ChapterPretranslateState>()
    private var activeTarget: QueuedChapterTarget? = null
    private var activeExecutionJob: Job? = null
    private var activeChapterJob: Job? = null

    private var batchTotalChapters = 0
    private var batchCompletedChapters = 0
    private var batchTranslatedPages = 0
    private var batchSkippedCachedPages = 0
    private var batchFailedPages = 0

    @Volatile
    private var cancelRequested = false

    private val _progress = MutableStateFlow<PretranslateProgress?>(null)
    val progress: StateFlow<PretranslateProgress?> = _progress.asStateFlow()

    private val _chapterStates = MutableStateFlow<Map<Long, ChapterPretranslateState>>(
        computeMergedChapterStates(),
    )
    val chapterStates: StateFlow<Map<Long, ChapterPretranslateState>> = _chapterStates.asStateFlow()

    init {
        if (parentScope != null) {
            val stateObserverScope = CoroutineScope(
                SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Unconfined,
            )
            stateObserverScope.launch {
                preferences.pretranslatedChapterEntries.changes().collect {
                    synchronized(queueLock) {
                        rebuildChapterStatesLocked()
                    }
                }
            }
        }
    }

    @IgnorableReturnValue
    fun enqueue(mangaId: Long, chapterIds: List<Long>): Int {
        if (mangaId <= 0L) return 0
        val distinctIds = chapterIds.filter { it > 0L }.distinct()
        if (distinctIds.isEmpty()) return 0

        // Protect pre-translated manga from automatic cache eviction immediately
        preferences.setCacheProtected(mangaId, true)

        var addedCount = 0
        synchronized(queueLock) {
            cancelRequested = false
            val wasIdle = pendingQueue.isEmpty() && activeTarget == null
            if (wasIdle) {
                batchTotalChapters = 0
                batchCompletedChapters = 0
                batchTranslatedPages = 0
                batchSkippedCachedPages = 0
                batchFailedPages = 0
            }

            for (chapterId in distinctIds) {
                val target = QueuedChapterTarget(mangaId = mangaId, chapterId = chapterId)
                if (target != activeTarget && target !in pendingQueue) {
                    pendingQueue.addLast(target)
                    inFlightChapterStates[chapterId] = ChapterPretranslateState.Queued
                    addedCount++
                }
            }

            if (addedCount > 0) {
                batchTotalChapters += addedCount
                val current = _progress.value
                _progress.value = if (current != null && current.isRunning) {
                    current.copy(totalChapters = batchTotalChapters)
                } else {
                    PretranslateProgress(
                        mangaId = mangaId,
                        mangaTitle = current?.mangaTitle.orEmpty(),
                        currentChapterName = current?.currentChapterName.orEmpty(),
                        completedChapters = batchCompletedChapters,
                        totalChapters = batchTotalChapters,
                        currentPage = 0,
                        totalPagesInChapter = 0,
                        translatedPages = batchTranslatedPages,
                        skippedCachedPages = batchSkippedCachedPages,
                        failedPages = batchFailedPages,
                        isRunning = true,
                    )
                }
                rebuildChapterStatesLocked()
            }
        }

        if (addedCount > 0) {
            debugLogger?.info(STAGE) {
                "Enqueued $addedCount chapter(s) for pre-translation (mangaId=$mangaId, auto-whitelisted)"
            }
            startWorker()
        }
        return addedCount
    }

    fun cancelChapter(chapterId: Long) {
        if (chapterId <= 0L) return
        var cancelAllNeeded = false
        var chapterJobToCancel: Job? = null

        synchronized(queueLock) {
            if (activeTarget?.chapterId == chapterId) {
                if (pendingQueue.isEmpty()) {
                    cancelAllNeeded = true
                } else {
                    inFlightChapterStates.remove(chapterId)
                    chapterJobToCancel = activeChapterJob
                    rebuildChapterStatesLocked()
                }
            } else {
                val removed = pendingQueue.removeAll { it.chapterId == chapterId }
                if (removed) {
                    inFlightChapterStates.remove(chapterId)
                    batchTotalChapters = (batchTotalChapters - 1).coerceAtLeast(batchCompletedChapters)
                    if (pendingQueue.isEmpty() && activeTarget == null) {
                        cancelAllNeeded = true
                    } else {
                        _progress.value = _progress.value?.copy(
                            totalChapters = batchTotalChapters.coerceAtLeast(1),
                        )
                        rebuildChapterStatesLocked()
                    }
                }
            }
        }

        if (cancelAllNeeded) {
            cancel()
        } else if (chapterJobToCancel != null) {
            chapterJobToCancel?.cancel()
            debugLogger?.info(STAGE) { "Cancelled active pre-translation for chapterId=$chapterId" }
        }
    }

    fun cancel() {
        val jobToCancel: Job?
        val chapterJobToCancel: Job?
        synchronized(queueLock) {
            cancelRequested = true
            pendingQueue.clear()
            inFlightChapterStates.clear()
            activeTarget = null
            jobToCancel = activeExecutionJob
            chapterJobToCancel = activeChapterJob
            _progress.value = null
            rebuildChapterStatesLocked()
        }
        chapterJobToCancel?.cancel()
        jobToCancel?.cancel()
        cancelWorker()
        debugLogger?.info(STAGE) { "Cancelled background chapter pre-translation" }
    }

    suspend fun executePendingQueue(
        onProgressUpdated: suspend (PretranslateProgress) -> Unit = {},
    ) {
        executionMutex.withLock {
            val currentJob = currentCoroutineContext()[Job]
            synchronized(queueLock) {
                activeExecutionJob = currentJob
            }
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val next = synchronized(queueLock) {
                        if (cancelRequested || pendingQueue.isEmpty()) {
                            activeTarget = null
                            null
                        } else {
                            pendingQueue.removeFirst().also { target ->
                                activeTarget = target
                                inFlightChapterStates[target.chapterId] = ChapterPretranslateState.Running(
                                    completedPages = 0,
                                    totalPages = 0,
                                )
                                rebuildChapterStatesLocked()
                            }
                        }
                    } ?: break

                    val mangaTitle = chapterRunner.resolveMangaTitle(next.mangaId).orEmpty()
                    preferences.setCacheProtected(next.mangaId, true)

                    var stopRemainingQueue = false
                    var chapterCancelledIndividually = false
                    var chapterTotalPages = 0
                    var chapterNonFailedPages = 0

                    try {
                        coroutineScope {
                            val stepJob = launch {
                                chapterRunner.runChapter(
                                    mangaId = next.mangaId,
                                    mangaTitle = mangaTitle,
                                    chapterId = next.chapterId,
                                    onChapterStarted = { chapterName, totalPages ->
                                        chapterTotalPages = totalPages
                                        val snapshot = synchronized(queueLock) {
                                            inFlightChapterStates[next.chapterId] = ChapterPretranslateState.Running(
                                                completedPages = 0,
                                                totalPages = totalPages,
                                            )
                                            rebuildChapterStatesLocked()
                                            buildSnapshotLocked(
                                                mangaId = next.mangaId,
                                                mangaTitle = mangaTitle,
                                                chapterName = chapterName,
                                                currentPage = 0,
                                                totalPages = totalPages,
                                            )?.also { _progress.value = it }
                                        }
                                        snapshot?.let(::emitProgressNonSuspending)
                                    },
                                    onPageProgress = { chapterName, pageNumber, totalPages, outcome ->
                                        chapterTotalPages = totalPages
                                        synchronized(queueLock) {
                                            when (outcome) {
                                                is DirectPageTranslationOutcome.Translated -> {
                                                    chapterNonFailedPages++
                                                    if (outcome.fromCache) {
                                                        batchSkippedCachedPages++
                                                    } else {
                                                        batchTranslatedPages++
                                                    }
                                                }
                                                is DirectPageTranslationOutcome.NoText -> {
                                                    chapterNonFailedPages++
                                                    if (outcome.fromCache) {
                                                        batchSkippedCachedPages++
                                                    }
                                                }
                                                is DirectPageTranslationOutcome.Failed -> {
                                                    batchFailedPages++
                                                    debugLogger?.warn(STAGE, pageNumber = pageNumber) {
                                                        "Skipped failed page in '$chapterName': ${outcome.message}"
                                                    }
                                                }
                                                is DirectPageTranslationOutcome.Unavailable -> {
                                                    stopRemainingQueue = true
                                                    debugLogger?.warn(STAGE) {
                                                        "Stopping pre-translation: ${outcome.reason}"
                                                    }
                                                }
                                                null -> Unit
                                            }
                                            inFlightChapterStates[next.chapterId] = ChapterPretranslateState.Running(
                                                completedPages = pageNumber.coerceIn(0, totalPages.coerceAtLeast(0)),
                                                totalPages = totalPages,
                                            )
                                            rebuildChapterStatesLocked()
                                            buildSnapshotLocked(
                                                mangaId = next.mangaId,
                                                mangaTitle = mangaTitle,
                                                chapterName = chapterName,
                                                currentPage = pageNumber,
                                                totalPages = totalPages,
                                            )?.let { _progress.value = it }
                                        }
                                    },
                                )
                            }
                            synchronized(queueLock) {
                                activeChapterJob = stepJob
                            }
                            try {
                                stepJob.join()
                                if (stepJob.isCancelled) {
                                    currentCoroutineContext().ensureActive()
                                    chapterCancelledIndividually = true
                                }
                            } finally {
                                synchronized(queueLock) {
                                    if (activeChapterJob === stepJob) {
                                        activeChapterJob = null
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        chapterCancelledIndividually = true
                    } catch (e: Exception) {
                        debugLogger?.error(STAGE) {
                            "Chapter pre-translation error (chapterId=${next.chapterId}): ${e.message}"
                        }
                    }

                    val currentSnapshot = _progress.value
                    if (currentSnapshot != null) {
                        onProgressUpdated(currentSnapshot)
                    }

                    if (stopRemainingQueue) {
                        synchronized(queueLock) {
                            pendingQueue.clear()
                            inFlightChapterStates.clear()
                            activeTarget = null
                            rebuildChapterStatesLocked()
                        }
                        break
                    }

                    val markCompleted = !cancelRequested &&
                        !chapterCancelledIndividually &&
                        (chapterTotalPages == 0 || chapterNonFailedPages > 0)
                    if (markCompleted) {
                        preferences.markChapterPretranslated(next.mangaId, next.chapterId)
                    }

                    val afterChapter = synchronized(queueLock) {
                        inFlightChapterStates.remove(next.chapterId)
                        rebuildChapterStatesLocked()
                        if (!cancelRequested) {
                            if (!chapterCancelledIndividually) {
                                batchCompletedChapters++
                            }
                            buildSnapshotLocked(
                                mangaId = next.mangaId,
                                mangaTitle = mangaTitle,
                                chapterName = _progress.value?.currentChapterName.orEmpty(),
                                currentPage = _progress.value?.totalPagesInChapter ?: 0,
                                totalPages = _progress.value?.totalPagesInChapter ?: 0,
                            )?.also { _progress.value = it }
                        } else {
                            null
                        }
                    }
                    if (afterChapter != null) {
                        onProgressUpdated(afterChapter)
                    }
                }
            } finally {
                synchronized(queueLock) {
                    if (activeExecutionJob === currentJob) {
                        activeExecutionJob = null
                    }
                    if (pendingQueue.isEmpty()) {
                        activeTarget = null
                        inFlightChapterStates.clear()
                        _progress.value = null
                        rebuildChapterStatesLocked()
                    }
                }
            }
        }
    }

    internal fun onWorkerStopped() {
        synchronized(queueLock) {
            if (pendingQueue.isEmpty() && activeExecutionJob == null) {
                activeTarget = null
                inFlightChapterStates.clear()
                _progress.value = null
                rebuildChapterStatesLocked()
            }
        }
    }

    internal fun refreshPersistedStates() {
        synchronized(queueLock) {
            rebuildChapterStatesLocked()
        }
    }

    private fun rebuildChapterStatesLocked() {
        _chapterStates.value = computeMergedChapterStates()
    }

    private fun computeMergedChapterStates(): Map<Long, ChapterPretranslateState> {
        val persistedCompleted = preferences.parsePretranslatedChapterIds()
        if (persistedCompleted.isEmpty() && inFlightChapterStates.isEmpty()) {
            return emptyMap()
        }
        val merged = LinkedHashMap<Long, ChapterPretranslateState>(
            persistedCompleted.size + inFlightChapterStates.size,
        )
        for (completedId in persistedCompleted) {
            merged[completedId] = ChapterPretranslateState.Completed
        }
        for ((chapterId, activeState) in inFlightChapterStates) {
            merged[chapterId] = activeState
        }
        return merged
    }

    private fun emitProgressNonSuspending(snapshot: PretranslateProgress) {
        _progress.value = snapshot
    }

    private fun buildSnapshotLocked(
        mangaId: Long,
        mangaTitle: String,
        chapterName: String,
        currentPage: Int,
        totalPages: Int,
    ): PretranslateProgress? {
        if (cancelRequested) return null
        return PretranslateProgress(
            mangaId = mangaId,
            mangaTitle = mangaTitle,
            currentChapterName = chapterName,
            completedChapters = batchCompletedChapters,
            totalChapters = batchTotalChapters.coerceAtLeast(1),
            currentPage = currentPage,
            totalPagesInChapter = totalPages,
            translatedPages = batchTranslatedPages,
            skippedCachedPages = batchSkippedCachedPages,
            failedPages = batchFailedPages,
            isRunning = true,
        )
    }

    private class AndroidPretranslateChapterRunner(
        private val context: Context,
        private val appScope: CoroutineScope,
        private val coordinator: TranslationCoordinator,
        private val getManga: GetManga,
        private val getChapter: GetChapter,
        private val sourceManager: SourceManager,
        private val downloadManager: DownloadManager,
        private val downloadProvider: DownloadProvider,
        private val chapterCache: ChapterCache,
        private val debugLogger: TranslationDebugLogger,
    ) : PretranslateChapterRunner {

        override suspend fun resolveMangaTitle(mangaId: Long): String? {
            return getManga.await(mangaId)?.title
        }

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
        ) = withContext(Dispatchers.IO) {
            val manga = getManga.await(mangaId) ?: return@withContext
            val dbChapter = getChapter.await(chapterId) ?: return@withContext
            val source = sourceManager.getOrStub(manga.source)

            val readerChapter = ReaderChapter(dbChapter)
            readerChapter.ref()
            try {
                val loader = ChapterLoader(
                    context = context,
                    downloadManager = downloadManager,
                    downloadProvider = downloadProvider,
                    chapterCache = chapterCache,
                    appScope = appScope,
                    canLoadAhead = { false },
                    isBeingRead = { true },
                    manga = manga,
                    source = source,
                )
                loader.loadChapter(readerChapter)
                val pages = readerChapter.pages.orEmpty()
                val pageLoader = readerChapter.pageLoader
                onChapterStarted(dbChapter.name, pages.size)

                debugLogger.info(STAGE) {
                    "Pre-translating chapter '${dbChapter.name}' (${pages.size} pages, manga='${manga.title}')"
                }

                val recentDialogues = ArrayDeque<List<String>>(2)

                for ((index, page) in pages.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val pageNumber = index + 1
                    onPageProgress(dbChapter.name, index, pages.size, null)

                    if (page.status != Page.State.Ready || page.stream == null) {
                        pageLoader?.loadPage(page)
                        val loadedState = withTimeoutOrNull(PAGE_LOAD_TIMEOUT) {
                            page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                        }
                        if (loadedState != Page.State.Ready || page.stream == null) {
                            val errorMsg = (loadedState as? Page.State.Error)?.error?.message
                                ?: "Page image load timed out"
                            onPageProgress(
                                dbChapter.name,
                                pageNumber,
                                pages.size,
                                DirectPageTranslationOutcome.Failed(errorMsg),
                            )
                            continue
                        }
                    }

                    val priorContext = recentDialogues.flatten()
                    val outcome = try {
                        coordinator.translatePageDirect(
                            page = page,
                            mangaId = manga.id,
                            mangaTitle = manga.title,
                            priorContext = priorContext,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DirectPageTranslationOutcome.Failed(e.message ?: "Unexpected page translation error")
                    }

                    if (outcome is DirectPageTranslationOutcome.Translated && outcome.dialogueLines.isNotEmpty()) {
                        if (recentDialogues.size >= 2) {
                            recentDialogues.removeFirst()
                        }
                        recentDialogues.addLast(outcome.dialogueLines)
                    }

                    onPageProgress(dbChapter.name, pageNumber, pages.size, outcome)
                    if (outcome is DirectPageTranslationOutcome.Unavailable) {
                        break
                    }
                }
            } finally {
                readerChapter.unref()
            }
        }
    }

    companion object {
        private const val STAGE = "PRETRANSLATE"
        private val PAGE_LOAD_TIMEOUT = 60.seconds
    }
}
