package mihon.feature.translation.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.translator.FallbackTranslator
import mihon.feature.translation.data.vision.SfxTextClassifier
import mihon.feature.translation.domain.engine.ImageTypesetter
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.PageTranslationMeta
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationEngineMode
import mihon.feature.translation.domain.model.TranslationFailure
import mihon.feature.translation.domain.model.TranslationStatus
import okio.ByteString.Companion.toByteString
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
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
) {

    private val coordinatorScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + dispatcher)

    private val queueMutex = Mutex()
    private val pendingQueue = LinkedHashMap<PageKey, QueuedRequest>()
    private var activeKey: PageKey? = null
    private var activeJob: Job? = null
    private var workerJob: Job? = null

    private val chapterDialogueHistory = ConcurrentHashMap<PageKey, List<String>>()

    private data class PageKey(
        val chapterId: Long,
        val pageIndex: Int,
    )

    private data class QueuedRequest(
        val key: PageKey,
        val page: ReaderPage,
        val mangaId: Long?,
        val mangaTitle: String?,
        val priority: Int,
        val bypassCache: Boolean,
        val forceLocal: Boolean,
    )

    fun onPageSelected(
        chapterPages: List<ReaderPage>,
        currentIndex: Int,
        mangaId: Long?,
        mangaTitle: String?,
    ) {
        if (chapterPages.isEmpty() || currentIndex !in chapterPages.indices) return
        val preloadCount = preferences.preloadPages.get().coerceIn(
            TranslationPreferences.MIN_PRELOAD_PAGES,
            TranslationPreferences.MAX_PRELOAD_PAGES,
        )
        val endIndex = min(chapterPages.lastIndex, currentIndex + preloadCount)
        val targetRequests = ArrayList<QueuedRequest>(endIndex - currentIndex + 1)

        for (idx in currentIndex..endIndex) {
            val targetPage = chapterPages[idx].translationTarget
            val key = pageKeyOf(targetPage)
            targetRequests.add(
                QueuedRequest(
                    key = key,
                    page = targetPage,
                    mangaId = mangaId,
                    mangaTitle = mangaTitle,
                    priority = idx - currentIndex,
                    bypassCache = false,
                    forceLocal = false,
                ),
            )
        }

        val windowKeys = targetRequests.mapTo(HashSet()) { it.key }
        debugLogger?.debug(STAGE, pageNumber = currentIndex + 1) {
            "Schedule window pages=${currentIndex + 1}..${endIndex + 1} mangaId=${mangaId ?: -1}"
        }
        coordinatorScope.launch {
            queueMutex.withLock {
                val staleKeys = pendingQueue.keys.filter { it !in windowKeys }
                for (staleKey in staleKeys) {
                    val removed = pendingQueue.remove(staleKey)
                    resetIfInFlight(removed?.page)
                }

                if (activeKey != null && activeKey !in windowKeys) {
                    activeJob?.cancel()
                }

                for (request in targetRequests) {
                    if (activeKey == request.key && activeJob?.isActive == true) continue
                    val currentStatus = request.page.translationStateFlow.value
                    if (
                        !request.bypassCache &&
                        (
                            currentStatus is TranslationStatus.Ready ||
                                currentStatus is TranslationStatus.NoText
                            ) &&
                        isCurrentRenderStillFresh(request.page)
                    ) {
                        continue
                    }
                    pendingQueue[request.key] = request
                    if (
                        currentStatus is TranslationStatus.Idle ||
                        currentStatus is TranslationStatus.Unavailable
                    ) {
                        request.page.translationStateFlow.value = TranslationStatus.Queued
                    }
                }
                ensureWorkerLocked()
            }
        }
    }

    fun retranslatePage(
        page: ReaderPage,
        mangaId: Long? = null,
        mangaTitle: String? = null,
        forceLocal: Boolean = false,
    ) {
        val targetPage = page.translationTarget
        val key = pageKeyOf(targetPage)
        debugLogger?.info(STAGE, pageNumber = targetPage.number) {
            "Retranslate requested forceLocal=$forceLocal"
        }
        coordinatorScope.launch {
            queueMutex.withLock {
                if (activeKey == key) {
                    activeJob?.cancel()
                }
                pendingQueue[key] = QueuedRequest(
                    key = key,
                    page = targetPage,
                    mangaId = mangaId,
                    mangaTitle = mangaTitle,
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
        val preloadCount = preferences.preloadPages.get().coerceIn(
            TranslationPreferences.MIN_PRELOAD_PAGES,
            TranslationPreferences.MAX_PRELOAD_PAGES,
        )
        val endIndex = min(chapterPages.lastIndex, currentIndex + preloadCount)
        coordinatorScope.launch {
            queueMutex.withLock {
                for (idx in currentIndex..endIndex) {
                    val target = chapterPages[idx].translationTarget
                    val key = pageKeyOf(target)
                    pendingQueue[key] = QueuedRequest(
                        key = key,
                        page = target,
                        mangaId = mangaId,
                        mangaTitle = mangaTitle,
                        priority = idx - currentIndex,
                        bypassCache = false,
                        forceLocal = false,
                    )
                }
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
        debugLogger?.debug(STAGE) { "Cancelling all queued/active translation jobs" }
        coordinatorScope.launch {
            queueMutex.withLock {
                for (request in pendingQueue.values) {
                    resetIfInFlight(request.page)
                }
                pendingQueue.clear()
                activeJob?.cancel()
                activeJob = null
                activeKey = null
            }
        }
        chapterDialogueHistory.clear()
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

    private fun ensureWorkerLocked() {
        if (workerJob?.isActive == true) return
        workerJob = coordinatorScope.launch {
            while (true) {
                val next = queueMutex.withLock {
                    val best = pendingQueue.values.minByOrNull { it.priority } ?: return@withLock null
                    pendingQueue.remove(best.key)
                    activeKey = best.key
                    best
                } ?: break

                val job = launch {
                    try {
                        processRequest(next)
                    } catch (e: CancellationException) {
                        resetIfInFlight(next.page)
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.ERROR, e) { "Unexpected translation pipeline error" }
                        debugLogger?.error(STAGE, pageNumber = next.page.number) {
                            "Pipeline exception: ${e.javaClass.simpleName} ${e.message}"
                        }
                        next.page.translationStateFlow.value = TranslationStatus.Error(
                            message = e.message ?: "Translation failed",
                        )
                    }
                }
                queueMutex.withLock { activeJob = job }
                job.join()
                queueMutex.withLock {
                    if (activeJob === job) {
                        activeJob = null
                        activeKey = null
                    }
                }
            }
        }
    }

    private suspend fun processRequest(request: QueuedRequest) = withContext(dispatcher) {
        val page = request.page
        val pageState = page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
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
            val cachedRendered = cache.getRenderedFile(imageHash, configFingerprint, renderFingerprint)
            if (cachedRendered != null && cachedRendered.exists()) {
                val cachedMeta = cache.getMeta(imageHash, configFingerprint)
                cachedMeta?.let { recordDialogueHistory(request.key, it.blocks) }
                debugLogger?.info(STAGE, pageNumber = page.number) {
                    "Rendered cache hit hash=${imageHash.take(10)} engine=${cachedMeta?.engineUsed ?: "Cached"}"
                }
                installRenderedFile(
                    page = page,
                    file = cachedRendered,
                    engineUsed = cachedMeta?.engineUsed ?: "Cached",
                    isLocalFallback = cachedMeta?.isLocalFallback ?: false,
                )
                return@withContext
            }

            val cachedMeta = cache.getMeta(imageHash, configFingerprint)
            if (cachedMeta != null) {
                recordDialogueHistory(request.key, cachedMeta.blocks)
                val renderableBlocks = filterBlocksForSfxMode(cachedMeta.blocks, sfxMode)
                    .filter { it.translatedText.isNotBlank() }
                if (renderableBlocks.isEmpty()) {
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Meta cache hit with 0 renderable blocks -> NoText"
                    }
                    page.translatedStream = null
                    page.translationStateFlow.value = TranslationStatus.NoText
                    page.bumpTranslationRevision()
                    return@withContext
                }

                debugLogger?.info(STAGE, pageNumber = page.number) {
                    "Meta cache hit -> re-typesetting ${renderableBlocks.size} blocks (render=$renderFingerprint)"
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
                )
                installRenderedFile(
                    page = page,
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

        debugLogger?.debug(STAGE, pageNumber = page.number) { "Detecting text (hash=${imageHash.take(10)})" }
        page.translationStateFlow.value = TranslationStatus.Detecting()
        val originalBitmap = decodeBitmap(originalBytes) ?: run {
            page.translationStateFlow.value = TranslationStatus.Error("Failed to decode page bitmap")
            return@withContext
        }

        var bitmapReleased = false
        try {
            val detectedBlocks = textDetector.detect(originalBitmap)
            if (detectedBlocks.isEmpty()) {
                debugLogger?.info(STAGE, pageNumber = page.number) { "Detector returned 0 blocks -> NoText" }
                cache.putMeta(
                    imageHash = imageHash,
                    configFingerprint = configFingerprint,
                    meta = PageTranslationMeta(
                        imageHash = imageHash,
                        blocks = emptyList(),
                        engineUsed = "none",
                        translatedAtEpochMs = clock(),
                    ),
                )
                page.translatedStream = null
                page.translationStateFlow.value = TranslationStatus.NoText
                return@withContext
            }

            val rawRecognizedBlocks = ocrEngine.recognize(
                bitmap = originalBitmap,
                blocks = detectedBlocks,
                onProgress = { progress ->
                    page.translationStateFlow.value = TranslationStatus.Detecting(progress = progress)
                },
            ).filter { it.originalText.isNotBlank() }
            if (rawRecognizedBlocks.isEmpty()) {
                debugLogger?.info(STAGE, pageNumber = page.number) { "OCR returned 0 non-blank blocks -> NoText" }
                cache.putMeta(
                    imageHash = imageHash,
                    configFingerprint = configFingerprint,
                    meta = PageTranslationMeta(
                        imageHash = imageHash,
                        blocks = emptyList(),
                        engineUsed = "none",
                        translatedAtEpochMs = clock(),
                    ),
                )
                page.translatedStream = null
                page.translationStateFlow.value = TranslationStatus.NoText
                return@withContext
            }

            val classification = SfxTextClassifier.reclassifyBlocks(rawRecognizedBlocks)
            debugLogger?.info(STAGE, pageNumber = page.number) {
                "Classified ${classification.blocks.size} OCR blocks: " +
                    "bubble=${classification.bubbleDialogueCount}, " +
                    "freePromotedToDialogue=${classification.promotedFreeDialogueCount}, " +
                    "trueSfx=${classification.retainedSfxCount} (sfxMode=$sfxMode)"
            }

            val recognizedBlocks = filterBlocksForSfxMode(
                blocks = classification.blocks,
                sfxMode = sfxMode,
            )
            if (recognizedBlocks.isEmpty()) {
                debugLogger?.info(STAGE, pageNumber = page.number) {
                    "All ${classification.blocks.size} recognized blocks are true SFX skipped by $sfxMode -> NoText"
                }
                cache.putMeta(
                    imageHash = imageHash,
                    configFingerprint = configFingerprint,
                    meta = PageTranslationMeta(
                        imageHash = imageHash,
                        blocks = emptyList(),
                        engineUsed = "none",
                        translatedAtEpochMs = clock(),
                    ),
                )
                page.translatedStream = null
                page.translationStateFlow.value = TranslationStatus.NoText
                return@withContext
            }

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

            val priorContext = collectPreviousPagesContext(request.key)
            val context = preferences.buildContext(
                mangaTitle = request.mangaTitle,
                mangaId = request.mangaId,
                previousPagesContext = priorContext,
            )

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
                    val meta = PageTranslationMeta(
                        imageHash = imageHash,
                        blocks = translatedBlocks,
                        engineUsed = batchResult.engineUsed,
                        translatedAtEpochMs = clock(),
                        isLocalFallback = batchResult.isLocalFallback,
                    )
                    cache.putMeta(imageHash, configFingerprint, meta)
                    recordDialogueHistory(request.key, translatedBlocks)
                    preferences.recordTranslationUsage(
                        isLocalFallback = batchResult.isLocalFallback,
                        promptTokens = batchResult.promptTokens,
                        completionTokens = batchResult.completionTokens,
                    )

                    page.translationStateFlow.value = TranslationStatus.Rendering
                    bitmapReleased = true
                    val renderedFile = renderAndCache(
                        originalBitmap = originalBitmap,
                        blocks = translatedBlocks,
                        fontScale = fontScale,
                        sfxMode = sfxMode,
                        imageHash = imageHash,
                        configFingerprint = configFingerprint,
                        renderFingerprint = renderFingerprint,
                    )
                    installRenderedFile(
                        page = page,
                        file = renderedFile,
                        engineUsed = batchResult.engineUsed,
                        isLocalFallback = batchResult.isLocalFallback,
                    )
                    debugLogger?.info(STAGE, pageNumber = page.number) {
                        "Page ready engine=${batchResult.engineUsed} local=${batchResult.isLocalFallback} " +
                            "blocks=${translatedBlocks.size}"
                    }
                }
            }
        } finally {
            if (!bitmapReleased) {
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
    ): File {
        var renderedBitmap: Bitmap? = null
        return try {
            val rendered = imageTypesetter.render(originalBitmap, blocks, fontScale, sfxMode)
            renderedBitmap = rendered
            val bytes = encodeBitmap(rendered)
            cache.putRendered(imageHash, configFingerprint, renderFingerprint, bytes)
        } finally {
            if (renderedBitmap != null && renderedBitmap !== originalBitmap) {
                renderedBitmap.recycle()
            }
            originalBitmap.recycle()
        }
    }

    private fun installRenderedFile(
        page: ReaderPage,
        file: File,
        engineUsed: String,
        isLocalFallback: Boolean,
    ) {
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

    private fun recordDialogueHistory(key: PageKey, blocks: List<TextBlock>) {
        val lines = blocks
            .asSequence()
            .filter { !it.isSfx && it.originalText.isNotBlank() && it.translatedText.isNotBlank() }
            .take(MAX_CONTEXT_LINES_PER_PAGE)
            .map { "${it.originalText.trim()} => ${it.translatedText.trim()}" }
            .toList()
        if (lines.isNotEmpty()) {
            chapterDialogueHistory[key] = lines
        }
    }

    private fun collectPreviousPagesContext(key: PageKey): List<String> {
        val combined = ArrayList<String>(MAX_CONTEXT_LINES_PER_PAGE * 2)
        for (offset in 2 downTo 1) {
            val prevIndex = key.pageIndex - offset
            if (prevIndex < 0) continue
            val prevLines = chapterDialogueHistory[PageKey(key.chapterId, prevIndex)] ?: continue
            combined.addAll(prevLines)
        }
        return combined
    }

    private fun pageKeyOf(page: ReaderPage): PageKey {
        val chapterId = if (isChapterInitialized(page)) {
            page.chapter.chapter.id
        } else {
            -1L
        }
        return PageKey(chapterId = chapterId, pageIndex = page.index)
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
        private const val LOCAL_ENGINE_LABEL = "Sakura-1.5B (Local)"
        private const val MAX_CONTEXT_LINES_PER_PAGE = 6

        private fun defaultDecodeBitmap(bytes: ByteArray): Bitmap? {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }

        private fun defaultEncodeBitmap(bitmap: Bitmap): ByteArray {
            val out = ByteArrayOutputStream()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 95, out)
            } else {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            return out.toByteArray()
        }
    }
}
