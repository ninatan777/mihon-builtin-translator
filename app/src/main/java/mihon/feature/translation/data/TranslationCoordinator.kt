package mihon.feature.translation.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.translator.FallbackTranslator
import mihon.feature.translation.data.vision.ChineseContentDetector
import mihon.feature.translation.data.vision.SfxTextClassifier
import mihon.feature.translation.domain.engine.ImageTypesetter
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.PageTranslationMeta
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationCacheAutoCleanPolicy
import mihon.feature.translation.domain.model.TranslationEngineMode
import mihon.feature.translation.domain.model.TranslationFailure
import mihon.feature.translation.domain.model.TranslationStatus
import okio.ByteString.Companion.toByteString
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

@SingleIn(AppScope::class)
class TranslationCoordinator(
    private val textDetector: TextDetector,
    private val ocrEngine: OcrEngine,
    private val textTranslator: TextTranslator,
    private val imageTypesetter: ImageTypesetter,
    private val cache: TranslationCache,
    private val preferences: TranslationPreferences,
    parentScope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decodeBitmap: (ByteArray) -> Bitmap? = ::defaultDecodeBitmap,
    private val encodeBitmap: (Bitmap) -> ByteArray = ::defaultEncodeBitmap,
    private val clock: () -> Long = System::currentTimeMillis,
    private val debugLogger: TranslationDebugLogger? = null,
    private val isLowRamDevice: () -> Boolean = ::defaultIsLowRam,
    private val idleVisionUnloadDelayMs: Long = DEFAULT_IDLE_VISION_UNLOAD_MS,
    private val maxSpeculativeImagePixels: Long = MAX_SPECULATIVE_IMAGE_PIXELS,
) {

    private val coordinatorScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + dispatcher)

    private val sessionLock = Any()
    private var nextSessionToken: Long = 1L

    @Volatile
    private var activeSessionToken: Long = 0L

    @Volatile
    private var activeMangaId: Long? = null

    private var activeChapterSnapshot: ActiveChapterSnapshot? = null
    private var idleVisionUnloadJob: Job? = null
    private val activeDirectTranslations = AtomicInteger(0)

    private val queueMutex = Mutex()
    private val pendingQueue = LinkedHashMap<PageKey, QueuedRequest>()
    private var activeKey: PageKey? = null
    private var activeRequestToken: Long = 0L
    private var activeJob: Job? = null
    private var workerJob: Job? = null
    private var inFlightSpeculativeOcr: InFlightSpeculativeOcr? = null

    private val preparedOcrLock = Any()
    private val preparedOcrCache = object : LinkedHashMap<PreparedOcrKey, PreparedOcrEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<PreparedOcrKey, PreparedOcrEntry>?,
        ): Boolean = size > MAX_PREPARED_OCR_ENTRIES
    }

    private val chapterDialogueHistory = ConcurrentHashMap<PageKey, List<String>>()

    sealed interface DirectPageTranslationOutcome {
        data class Translated(
            val engineUsed: String,
            val isLocalFallback: Boolean,
            val dialogueLines: List<String>,
            val fromCache: Boolean,
        ) : DirectPageTranslationOutcome

        data class NoText(val fromCache: Boolean) : DirectPageTranslationOutcome

        data class Unavailable(val reason: String) : DirectPageTranslationOutcome

        data class Failed(val message: String) : DirectPageTranslationOutcome
    }

    private data class PageKey(
        val mangaId: Long,
        val chapterId: Long,
        val pageIndex: Int,
    )

    private data class QueuedRequest(
        val key: PageKey,
        val page: ReaderPage,
        val mangaId: Long?,
        val mangaTitle: String?,
        val sessionToken: Long,
        val priority: Int,
        val bypassCache: Boolean,
        val forceLocal: Boolean,
        val isExtendedLookahead: Boolean = false,
    )

    private data class ActiveChapterSnapshot(
        val sessionToken: Long,
        val chapterPages: List<ReaderPage>,
        val currentIndex: Int,
        val mangaId: Long?,
        val mangaTitle: String?,
    )

    private data class LookaheadPlan(
        val targetRequests: List<QueuedRequest>,
        val windowKeys: Set<PageKey>,
        val baseEndIndex: Int,
    )

    private data class PreparedOcrKey(
        val imageHash: String,
        val configFingerprint: String,
    )

    private enum class EmptyVisionReason {
        NONE,
        DETECTOR_ZERO_BLOCKS,
        OCR_ALL_BLANK,
        POST_OCR_FILTERED,
        ALREADY_CHINESE,
    }

    private data class PreparedOcrEntry(
        val recognizedBlocks: List<TextBlock>,
        val emptyReason: EmptyVisionReason = EmptyVisionReason.NONE,
    ) {
        val emptyMetaEngineTag: String
            get() = if (emptyReason == EmptyVisionReason.ALREADY_CHINESE) SKIP_CHINESE_ENGINE_TAG else "none"
    }

    private data class InFlightSpeculativeOcr(
        val sessionToken: Long,
        val pageKey: PageKey,
        val cacheKey: Deferred<PreparedOcrKey?>,
        val job: Job,
    )

    @IgnorableReturnValue
    fun beginMangaSession(mangaId: Long): Long {
        val previousMangaId: Long?
        val newToken: Long
        synchronized(sessionLock) {
            idleVisionUnloadJob?.cancel()
            idleVisionUnloadJob = null
            previousMangaId = activeMangaId
            newToken = nextSessionToken++
            activeSessionToken = newToken
            activeMangaId = mangaId
            activeChapterSnapshot = null
            chapterDialogueHistory.clear()
        }
        clearPreparedOcrCache()
        debugLogger?.info(STAGE) {
            "Began manga session token=$newToken mangaId=$mangaId (prevMangaId=${previousMangaId ?: UNKNOWN_MANGA_ID})"
        }
        coordinatorScope.launch {
            purgeStaleQueueLocked(validToken = newToken)
            if (isTranslationPotentiallyEnabled(mangaId) && textDetector.isAvailable && ocrEngine.isAvailable) {
                launch {
                    try {
                        textDetector.warmUp()
                        ocrEngine.warmUp()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        debugLogger?.warn(STAGE) { "ONNX async warmup failed: ${e.message}" }
                    }
                }
            }
            if (
                mangaId > 0L &&
                preferences.cacheAutoCleanPolicy.get() == TranslationCacheAutoCleanPolicy.ON_SWITCH_MANGA_CLEAN_OTHERS
            ) {
                val evicted = cache.evictNonProtectedExcept(
                    keepMangaId = mangaId,
                    protectedIds = preferences.protectedMangaIdSet(),
                )
                if (evicted > 0) {
                    debugLogger?.info(STAGE) {
                        "Auto-cleaned other manga caches on switch to mangaId=$mangaId evicted=$evicted"
                    }
                }
            }
        }
        return newToken
    }

    fun endMangaSession(sessionToken: Long, mangaId: Long) {
        val wasActiveSession: Boolean
        val reopenedSameManga: Boolean
        val newTokenAfterEnd: Long
        synchronized(sessionLock) {
            wasActiveSession = sessionToken > 0L && sessionToken == activeSessionToken
            if (wasActiveSession) {
                newTokenAfterEnd = nextSessionToken++
                activeSessionToken = newTokenAfterEnd
                activeMangaId = null
                activeChapterSnapshot = null
                chapterDialogueHistory.clear()
            } else {
                newTokenAfterEnd = activeSessionToken
            }
            reopenedSameManga = !wasActiveSession && activeMangaId == mangaId
        }
        if (wasActiveSession) {
            clearPreparedOcrCache()
            scheduleIdleVisionUnloadIfInactive()
        }
        debugLogger?.info(STAGE) {
            "Ended manga session token=$sessionToken mangaId=$mangaId wasActive=$wasActiveSession"
        }
        coordinatorScope.launch {
            if (wasActiveSession) {
                purgeStaleQueueLocked(validToken = newTokenAfterEnd)
            }
            val autoCleanPolicy = preferences.cacheAutoCleanPolicy.get()
            if (
                !reopenedSameManga &&
                mangaId > 0L &&
                autoCleanPolicy == TranslationCacheAutoCleanPolicy.ON_READER_EXIT_CURRENT_MANGA &&
                !preferences.isCacheProtected(mangaId)
            ) {
                val evicted = cache.evictManga(mangaId)
                if (evicted > 0) {
                    debugLogger?.info(STAGE) {
                        "Auto-cleaned current manga cache on reader exit mangaId=$mangaId evicted=$evicted"
                    }
                }
            }
        }
    }

    fun cancelActiveWorkForSession(sessionToken: Long) {
        val isCurrent = synchronized(sessionLock) {
            if (sessionToken > 0L && sessionToken == activeSessionToken) {
                activeChapterSnapshot = null
                chapterDialogueHistory.clear()
                true
            } else {
                false
            }
        }
        if (!isCurrent) return
        clearPreparedOcrCache()
        debugLogger?.debug(STAGE) { "Cancelling active work for session token=$sessionToken" }
        coordinatorScope.launch {
            queueMutex.withLock {
                if (activeSessionToken != sessionToken) return@withLock
                for (request in pendingQueue.values) {
                    resetIfInFlight(request.page)
                }
                pendingQueue.clear()
                cancelSpeculativePrefetchLocked()
                activeJob?.cancel()
                activeJob = null
                activeKey = null
                activeRequestToken = 0L
            }
        }
    }

    fun onPageSelected(
        chapterPages: List<ReaderPage>,
        currentIndex: Int,
        mangaId: Long?,
        mangaTitle: String?,
    ) {
        if (chapterPages.isEmpty() || currentIndex !in chapterPages.indices) return
        val sessionToken = ensureSessionForManga(mangaId)
        val snapshot = ActiveChapterSnapshot(
            sessionToken = sessionToken,
            chapterPages = chapterPages,
            currentIndex = currentIndex,
            mangaId = mangaId,
            mangaTitle = mangaTitle,
        )
        synchronized(sessionLock) {
            if (activeSessionToken == sessionToken) {
                activeChapterSnapshot = snapshot
            }
        }

        coordinatorScope.launch {
            var scheduledPageNumber = currentIndex + 1
            var scheduledBaseEnd = currentIndex
            var scheduledQueuedCount = 0
            var applied = false
            queueMutex.withLock {
                if (!isSessionActive(sessionToken)) return@withLock
                val latestSnapshot = synchronized(sessionLock) {
                    activeChapterSnapshot?.takeIf { it.sessionToken == sessionToken }
                } ?: snapshot
                val plan = buildDynamicLookaheadPlan(latestSnapshot)
                applyLookaheadPlanLocked(
                    sessionToken = sessionToken,
                    plan = plan,
                    forceReenqueueFreshPages = false,
                    cancelActiveOutsideWindow = true,
                )
                ensureWorkerLocked()
                scheduledPageNumber = latestSnapshot.currentIndex + 1
                scheduledBaseEnd = plan.baseEndIndex
                scheduledQueuedCount = plan.targetRequests.size
                applied = true
            }
            if (applied) {
                debugLogger?.debug(STAGE, pageNumber = scheduledPageNumber) {
                    "Schedule window base=$scheduledPageNumber..${scheduledBaseEnd + 1} " +
                        "queued=$scheduledQueuedCount " +
                        "mangaId=${mangaId ?: UNKNOWN_MANGA_ID} token=$sessionToken"
                }
            }
        }
    }

    suspend fun prioritizeCurrentPage(
        chapterPages: List<ReaderPage>,
        currentIndex: Int,
        mangaId: Long? = null,
        mangaTitle: String? = null,
    ): Boolean {
        if (chapterPages.isEmpty() || currentIndex !in chapterPages.indices) return false

        val sessionToken = ensureSessionForManga(mangaId)
        val snapshot = ActiveChapterSnapshot(
            sessionToken = sessionToken,
            chapterPages = chapterPages,
            currentIndex = currentIndex,
            mangaId = mangaId,
            mangaTitle = mangaTitle,
        )
        synchronized(sessionLock) {
            if (activeSessionToken == sessionToken) {
                activeChapterSnapshot = snapshot
            }
        }

        val currentTargetPage = chapterPages[currentIndex].translationTarget
        val currentKey = pageKeyOf(currentTargetPage, mangaId)
        var preempted = false
        var preemptedActive = false
        var preemptedSpeculative = false

        queueMutex.withLock {
            if (!isSessionActive(sessionToken)) return false
            if (
                activeKey == currentKey &&
                activeRequestToken == sessionToken &&
                activeJob?.isCancelled == false
            ) {
                return false
            }

            if (
                activeKey != null &&
                (activeKey != currentKey || activeRequestToken != sessionToken) &&
                activeJob?.isCancelled == false
            ) {
                activeJob?.cancel()
                preempted = true
                preemptedActive = true
            }

            val speculative = inFlightSpeculativeOcr
            if (
                speculative != null &&
                !speculative.job.isCompleted &&
                (speculative.pageKey != currentKey || speculative.sessionToken != sessionToken)
            ) {
                cancelSpeculativePrefetchLocked()
                preempted = true
                preemptedSpeculative = true
            }

            if (
                pendingQueue.entries.any { (k, req) ->
                    k != currentKey &&
                        (req.sessionToken != sessionToken || k.pageIndex < currentIndex || req.priority <= 0)
                }
            ) {
                preempted = true
            }

            val plan = buildDynamicLookaheadPlan(
                snapshot = snapshot,
                includePreviousPageGrace = false,
            )
            applyLookaheadPlanLocked(
                sessionToken = sessionToken,
                plan = plan,
                forceReenqueueFreshPages = false,
                cancelActiveOutsideWindow = true,
            )
            pendingQueue[currentKey]?.let { existing ->
                pendingQueue[currentKey] = existing.copy(priority = -1)
            }
            ensureWorkerLocked()
        }

        if (preempted) {
            debugLogger?.info(STAGE, pageNumber = currentTargetPage.number) {
                "Prioritized current page (preemptedActive=$preemptedActive, " +
                    "preemptedSpeculative=$preemptedSpeculative, token=$sessionToken)"
            }
        }
        return preempted
    }

    fun retranslatePage(
        page: ReaderPage,
        mangaId: Long? = null,
        mangaTitle: String? = null,
        forceLocal: Boolean = false,
    ) {
        val sessionToken = ensureSessionForManga(mangaId)
        val targetPage = page.translationTarget
        val key = pageKeyOf(targetPage, mangaId)
        debugLogger?.info(STAGE, pageNumber = targetPage.number) {
            "Retranslate requested forceLocal=$forceLocal mangaId=${mangaId ?: UNKNOWN_MANGA_ID} token=$sessionToken"
        }
        coordinatorScope.launch {
            queueMutex.withLock {
                if (!isSessionActive(sessionToken)) return@withLock
                if (activeKey == key) {
                    activeJob?.cancel()
                }
                pendingQueue[key] = QueuedRequest(
                    key = key,
                    page = targetPage,
                    mangaId = mangaId,
                    mangaTitle = mangaTitle,
                    sessionToken = sessionToken,
                    priority = -1,
                    bypassCache = true,
                    forceLocal = forceLocal,
                )
                targetPage.showOriginalOverride = false
                targetPage.translationStateFlow.value = TranslationStatus.Queued
                ensureWorkerLocked()
            }
        }
    }

    fun refreshRenderedPages(
        chapterPages: List<ReaderPage>,
        currentIndex: Int,
        mangaId: Long?,
        mangaTitle: String?,
    ) {
        if (chapterPages.isEmpty() || currentIndex !in chapterPages.indices) return
        val sessionToken = ensureSessionForManga(mangaId)
        val snapshot = ActiveChapterSnapshot(
            sessionToken = sessionToken,
            chapterPages = chapterPages,
            currentIndex = currentIndex,
            mangaId = mangaId,
            mangaTitle = mangaTitle,
        )
        synchronized(sessionLock) {
            if (activeSessionToken == sessionToken) {
                activeChapterSnapshot = snapshot
            }
        }
        coordinatorScope.launch {
            queueMutex.withLock {
                if (!isSessionActive(sessionToken)) return@withLock
                val plan = buildDynamicLookaheadPlan(snapshot)
                applyLookaheadPlanLocked(
                    sessionToken = sessionToken,
                    plan = plan,
                    forceReenqueueFreshPages = true,
                    cancelActiveOutsideWindow = false,
                )
                ensureWorkerLocked()
            }
        }
    }

    fun toggleShowOriginal(page: ReaderPage): Boolean {
        val target = page.translationTarget
        val newValue = !target.showOriginalOverride
        target.showOriginalOverride = newValue
        target.bumpTranslationRevision()
        debugLogger?.debug(STAGE, pageNumber = target.number) {
            "Toggled showOriginal=$newValue"
        }
        return newValue
    }

    fun cancelAll() {
        val bumpedToken = synchronized(sessionLock) {
            val token = nextSessionToken++
            activeSessionToken = token
            activeChapterSnapshot = null
            chapterDialogueHistory.clear()
            token
        }
        clearPreparedOcrCache()
        debugLogger?.debug(STAGE) { "Cancelling all queued/active translation jobs (newToken=$bumpedToken)" }
        coordinatorScope.launch {
            purgeStaleQueueLocked(validToken = bumpedToken)
        }
    }

    /**
     * Runs the full detect -> OCR -> classify -> translate -> render -> cache pipeline directly on [page]
     * without mutating the interactive reader session queue, sharing [TranslationCache] seamlessly with the reader.
     */
    suspend fun translatePageDirect(
        page: ReaderPage,
        mangaId: Long,
        mangaTitle: String?,
        priorContext: List<String> = emptyList(),
    ): DirectPageTranslationOutcome = withContext(dispatcher) {
        activeDirectTranslations.incrementAndGet()
        cancelIdleVisionUnload()
        try {
            withLogPage(page.number) {
                translatePageDirectInternal(
                    page = page,
                    mangaId = mangaId,
                    mangaTitle = mangaTitle,
                    priorContext = priorContext,
                )
            }
        } finally {
            if (activeDirectTranslations.decrementAndGet() == 0) {
                scheduleIdleVisionUnloadIfInactive()
            }
        }
    }

    private suspend fun translatePageDirectInternal(
        page: ReaderPage,
        mangaId: Long,
        mangaTitle: String?,
        priorContext: List<String>,
    ): DirectPageTranslationOutcome {
        currentCoroutineContext().ensureActive()
        val streamFn = page.stream
            ?: return DirectPageTranslationOutcome.Failed("Page image stream unavailable")
        val originalBytes = try {
            streamFn().use { it.readBytes() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return DirectPageTranslationOutcome.Failed(
                e.message ?: "Failed reading page image bytes",
            )
        }
        if (originalBytes.isEmpty()) {
            return DirectPageTranslationOutcome.Failed("Empty page image bytes")
        }

        val imageHash = originalBytes.toByteString().sha256().hex()
        val fontScale = preferences.fontScale.get()
        val sfxMode = preferences.sfxMode.get()
        val configFingerprint = preferences.configFingerprint(
            mangaTitle = mangaTitle,
            mangaId = mangaId,
            forceLocal = false,
        )
        val renderFingerprint = preferences.renderFingerprint(
            scale = fontScale,
            currentSfxMode = sfxMode,
        )

        val cachedRendered = cache.getRenderedFile(
            imageHash = imageHash,
            configFingerprint = configFingerprint,
            renderFingerprint = renderFingerprint,
            mangaId = mangaId,
        )
        if (cachedRendered != null && cachedRendered.exists()) {
            val cachedMeta = cache.getMeta(imageHash, configFingerprint, mangaId = mangaId)
            val lines = cachedMeta?.let { extractDialogueHistoryLines(it.blocks) }.orEmpty()
            debugLogger?.info(STAGE, pageNumber = page.number) {
                "Pretranslate rendered cache hit hash=${imageHash.take(10)}"
            }
            return DirectPageTranslationOutcome.Translated(
                engineUsed = cachedMeta?.engineUsed ?: "Cached",
                isLocalFallback = cachedMeta?.isLocalFallback ?: false,
                dialogueLines = lines,
                fromCache = true,
            )
        }

        val cachedMeta = cache.getMeta(imageHash, configFingerprint, mangaId = mangaId)
        if (cachedMeta != null) {
            val lines = extractDialogueHistoryLines(cachedMeta.blocks)
            if (!hasRenderableBlocks(cachedMeta.blocks, sfxMode)) {
                return DirectPageTranslationOutcome.NoText(fromCache = true)
            }
            val originalBitmap = decodeBitmap(originalBytes)
                ?: return DirectPageTranslationOutcome.Failed("Failed to decode page bitmap")
            renderAndCacheDirect(
                originalBitmap = originalBitmap,
                blocks = cachedMeta.blocks,
                fontScale = fontScale,
                sfxMode = sfxMode,
                imageHash = imageHash,
                configFingerprint = configFingerprint,
                renderFingerprint = renderFingerprint,
                mangaId = mangaId,
            )
            return DirectPageTranslationOutcome.Translated(
                engineUsed = cachedMeta.engineUsed,
                isLocalFallback = cachedMeta.isLocalFallback,
                dialogueLines = lines,
                fromCache = false,
            )
        }

        if (!textDetector.isAvailable || !ocrEngine.isAvailable) {
            return DirectPageTranslationOutcome.Unavailable(OCR_MODELS_PENDING_REASON)
        }

        val visionEntry = runVisionForBlocks(
            originalBytes = originalBytes,
            sfxMode = sfxMode,
            bypassChineseSkip = false,
            pageNumber = page.number,
        ) ?: return DirectPageTranslationOutcome.Failed("Failed to decode page bitmap")

        if (visionEntry.recognizedBlocks.isEmpty()) {
            cacheEmptyNoTextMeta(
                imageHash = imageHash,
                configFingerprint = configFingerprint,
                mangaId = mangaId,
                engineUsed = visionEntry.emptyMetaEngineTag,
            )
            return DirectPageTranslationOutcome.NoText(fromCache = false)
        }
        val recognizedBlocks = visionEntry.recognizedBlocks

        currentCoroutineContext().ensureActive()
        val context = preferences.buildContext(
            mangaTitle = mangaTitle,
            mangaId = mangaId,
            previousPagesContext = priorContext,
        )
        return when (val batchResult = textTranslator.translatePage(recognizedBlocks, context)) {
            is TranslationBatchResult.Failure -> {
                when (val error = batchResult.error) {
                    is TranslationFailure.LocalModelUnavailable ->
                        DirectPageTranslationOutcome.Unavailable(error.message)
                    else -> DirectPageTranslationOutcome.Failed(error.message)
                }
            }
            is TranslationBatchResult.Success -> {
                val translatedBlocks = batchResult.applyTo(recognizedBlocks)
                val hasRenderable = hasRenderableBlocks(translatedBlocks, sfxMode)
                val meta = PageTranslationMeta(
                    imageHash = imageHash,
                    blocks = if (!hasRenderable) emptyList() else translatedBlocks,
                    engineUsed = batchResult.engineUsed,
                    translatedAtEpochMs = clock(),
                    isLocalFallback = batchResult.isLocalFallback,
                )
                withContext(NonCancellable) {
                    cache.putMeta(imageHash, configFingerprint, meta, mangaId = mangaId)
                    preferences.recordTranslationUsage(
                        isLocalFallback = batchResult.isLocalFallback,
                        promptTokens = batchResult.promptTokens,
                        completionTokens = batchResult.completionTokens,
                    )
                }
                currentCoroutineContext().ensureActive()
                if (!hasRenderable) {
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Translator returned all blank translations -> NoText (untouched original)"
                    }
                    return DirectPageTranslationOutcome.NoText(fromCache = false)
                }
                val renderBitmap = decodeBitmap(originalBytes)
                    ?: return DirectPageTranslationOutcome.Failed("Failed to decode page bitmap")
                renderAndCacheDirect(
                    originalBitmap = renderBitmap,
                    blocks = translatedBlocks,
                    fontScale = fontScale,
                    sfxMode = sfxMode,
                    imageHash = imageHash,
                    configFingerprint = configFingerprint,
                    renderFingerprint = renderFingerprint,
                    mangaId = mangaId,
                )
                DirectPageTranslationOutcome.Translated(
                    engineUsed = batchResult.engineUsed,
                    isLocalFallback = batchResult.isLocalFallback,
                    dialogueLines = extractDialogueHistoryLines(translatedBlocks),
                    fromCache = false,
                )
            }
        }
    }

    private fun ensureSessionForManga(mangaId: Long?): Long {
        var switchedFromOtherManga = false
        val resolvedToken: Long
        synchronized(sessionLock) {
            idleVisionUnloadJob?.cancel()
            idleVisionUnloadJob = null
            if (mangaId != null && mangaId > 0L && activeMangaId != mangaId) {
                switchedFromOtherManga = activeMangaId != null
                resolvedToken = nextSessionToken++
                activeSessionToken = resolvedToken
                activeMangaId = mangaId
                activeChapterSnapshot = null
                chapterDialogueHistory.clear()
            } else {
                if (activeSessionToken == 0L) {
                    activeSessionToken = nextSessionToken++
                    if (mangaId != null && mangaId > 0L) {
                        activeMangaId = mangaId
                    }
                }
                resolvedToken = activeSessionToken
            }
        }
        if (switchedFromOtherManga && mangaId != null) {
            clearPreparedOcrCache()
            debugLogger?.info(STAGE) {
                "Detected manga switch in coordinator -> newSessionToken=$resolvedToken mangaId=$mangaId"
            }
            coordinatorScope.launch {
                purgeStaleQueueLocked(validToken = resolvedToken)
                if (
                    preferences.cacheAutoCleanPolicy.get() ==
                    TranslationCacheAutoCleanPolicy.ON_SWITCH_MANGA_CLEAN_OTHERS
                ) {
                    val _ = cache.evictNonProtectedExcept(
                        keepMangaId = mangaId,
                        protectedIds = preferences.protectedMangaIdSet(),
                    )
                }
            }
        }
        return resolvedToken
    }

    private fun isSessionActive(sessionToken: Long): Boolean {
        return synchronized(sessionLock) {
            sessionToken > 0L && sessionToken == activeSessionToken
        }
    }

    private suspend fun purgeStaleQueueLocked(validToken: Long) {
        queueMutex.withLock {
            if (!isSessionActive(validToken)) return@withLock
            val staleKeys = pendingQueue.entries
                .filter { (_, req) -> req.sessionToken != validToken }
                .map { it.key }
            for (key in staleKeys) {
                val removed = pendingQueue.remove(key)
                resetIfInFlight(removed?.page)
            }
            val speculative = inFlightSpeculativeOcr
            if (speculative != null && speculative.sessionToken != validToken) {
                cancelSpeculativePrefetchLocked()
            }
            if (activeJob != null && activeRequestToken != validToken) {
                activeJob?.cancel()
                activeJob = null
                activeKey = null
                activeRequestToken = 0L
            }
        }
    }

    private fun buildDynamicLookaheadPlan(
        snapshot: ActiveChapterSnapshot,
        includePreviousPageGrace: Boolean = true,
    ): LookaheadPlan {
        val chapterPages = snapshot.chapterPages
        val currentIndex = snapshot.currentIndex
        val preloadCount = preferences.preloadPages.get().coerceIn(
            TranslationPreferences.MIN_PRELOAD_PAGES,
            TranslationPreferences.MAX_PRELOAD_PAGES,
        )
        val baseEndIndex = min(chapterPages.lastIndex, currentIndex + preloadCount)
        val targetRequests = ArrayList<QueuedRequest>(preloadCount + 1)
        val windowKeys = HashSet<PageKey>(preloadCount + MAX_NOTEXT_PRELOAD_EXTENSION + 2)

        // Retain 1-page backward grace window so back-and-forth page-turn jitter never aborts an in-flight request.
        if (includePreviousPageGrace && currentIndex > 0) {
            val graceTargetPage = chapterPages[currentIndex - 1].translationTarget
            windowKeys.add(pageKeyOf(graceTargetPage, snapshot.mangaId))
        }

        val currentTargetPage = chapterPages[currentIndex].translationTarget
        val currentKey = pageKeyOf(currentTargetPage, snapshot.mangaId)
        windowKeys.add(currentKey)
        targetRequests.add(
            QueuedRequest(
                key = currentKey,
                page = currentTargetPage,
                mangaId = snapshot.mangaId,
                mangaTitle = snapshot.mangaTitle,
                sessionToken = snapshot.sessionToken,
                priority = 0,
                bypassCache = false,
                forceLocal = false,
                isExtendedLookahead = false,
            ),
        )

        var nonNoTextLookaheadCount = 0
        for (idx in (currentIndex + 1)..baseEndIndex) {
            val targetPage = chapterPages[idx].translationTarget
            val key = pageKeyOf(targetPage, snapshot.mangaId)
            windowKeys.add(key)
            targetRequests.add(
                QueuedRequest(
                    key = key,
                    page = targetPage,
                    mangaId = snapshot.mangaId,
                    mangaTitle = snapshot.mangaTitle,
                    sessionToken = snapshot.sessionToken,
                    priority = idx - currentIndex,
                    bypassCache = false,
                    forceLocal = false,
                    isExtendedLookahead = false,
                ),
            )
            if (targetPage.translationStateFlow.value !is TranslationStatus.NoText) {
                nonNoTextLookaheadCount++
            }
        }

        if (preloadCount > 0 && nonNoTextLookaheadCount < preloadCount) {
            val maxExtendedIndex = min(
                chapterPages.lastIndex,
                currentIndex + preloadCount + MAX_NOTEXT_PRELOAD_EXTENSION,
            )
            for (idx in (baseEndIndex + 1)..maxExtendedIndex) {
                if (nonNoTextLookaheadCount >= preloadCount) break
                val targetPage = chapterPages[idx].translationTarget
                val key = pageKeyOf(targetPage, snapshot.mangaId)
                if (targetPage.translationStateFlow.value is TranslationStatus.NoText) {
                    windowKeys.add(key)
                    continue
                }
                val isImageAlreadyLoaded = targetPage.status == Page.State.Ready && targetPage.stream != null
                if (!isImageAlreadyLoaded) {
                    continue
                }
                windowKeys.add(key)
                targetRequests.add(
                    QueuedRequest(
                        key = key,
                        page = targetPage,
                        mangaId = snapshot.mangaId,
                        mangaTitle = snapshot.mangaTitle,
                        sessionToken = snapshot.sessionToken,
                        priority = idx - currentIndex,
                        bypassCache = false,
                        forceLocal = false,
                        isExtendedLookahead = true,
                    ),
                )
                nonNoTextLookaheadCount++
            }
        }

        return LookaheadPlan(
            targetRequests = targetRequests,
            windowKeys = windowKeys,
            baseEndIndex = baseEndIndex,
        )
    }

    private fun applyLookaheadPlanLocked(
        sessionToken: Long,
        plan: LookaheadPlan,
        forceReenqueueFreshPages: Boolean,
        cancelActiveOutsideWindow: Boolean,
    ) {
        val targetKeys = plan.targetRequests.mapTo(HashSet(plan.targetRequests.size)) { it.key }
        val staleKeys = pendingQueue.entries
            .filter { (k, req) -> k !in plan.windowKeys || req.sessionToken != sessionToken }
            .map { it.key }
        for (staleKey in staleKeys) {
            val removed = pendingQueue.remove(staleKey)
            resetIfInFlight(removed?.page)
        }

        // Demote any unstarted grace-window entry (currentIndex - 1) so currentIndex & forward preload run first.
        for ((key, existingReq) in pendingQueue.entries.toList()) {
            if (key !in targetKeys && existingReq.priority < GRACE_WINDOW_PRIORITY) {
                pendingQueue[key] = existingReq.copy(priority = GRACE_WINDOW_PRIORITY)
            }
        }

        if (
            cancelActiveOutsideWindow &&
            activeKey != null &&
            (activeKey !in plan.windowKeys || activeRequestToken != sessionToken)
        ) {
            activeJob?.cancel()
        }
        val speculative = inFlightSpeculativeOcr
        if (
            cancelActiveOutsideWindow &&
            speculative != null &&
            (speculative.pageKey !in plan.windowKeys || speculative.sessionToken != sessionToken)
        ) {
            cancelSpeculativePrefetchLocked()
        }

        for (request in plan.targetRequests) {
            if (
                activeKey == request.key &&
                activeRequestToken == sessionToken &&
                activeJob?.isCancelled == false
            ) {
                continue
            }
            val currentStatus = request.page.translationStateFlow.value
            if (
                !forceReenqueueFreshPages &&
                !request.bypassCache &&
                (
                    currentStatus is TranslationStatus.Ready ||
                        currentStatus is TranslationStatus.NoText
                    ) &&
                isCurrentRenderStillFresh(request.page)
            ) {
                continue
            }
            val wasAlreadyPending = request.key in pendingQueue
            pendingQueue[request.key] = request
            if (
                currentStatus is TranslationStatus.Idle ||
                currentStatus is TranslationStatus.Unavailable
            ) {
                request.page.translationStateFlow.value = TranslationStatus.Queued
            }
            if (request.isExtendedLookahead && !wasAlreadyPending) {
                debugLogger?.info(STAGE, pageNumber = request.page.number) {
                    "Extended preload past NoText -> queued P${request.page.number}"
                }
            }
        }
    }

    private suspend fun markPageNoTextAndExtendPreload(
        page: ReaderPage,
        sessionToken: Long,
        bumpRevision: Boolean = false,
    ) {
        if (!isSessionActive(sessionToken)) {
            resetIfInFlight(page)
            return
        }
        page.translatedStream = null
        page.translationStateFlow.value = TranslationStatus.NoText
        if (bumpRevision) {
            page.bumpTranslationRevision()
        }

        val snapshot = synchronized(sessionLock) {
            activeChapterSnapshot?.takeIf { it.sessionToken == sessionToken }
        } ?: return

        queueMutex.withLock {
            if (!isSessionActive(sessionToken)) return@withLock
            val latestSnapshot = synchronized(sessionLock) {
                activeChapterSnapshot?.takeIf { it.sessionToken == sessionToken }
            } ?: snapshot
            val plan = buildDynamicLookaheadPlan(latestSnapshot)
            applyLookaheadPlanLocked(
                sessionToken = sessionToken,
                plan = plan,
                forceReenqueueFreshPages = false,
                cancelActiveOutsideWindow = false,
            )
            ensureWorkerLocked()
        }
    }

    private fun isCurrentRenderStillFresh(page: ReaderPage): Boolean {
        val status = page.translationStateFlow.value
        return status is TranslationStatus.NoText ||
            (status is TranslationStatus.Ready && page.translatedStream != null)
    }

    private fun resetIfInFlight(page: ReaderPage?) {
        if (page == null) return
        when (page.translationStateFlow.value) {
            is TranslationStatus.Queued,
            is TranslationStatus.Detecting,
            is TranslationStatus.Translating,
            is TranslationStatus.Rendering,
            -> page.translationStateFlow.value = TranslationStatus.Idle
            else -> Unit
        }
    }

    private fun dequeueNextValidRequestLocked(): QueuedRequest? {
        while (true) {
            val best = pendingQueue.values.minByOrNull { it.priority } ?: return null
            pendingQueue.remove(best.key)
            if (!isSessionActive(best.sessionToken)) {
                resetIfInFlight(best.page)
                continue
            }
            activeKey = best.key
            activeRequestToken = best.sessionToken
            return best
        }
    }

    private fun ensureWorkerLocked() {
        if (workerJob?.isActive == true) return
        workerJob = coordinatorScope.launch {
            while (true) {
                val next: QueuedRequest
                val job: Job
                queueMutex.withLock {
                    next = dequeueNextValidRequestLocked() ?: run {
                        workerJob = null
                        return@launch
                    }
                    // A page jump must see both the selected page and its cancellable job.
                    job = launch(start = CoroutineStart.LAZY) { processQueuedRequest(next) }
                    activeJob = job
                }
                job.join()
                queueMutex.withLock {
                    if (job.isCancelled && pendingQueue[next.key]?.page !== next.page) {
                        resetIfInFlight(next.page)
                    }
                    if (activeJob === job) {
                        activeJob = null
                        activeKey = null
                        activeRequestToken = 0L
                    }
                }
            }
        }
    }

    private suspend fun processQueuedRequest(next: QueuedRequest) {
        try {
            withLogPage(next.page.number) {
                processRequest(next)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Unexpected translation pipeline error" }
            debugLogger?.error(STAGE, pageNumber = next.page.number) {
                "Pipeline exception: ${e.javaClass.simpleName} ${e.message}"
            }
            if (isSessionActive(next.sessionToken)) {
                next.page.translationStateFlow.value = TranslationStatus.Error(
                    message = e.message ?: "Translation failed",
                )
            }
        }
    }

    private suspend fun processRequest(request: QueuedRequest) = withContext(dispatcher) {
        val page = request.page
        if (!isSessionActive(request.sessionToken)) {
            resetIfInFlight(page)
            return@withContext
        }
        val pageState = page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
        val prefetch = queueMutex.withLock {
            inFlightSpeculativeOcr?.takeIf { it.sessionToken == request.sessionToken && it.pageKey == request.key }
        }
        // Serialize reads of the same stream, but let the fresh read overlap speculative OCR.
        val prefetchedKey = if (pageState == Page.State.Ready) prefetch?.cacheKey?.await() else null
        if (!isSessionActive(request.sessionToken)) {
            resetIfInFlight(page)
            return@withContext
        }
        if (pageState is Page.State.Error) {
            page.translationStateFlow.value = TranslationStatus.Idle
            return@withContext
        }

        val originalStreamFn = page.stream ?: run {
            page.translationStateFlow.value = TranslationStatus.Idle
            return@withContext
        }
        val originalBytes = originalStreamFn().use { it.readBytes() }
        if (originalBytes.isEmpty()) {
            page.translationStateFlow.value = TranslationStatus.Idle
            return@withContext
        }

        val imageHash = originalBytes.toByteString().sha256().hex()
        val fontScale = preferences.fontScale.get()
        val sfxMode = preferences.sfxMode.get()
        val configFingerprint = preferences.configFingerprint(
            mangaTitle = request.mangaTitle,
            mangaId = request.mangaId,
            forceLocal = request.forceLocal,
        )
        val renderFingerprint = preferences.renderFingerprint(
            scale = fontScale,
            currentSfxMode = sfxMode,
        )

        if (!request.bypassCache) {
            val cachedRendered = cache.getRenderedFile(
                imageHash = imageHash,
                configFingerprint = configFingerprint,
                renderFingerprint = renderFingerprint,
                mangaId = request.mangaId,
            )
            if (cachedRendered != null && cachedRendered.exists()) {
                val cachedMeta = cache.getMeta(imageHash, configFingerprint, mangaId = request.mangaId)
                if (!isSessionActive(request.sessionToken)) {
                    resetIfInFlight(page)
                    return@withContext
                }
                cachedMeta?.let { recordDialogueHistory(request.key, request.sessionToken, it.blocks) }
                debugLogger?.info(STAGE, pageNumber = page.number) {
                    "Rendered cache hit hash=${imageHash.take(10)} engine=${cachedMeta?.engineUsed ?: "Cached"}"
                }
                installRenderedFile(
                    page = page,
                    sessionToken = request.sessionToken,
                    file = cachedRendered,
                    engineUsed = cachedMeta?.engineUsed ?: "Cached",
                    isLocalFallback = cachedMeta?.isLocalFallback ?: false,
                )
                return@withContext
            }

            val cachedMeta = cache.getMeta(imageHash, configFingerprint, mangaId = request.mangaId)
            if (cachedMeta != null) {
                if (!isSessionActive(request.sessionToken)) {
                    resetIfInFlight(page)
                    return@withContext
                }
                recordDialogueHistory(request.key, request.sessionToken, cachedMeta.blocks)
                val renderableCount = countRenderableBlocks(cachedMeta.blocks, sfxMode)
                if (renderableCount == 0) {
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Meta cache hit with 0 renderable blocks -> NoText"
                    }
                    markPageNoTextAndExtendPreload(
                        page = page,
                        sessionToken = request.sessionToken,
                        bumpRevision = true,
                    )
                    return@withContext
                }

                debugLogger?.info(STAGE, pageNumber = page.number) {
                    "Meta cache hit -> re-typesetting $renderableCount blocks (render=$renderFingerprint)"
                }
                page.translationStateFlow.value = TranslationStatus.Rendering
                val originalBitmap = decodeBitmap(originalBytes) ?: run {
                    page.translationStateFlow.value = TranslationStatus.Error("Failed to decode page bitmap")
                    return@withContext
                }
                val renderedFile = renderAndCache(
                    originalBitmap = originalBitmap,
                    blocks = cachedMeta.blocks,
                    fontScale = fontScale,
                    sfxMode = sfxMode,
                    imageHash = imageHash,
                    configFingerprint = configFingerprint,
                    renderFingerprint = renderFingerprint,
                    mangaId = request.mangaId,
                    sessionToken = request.sessionToken,
                ) ?: run {
                    resetIfInFlight(page)
                    return@withContext
                }
                installRenderedFile(
                    page = page,
                    sessionToken = request.sessionToken,
                    file = renderedFile,
                    engineUsed = cachedMeta.engineUsed,
                    isLocalFallback = cachedMeta.isLocalFallback,
                )
                return@withContext
            }
        }

        if (!textDetector.isAvailable || !ocrEngine.isAvailable) {
            debugLogger?.info(STAGE, pageNumber = page.number) {
                "Vision engines unavailable (detector=${textDetector.isAvailable}, ocr=${ocrEngine.isAvailable})"
            }
            page.translationStateFlow.value = TranslationStatus.Unavailable(
                reason = OCR_MODELS_PENDING_REASON,
                kind = TranslationStatus.UnavailableReason.OCR_MODELS_PENDING,
            )
            return@withContext
        }

        val preparedKey = PreparedOcrKey(imageHash = imageHash, configFingerprint = configFingerprint)
        if (prefetch != null && !prefetch.job.isCompleted) {
            if (request.bypassCache || prefetchedKey != preparedKey) {
                prefetch.job.cancel()
            } else {
                page.translationStateFlow.value = TranslationStatus.Detecting()
                prefetch.job.join()
            }
        }
        val removedPrefetch = takePreparedOcrEntry(preparedKey)
        val prefetchedEntry = if (request.bypassCache) null else removedPrefetch

        val visionEntry: PreparedOcrEntry
        if (prefetchedEntry != null) {
            debugLogger?.info(STAGE, pageNumber = page.number) {
                "Speculative OCR prefetch hit (blocks=${prefetchedEntry.recognizedBlocks.size})"
            }
            visionEntry = prefetchedEntry
        } else {
            debugLogger?.debug(STAGE, pageNumber = page.number) { "Detecting text (hash=${imageHash.take(10)})" }
            page.translationStateFlow.value = TranslationStatus.Detecting()
            val freshVision = runVisionForBlocks(
                originalBytes = originalBytes,
                sfxMode = sfxMode,
                bypassChineseSkip = request.bypassCache,
                pageNumber = page.number,
                onOcrProgress = { progress ->
                    if (isSessionActive(request.sessionToken)) {
                        page.translationStateFlow.value = TranslationStatus.Detecting(progress = progress)
                    }
                },
            )
            if (freshVision == null) {
                page.translationStateFlow.value = TranslationStatus.Error("Failed to decode page bitmap")
                return@withContext
            }
            visionEntry = freshVision
        }

        if (!isSessionActive(request.sessionToken)) {
            resetIfInFlight(page)
            return@withContext
        }
        if (visionEntry.recognizedBlocks.isEmpty()) {
            when (visionEntry.emptyReason) {
                EmptyVisionReason.DETECTOR_ZERO_BLOCKS ->
                    debugLogger?.info(STAGE, pageNumber = page.number) { "Detector returned 0 blocks -> NoText" }
                EmptyVisionReason.OCR_ALL_BLANK ->
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "OCR returned 0 non-blank blocks -> NoText"
                    }
                EmptyVisionReason.POST_OCR_FILTERED ->
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "0 translatable blocks remain after post-OCR filters (sfxMode=$sfxMode) -> NoText"
                    }
                EmptyVisionReason.ALREADY_CHINESE,
                EmptyVisionReason.NONE,
                -> Unit
            }
            cacheEmptyNoTextMeta(
                imageHash = imageHash,
                configFingerprint = configFingerprint,
                mangaId = request.mangaId,
                engineUsed = visionEntry.emptyMetaEngineTag,
            )
            markPageNoTextAndExtendPreload(page = page, sessionToken = request.sessionToken)
            return@withContext
        }
        val recognizedBlocks = visionEntry.recognizedBlocks

        val effectiveMode = if (request.forceLocal) {
            TranslationEngineMode.LOCAL_ONLY
        } else {
            preferences.engineMode.get()
        }
        val isLocalRequest = effectiveMode == TranslationEngineMode.LOCAL_ONLY
        val activeLabel = if (isLocalRequest) {
            LOCAL_ENGINE_LABEL
        } else {
            preferences.cloudModel.get().trim().ifEmpty { TranslationPreferences.DEFAULT_CLOUD_MODEL }
        }
        page.translationStateFlow.value = TranslationStatus.Translating(
            engineLabel = activeLabel,
            isLocalFallback = isLocalRequest,
        )

        val priorContext = collectPreviousPagesContext(request.key, request.sessionToken)
        val context = preferences.buildContext(
            mangaTitle = request.mangaTitle,
            mangaId = request.mangaId,
            previousPagesContext = priorContext,
        )

        if (!isLocalRequest) {
            launchSpeculativeVisionPrefetchIfEligible(sessionToken = request.sessionToken)
        }

        val batchResult = if (request.forceLocal && textTranslator is FallbackTranslator) {
            textTranslator.translatePage(
                blocks = recognizedBlocks,
                context = context,
                modeOverride = TranslationEngineMode.LOCAL_ONLY,
            )
        } else {
            textTranslator.translatePage(
                blocks = recognizedBlocks,
                context = context,
            )
        }

        when (batchResult) {
            is TranslationBatchResult.Failure -> {
                currentCoroutineContext().ensureActive()
                if (!isSessionActive(request.sessionToken)) {
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Discarded stale session translation failure token=${request.sessionToken} " +
                            "mangaId=${request.mangaId ?: UNKNOWN_MANGA_ID}"
                    }
                    resetIfInFlight(page)
                    return@withContext
                }
                debugLogger?.warn(STAGE, pageNumber = page.number) {
                    "Translation failed: ${batchResult.error.javaClass.simpleName} (${batchResult.error.message})"
                }
                when (val error = batchResult.error) {
                    is TranslationFailure.LocalModelUnavailable -> {
                        page.translationStateFlow.value = TranslationStatus.Unavailable(
                            reason = error.message,
                            kind = TranslationStatus.UnavailableReason.LOCAL_MODEL_PENDING,
                        )
                    }
                    is TranslationFailure.ContentFiltered -> {
                        page.translationStateFlow.value = TranslationStatus.Error(
                            message = error.message,
                            isContentFiltered = true,
                            failure = error,
                        )
                    }
                    else -> {
                        page.translationStateFlow.value = TranslationStatus.Error(
                            message = error.message,
                            isContentFiltered = false,
                            failure = error,
                        )
                    }
                }
            }
            is TranslationBatchResult.Success -> {
                val translatedBlocks = batchResult.applyTo(recognizedBlocks)
                val hasRenderable = hasRenderableBlocks(translatedBlocks, sfxMode)
                val meta = PageTranslationMeta(
                    imageHash = imageHash,
                    blocks = if (!hasRenderable) emptyList() else translatedBlocks,
                    engineUsed = batchResult.engineUsed,
                    translatedAtEpochMs = clock(),
                    isLocalFallback = batchResult.isLocalFallback,
                )
                val allowMetaPersist = isSessionActive(request.sessionToken) ||
                    preferences.cacheAutoCleanPolicy.get() ==
                    TranslationCacheAutoCleanPolicy.SIZE_LIMIT_ONLY ||
                    (request.mangaId != null && preferences.isCacheProtected(request.mangaId))
                if (allowMetaPersist) {
                    withContext(NonCancellable) {
                        cache.putMeta(imageHash, configFingerprint, meta, mangaId = request.mangaId)
                        preferences.recordTranslationUsage(
                            isLocalFallback = batchResult.isLocalFallback,
                            promptTokens = batchResult.promptTokens,
                            completionTokens = batchResult.completionTokens,
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!isSessionActive(request.sessionToken)) {
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Discarded stale session translation result token=${request.sessionToken} " +
                            "mangaId=${request.mangaId ?: UNKNOWN_MANGA_ID}"
                    }
                    resetIfInFlight(page)
                    return@withContext
                }
                if (!hasRenderable) {
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Translator returned all blank translations -> NoText (untouched original)"
                    }
                    markPageNoTextAndExtendPreload(
                        page = page,
                        sessionToken = request.sessionToken,
                        bumpRevision = true,
                    )
                    return@withContext
                }
                recordDialogueHistory(request.key, request.sessionToken, translatedBlocks)

                page.translationStateFlow.value = TranslationStatus.Rendering
                val renderBitmap = decodeBitmap(originalBytes) ?: run {
                    page.translationStateFlow.value = TranslationStatus.Error("Failed to decode page bitmap")
                    return@withContext
                }
                val renderedFile = renderAndCache(
                    originalBitmap = renderBitmap,
                    blocks = translatedBlocks,
                    fontScale = fontScale,
                    sfxMode = sfxMode,
                    imageHash = imageHash,
                    configFingerprint = configFingerprint,
                    renderFingerprint = renderFingerprint,
                    mangaId = request.mangaId,
                    sessionToken = request.sessionToken,
                ) ?: run {
                    resetIfInFlight(page)
                    return@withContext
                }
                installRenderedFile(
                    page = page,
                    sessionToken = request.sessionToken,
                    file = renderedFile,
                    engineUsed = batchResult.engineUsed,
                    isLocalFallback = batchResult.isLocalFallback,
                )
                debugLogger?.info(STAGE, pageNumber = page.number) {
                    "Page ready engine=${batchResult.engineUsed} local=${batchResult.isLocalFallback} " +
                        "blocks=${translatedBlocks.size} token=${request.sessionToken}"
                }
            }
        }
    }

    private suspend fun runVisionForBlocks(
        originalBytes: ByteArray,
        sfxMode: SfxTranslationMode,
        bypassChineseSkip: Boolean,
        pageNumber: Int,
        maxPixels: Long = Long.MAX_VALUE,
        onOcrProgress: ((Float) -> Unit)? = null,
    ): PreparedOcrEntry? {
        if (maxPixels < Long.MAX_VALUE) {
            val probedPixels = probeEncodedImagePixels(originalBytes)
            if (probedPixels > maxPixels) return null
        }
        val bitmap = decodeBitmap(originalBytes) ?: return null
        try {
            if (maxPixels < Long.MAX_VALUE) {
                val decodedPixels = bitmap.width.toLong() * bitmap.height.toLong()
                if (decodedPixels > maxPixels) return null
            }
            currentCoroutineContext().ensureActive()
            val detectedBlocks = textDetector.detect(bitmap)
            if (detectedBlocks.isEmpty()) {
                return PreparedOcrEntry(
                    recognizedBlocks = emptyList(),
                    emptyReason = EmptyVisionReason.DETECTOR_ZERO_BLOCKS,
                )
            }

            currentCoroutineContext().ensureActive()
            val rawRecognizedBlocks = ocrEngine.recognize(
                bitmap = bitmap,
                blocks = detectedBlocks,
                onProgress = onOcrProgress,
            ).filter { it.originalText.isNotBlank() }
            if (rawRecognizedBlocks.isEmpty()) {
                return PreparedOcrEntry(
                    recognizedBlocks = emptyList(),
                    emptyReason = EmptyVisionReason.OCR_ALL_BLANK,
                )
            }

            val sfxFilteredBlocks = filterTranslatableBlocksAfterOcr(
                rawRecognizedBlocks = rawRecognizedBlocks,
                pageWidth = bitmap.width,
                pageHeight = bitmap.height,
                sfxMode = sfxMode,
                pageNumber = pageNumber,
            )
            if (sfxFilteredBlocks.isEmpty()) {
                return PreparedOcrEntry(
                    recognizedBlocks = emptyList(),
                    emptyReason = EmptyVisionReason.POST_OCR_FILTERED,
                )
            }

            val recognizedBlocks = filterAlreadyChineseContent(
                blocks = sfxFilteredBlocks,
                bypassChineseSkip = bypassChineseSkip,
                pageNumber = pageNumber,
            )
            if (recognizedBlocks.isEmpty()) {
                return PreparedOcrEntry(
                    recognizedBlocks = emptyList(),
                    emptyReason = EmptyVisionReason.ALREADY_CHINESE,
                )
            }

            return PreparedOcrEntry(recognizedBlocks = recognizedBlocks)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private suspend fun launchSpeculativeVisionPrefetchIfEligible(sessionToken: Long) {
        if (isLowRamDevice()) return

        val prefetch = queueMutex.withLock {
            if (!isSessionActive(sessionToken)) return
            if (inFlightSpeculativeOcr?.job?.isCompleted == false) return
            val candidate = pendingQueue.values
                .asSequence()
                .filter { req ->
                    req.sessionToken == sessionToken &&
                        !req.bypassCache &&
                        req.page.status == Page.State.Ready &&
                        req.page.stream != null
                }
                .minByOrNull { it.priority } ?: return

            val cacheKey = CompletableDeferred<PreparedOcrKey?>()
            val job = coordinatorScope.launch(start = CoroutineStart.LAZY) {
                try {
                    withLogPage(candidate.page.number) {
                        runSpeculativeOcrPrefetch(candidate, cacheKey)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    debugLogger?.warn(STAGE, pageNumber = candidate.page.number) {
                        "Speculative OCR skipped: ${e.javaClass.simpleName}"
                    }
                }
            }
            inFlightSpeculativeOcr = InFlightSpeculativeOcr(sessionToken, candidate.key, cacheKey, job)
            job.invokeOnCompletion {
                // Release the foreground reader even if a cancelled or failed read never produced a key.
                cacheKey.complete(null)
                coordinatorScope.launch {
                    queueMutex.withLock {
                        if (inFlightSpeculativeOcr?.job === job) {
                            inFlightSpeculativeOcr = null
                        }
                    }
                }
            }
            job
        }
        prefetch.start()
    }

    private suspend fun runSpeculativeOcrPrefetch(
        candidate: QueuedRequest,
        cacheKey: CompletableDeferred<PreparedOcrKey?>,
    ) {
        if (!isSessionActive(candidate.sessionToken) || !textDetector.isAvailable || !ocrEngine.isAvailable) return
        val candidateBytes = candidate.page.stream?.invoke()?.use { it.readBytes() } ?: return
        currentCoroutineContext().ensureActive()
        if (candidateBytes.isEmpty() || !isSessionActive(candidate.sessionToken)) return

        val imageHash = candidateBytes.toByteString().sha256().hex()
        val fontScale = preferences.fontScale.get()
        val sfxMode = preferences.sfxMode.get()
        val configFp = preferences.configFingerprint(
            mangaTitle = candidate.mangaTitle,
            mangaId = candidate.mangaId,
            forceLocal = candidate.forceLocal,
        )
        val renderFp = preferences.renderFingerprint(
            scale = fontScale,
            currentSfxMode = sfxMode,
        )
        val preparedKey = PreparedOcrKey(imageHash = imageHash, configFingerprint = configFp)
        cacheKey.complete(preparedKey)
        if (hasPreparedOcrEntry(preparedKey)) return
        if (
            cache.getRenderedFile(imageHash, configFp, renderFp, candidate.mangaId)?.exists() == true ||
            cache.getMeta(imageHash, configFp, candidate.mangaId) != null
        ) {
            return
        }

        currentCoroutineContext().ensureActive()
        if (!isSessionActive(candidate.sessionToken) || isLowRamDevice()) return
        val entry = runVisionForBlocks(
            originalBytes = candidateBytes,
            sfxMode = sfxMode,
            bypassChineseSkip = false,
            pageNumber = candidate.page.number,
            maxPixels = maxSpeculativeImagePixels,
        ) ?: return
        currentCoroutineContext().ensureActive()
        synchronized(sessionLock) {
            if (activeSessionToken == candidate.sessionToken) {
                putPreparedOcrEntry(preparedKey, entry)
            }
        }
    }

    private suspend fun <T> withLogPage(pageNumber: Int, block: suspend () -> T): T {
        val logger = debugLogger ?: return block()
        return logger.withPageContext(pageNumber, block)
    }

    private fun hasPreparedOcrEntry(key: PreparedOcrKey): Boolean {
        return synchronized(preparedOcrLock) {
            key in preparedOcrCache
        }
    }

    private fun putPreparedOcrEntry(key: PreparedOcrKey, entry: PreparedOcrEntry) {
        synchronized(preparedOcrLock) {
            preparedOcrCache[key] = entry
        }
    }

    private fun takePreparedOcrEntry(key: PreparedOcrKey): PreparedOcrEntry? {
        return synchronized(preparedOcrLock) {
            preparedOcrCache.remove(key)
        }
    }

    private fun clearPreparedOcrCache() {
        synchronized(preparedOcrLock) {
            preparedOcrCache.clear()
        }
    }

    private fun cancelSpeculativePrefetchLocked() {
        // A cancelled stream can still be reading. Keep it registered until the job finishes.
        inFlightSpeculativeOcr?.job?.cancel()
    }

    private fun isTranslationPotentiallyEnabled(mangaId: Long): Boolean {
        if (mangaId > 0L) {
            val idStr = mangaId.toString()
            if (idStr in preferences.disabledMangaIds.get()) return false
            if (idStr in preferences.enabledMangaIds.get()) return true
        }
        return preferences.enabledByDefault.get() || preferences.autoEnableForJapaneseSources.get()
    }

    private fun cancelIdleVisionUnload() {
        synchronized(sessionLock) {
            idleVisionUnloadJob?.cancel()
            idleVisionUnloadJob = null
        }
    }

    private fun scheduleIdleVisionUnloadIfInactive() {
        if (idleVisionUnloadDelayMs <= 0L) return
        synchronized(sessionLock) {
            if (activeMangaId != null || activeDirectTranslations.get() > 0) return
            idleVisionUnloadJob?.cancel()
            idleVisionUnloadJob = coordinatorScope.launch {
                delay(idleVisionUnloadDelayMs)
                val stillIdle = synchronized(sessionLock) {
                    activeMangaId == null && activeDirectTranslations.get() == 0
                }
                if (!stillIdle) return@launch
                textDetector.closeSessions()
                ocrEngine.closeSessions()
                debugLogger?.info(STAGE) { "Unloaded idle ONNX vision sessions" }
            }
        }
    }

    private suspend fun cacheEmptyNoTextMeta(
        imageHash: String,
        configFingerprint: String,
        mangaId: Long?,
        engineUsed: String = "none",
    ) {
        cache.putMeta(
            imageHash = imageHash,
            configFingerprint = configFingerprint,
            meta = PageTranslationMeta(
                imageHash = imageHash,
                blocks = emptyList(),
                engineUsed = engineUsed,
                translatedAtEpochMs = clock(),
            ),
            mangaId = mangaId,
        )
    }

    private fun filterAlreadyChineseContent(
        blocks: List<TextBlock>,
        bypassChineseSkip: Boolean,
        pageNumber: Int,
    ): List<TextBlock> {
        if (bypassChineseSkip || blocks.isEmpty()) return blocks

        val pageAnalysis = ChineseContentDetector.analyzePage(blocks)
        if (pageAnalysis.isChinese) {
            debugLogger?.info(STAGE, pageNumber = pageNumber) {
                "Skipped already-Chinese page (hanzi=${pageAnalysis.hanzi}, " +
                    "hiragana=${pageAnalysis.hiragana}, katakana=${pageAnalysis.katakana}, " +
                    "markers=${pageAnalysis.markerHits}, phrases=${pageAnalysis.phraseHits}) -> NoText"
            }
            return emptyList()
        }

        var skippedChineseBlocks = 0
        val remaining = blocks.filterNot { block ->
            val isZhCredit = ChineseContentDetector.isChineseBlock(block.originalText)
            if (isZhCredit) {
                skippedChineseBlocks++
            }
            isZhCredit
        }
        if (skippedChineseBlocks > 0) {
            debugLogger?.info(STAGE, pageNumber = pageNumber) {
                "Filtered Chinese blocks: skippedChineseBlocks=$skippedChineseBlocks, " +
                    "remaining=${remaining.size}"
            }
        }
        return remaining
    }

    private fun filterTranslatableBlocksAfterOcr(
        rawRecognizedBlocks: List<TextBlock>,
        pageWidth: Int,
        pageHeight: Int,
        sfxMode: SfxTranslationMode,
        pageNumber: Int,
    ): List<TextBlock> {
        val classification = SfxTextClassifier.reclassifyBlocks(
            blocks = rawRecognizedBlocks,
            pageWidth = pageWidth,
            pageHeight = pageHeight,
        )
        var skippedPureSymbolsCount = 0
        val symbolFilteredBlocks = classification.blocks.filterNot { block ->
            val pureSymbol = SfxTextClassifier.isPurePunctuationOrSymbol(block.originalText)
            if (pureSymbol) {
                skippedPureSymbolsCount++
            }
            pureSymbol
        }
        val preserveShortVocals = preferences.preserveShortVocals.get()
        var preservedVocalsCount = 0
        val vocalFilteredBlocks = if (preserveShortVocals) {
            symbolFilteredBlocks.filterNot { block ->
                val shouldPreserve = SfxTextClassifier.isShortVocalizationOrRepeatedSound(block.originalText)
                if (shouldPreserve) {
                    preservedVocalsCount++
                }
                shouldPreserve
            }
        } else {
            symbolFilteredBlocks
        }

        debugLogger?.info(STAGE, pageNumber = pageNumber) {
            "Classified ${classification.blocks.size} OCR blocks: " +
                "bubble=${classification.bubbleDialogueCount}, " +
                "freePromotedToDialogue=${classification.promotedFreeDialogueCount}, " +
                "trueSfx=${classification.retainedSfxCount}, " +
                "pureSymbols=$skippedPureSymbolsCount, " +
                "preservedVocals=$preservedVocalsCount (sfxMode=$sfxMode)"
        }

        return filterBlocksForSfxMode(
            blocks = vocalFilteredBlocks,
            sfxMode = sfxMode,
        )
    }

    private suspend fun renderAndCacheDirect(
        originalBitmap: Bitmap,
        blocks: List<TextBlock>,
        fontScale: Float,
        sfxMode: SfxTranslationMode,
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
        mangaId: Long?,
    ) {
        var renderedBitmap: Bitmap? = null
        try {
            currentCoroutineContext().ensureActive()
            val rendered = imageTypesetter.render(originalBitmap, blocks, fontScale, sfxMode)
            renderedBitmap = rendered
            currentCoroutineContext().ensureActive()
            val bytes = encodeBitmap(rendered)
            cache.putRendered(
                imageHash = imageHash,
                configFingerprint = configFingerprint,
                renderFingerprint = renderFingerprint,
                bytes = bytes,
                mangaId = mangaId,
            )
            val maxSizeMb = preferences.cacheMaxSizeMb.get()
            if (maxSizeMb > 0) {
                val _ = cache.enforceSizeLimit(
                    maxBytes = maxSizeMb.toLong() * BYTES_PER_MB,
                    protectedIds = preferences.protectedMangaIdSet(),
                    afterWrite = true,
                )
            }
        } finally {
            if (renderedBitmap != null && renderedBitmap !== originalBitmap && !renderedBitmap.isRecycled) {
                renderedBitmap.recycle()
            }
            if (!originalBitmap.isRecycled) {
                originalBitmap.recycle()
            }
        }
    }

    private suspend fun renderAndCache(
        originalBitmap: Bitmap,
        blocks: List<TextBlock>,
        fontScale: Float,
        sfxMode: SfxTranslationMode,
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
        mangaId: Long?,
        sessionToken: Long,
    ): File? {
        var renderedBitmap: Bitmap? = null
        return try {
            if (!isSessionActive(sessionToken)) return null
            val rendered = imageTypesetter.render(originalBitmap, blocks, fontScale, sfxMode)
            renderedBitmap = rendered
            if (!isSessionActive(sessionToken)) return null
            val bytes = encodeBitmap(rendered)
            val file = cache.putRendered(
                imageHash = imageHash,
                configFingerprint = configFingerprint,
                renderFingerprint = renderFingerprint,
                bytes = bytes,
                mangaId = mangaId,
            )
            val maxSizeMb = preferences.cacheMaxSizeMb.get()
            if (maxSizeMb > 0) {
                val _ = cache.enforceSizeLimit(
                    maxBytes = maxSizeMb.toLong() * BYTES_PER_MB,
                    protectedIds = preferences.protectedMangaIdSet(),
                    afterWrite = true,
                )
            }
            file
        } finally {
            if (renderedBitmap != null && renderedBitmap !== originalBitmap && !renderedBitmap.isRecycled) {
                renderedBitmap.recycle()
            }
            if (!originalBitmap.isRecycled) {
                originalBitmap.recycle()
            }
        }
    }

    private fun installRenderedFile(
        page: ReaderPage,
        sessionToken: Long,
        file: File,
        engineUsed: String,
        isLocalFallback: Boolean,
    ) {
        if (!isSessionActive(sessionToken)) {
            resetIfInFlight(page)
            return
        }
        page.translatedStream = { file.inputStream() }
        page.showOriginalOverride = false
        page.translationStateFlow.value = TranslationStatus.Ready(
            engineUsed = engineUsed,
            isLocalFallback = isLocalFallback,
        )
        page.bumpTranslationRevision()
    }

    private fun filterBlocksForSfxMode(
        blocks: List<TextBlock>,
        sfxMode: SfxTranslationMode,
    ): List<TextBlock> {
        return if (sfxMode == SfxTranslationMode.SPEECH_ONLY_KEEP_SFX) {
            blocks.filterNot { it.isSfx }
        } else {
            blocks
        }
    }

    private fun isRenderableTranslatedBlock(
        block: TextBlock,
        sfxMode: SfxTranslationMode,
    ): Boolean {
        return (sfxMode != SfxTranslationMode.SPEECH_ONLY_KEEP_SFX || !block.isSfx) &&
            block.translatedText.isNotBlank()
    }

    private fun hasRenderableBlocks(
        blocks: List<TextBlock>,
        sfxMode: SfxTranslationMode,
    ): Boolean = blocks.any { isRenderableTranslatedBlock(it, sfxMode) }

    private fun countRenderableBlocks(
        blocks: List<TextBlock>,
        sfxMode: SfxTranslationMode,
    ): Int = blocks.count { isRenderableTranslatedBlock(it, sfxMode) }

    private fun extractDialogueHistoryLines(blocks: List<TextBlock>): List<String> {
        return blocks
            .asSequence()
            .filter { !it.isSfx && it.originalText.isNotBlank() && it.translatedText.isNotBlank() }
            .take(MAX_CONTEXT_LINES_PER_PAGE)
            .map { "${it.originalText.trim()} => ${it.translatedText.trim()}" }
            .toList()
    }

    private fun recordDialogueHistory(
        key: PageKey,
        sessionToken: Long,
        blocks: List<TextBlock>,
    ) {
        val lines = extractDialogueHistoryLines(blocks)
        if (lines.isEmpty()) return

        synchronized(sessionLock) {
            if (sessionToken > 0L && sessionToken == activeSessionToken) {
                chapterDialogueHistory[key] = lines
            }
        }
    }

    private fun collectPreviousPagesContext(key: PageKey, sessionToken: Long): List<String> {
        if (!isSessionActive(sessionToken)) return emptyList()
        val combined = ArrayList<String>(MAX_CONTEXT_LINES_PER_PAGE * 2)
        for (offset in 2 downTo 1) {
            val prevIndex = key.pageIndex - offset
            if (prevIndex < 0) continue
            val prevKey = PageKey(
                mangaId = key.mangaId,
                chapterId = key.chapterId,
                pageIndex = prevIndex,
            )
            val prevLines = chapterDialogueHistory[prevKey] ?: continue
            combined.addAll(prevLines)
        }
        return combined
    }

    private fun pageKeyOf(page: ReaderPage, mangaId: Long?): PageKey {
        val chapterId = if (isChapterInitialized(page)) {
            page.chapter.chapter.id
        } else {
            -1L
        }
        return PageKey(
            mangaId = mangaId ?: UNKNOWN_MANGA_ID,
            chapterId = chapterId,
            pageIndex = page.index,
        )
    }

    private fun isChapterInitialized(page: ReaderPage): Boolean {
        return try {
            val _ = page.chapter
            true
        } catch (_: UninitializedPropertyAccessException) {
            false
        }
    }

    companion object {
        private const val STAGE = "COORD"
        const val OCR_MODELS_PENDING_REASON = "OCR models pending (M2)"
        const val SKIP_CHINESE_ENGINE_TAG = "skip-zh"
        const val MAX_NOTEXT_PRELOAD_EXTENSION = 4
        const val MAX_PREPARED_OCR_ENTRIES = 4
        const val DEFAULT_IDLE_VISION_UNLOAD_MS = 120_000L
        const val MAX_SPECULATIVE_IMAGE_PIXELS = 12_000_000L
        private const val GRACE_WINDOW_PRIORITY = 100
        private const val LOCAL_ENGINE_LABEL = "Sakura-1.5B (Local)"
        private const val MAX_CONTEXT_LINES_PER_PAGE = 6
        private const val UNKNOWN_MANGA_ID = -1L
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val MIN_FREE_HEAP_FOR_SPECULATION_BYTES = 32L * BYTES_PER_MB
        private const val RENDERED_WEBP_QUALITY = 88

        internal fun defaultIsLowRam(): Boolean {
            val runtime = Runtime.getRuntime()
            val maxMem = runtime.maxMemory()
            if (maxMem <= 0L || maxMem == Long.MAX_VALUE) return false
            val usedMem = runtime.totalMemory() - runtime.freeMemory()
            return (maxMem - usedMem) < MIN_FREE_HEAP_FOR_SPECULATION_BYTES
        }

        private fun probeEncodedImagePixels(bytes: ByteArray): Long {
            return runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val _ = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    opts.outWidth.toLong() * opts.outHeight.toLong()
                } else {
                    0L
                }
            }.getOrDefault(0L)
        }

        private fun defaultDecodeBitmap(bytes: ByteArray): Bitmap? {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }

        private fun defaultEncodeBitmap(bitmap: Bitmap): ByteArray {
            val out = ByteArrayOutputStream()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, RENDERED_WEBP_QUALITY, out)
            } else {
                @Suppress("DEPRECATION")
                bitmap.compress(Bitmap.CompressFormat.WEBP, RENDERED_WEBP_QUALITY, out)
            }
            return out.toByteArray()
        }
    }
}
