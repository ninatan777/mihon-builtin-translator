package mihon.feature.translation.data

import android.content.Context
import android.text.format.Formatter
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.common.cache.TtlDiskCache
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.domain.model.PageTranslationMeta
import okio.ByteString.Companion.encodeUtf8
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * Dual-layer disk cache for manga page translations, kept separate from [mihon.data.cache.ChapterCache]
 * so original chapter images are never modified.
 *
 * Layer 1 ([metaCache]) stores OCR boxes and translated strings keyed by image hash and translation config.
 * Layer 2 ([renderedCache]) stores typeset images keyed additionally by render settings (such as font scale),
 * allowing layout changes to re-render from [metaCache] without repeating OCR or LLM calls.
 *
 * A lightweight [manifestFile] (`cache_manifest.json` under [indexDir]) tracks per-key `mangaId`, `sizeBytes`,
 * `lastAccessMs`, and [CacheLayer] to support manga-scoped eviction, whitelist protection, and LRU size limits.
 */
@SingleIn(AppScope::class)
class TranslationCache(
    rootDir: File,
    private val indexDir: File,
    private val json: Json,
    scope: CoroutineScope,
    private val formatSize: (Long) -> String,
    metaTtl: Duration = 30.days,
    renderedTtl: Duration = 14.days,
    private val saveDelay: Duration = 2.seconds,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
    private val debugLogger: TranslationDebugLogger? = null,
    private val protectedIdsProvider: () -> Set<Long> = { emptySet() },
    private val onCacheClearedOrEvicted: (evictedMangaIds: Set<Long>?) -> Unit = {},
) {

    constructor(
        context: Context,
        json: Json,
        scope: CoroutineScope,
        debugLogger: TranslationDebugLogger? = null,
        protectedIdsProvider: () -> Set<Long> = { emptySet() },
        onCacheClearedOrEvicted: (evictedMangaIds: Set<Long>?) -> Unit = {},
    ) : this(
        rootDir = File(context.cacheDir, CACHE_DIR_NAME),
        indexDir = File(context.noBackupFilesDir, CACHE_DIR_NAME),
        json = json,
        scope = scope,
        formatSize = { bytes -> Formatter.formatFileSize(context, bytes) },
        debugLogger = debugLogger,
        protectedIdsProvider = protectedIdsProvider,
        onCacheClearedOrEvicted = onCacheClearedOrEvicted,
    )

    @Serializable
    enum class CacheLayer {
        META,
        RENDERED,
    }

    @Serializable
    data class ManifestEntry(
        val mangaId: Long = UNKNOWN_MANGA_ID,
        val sizeBytes: Long,
        val lastAccessMs: Long,
        val layer: CacheLayer,
    )

    @Serializable
    private data class CacheManifestPayload(
        val version: Int = 1,
        val entries: Map<String, ManifestEntry> = emptyMap(),
    )

    private val metaCache = TtlDiskCache(
        directory = File(rootDir, "meta"),
        indexFile = File(indexDir, "meta.index"),
        ttl = metaTtl,
        scope = scope,
        saveDelay = saveDelay,
        dispatcher = dispatcher,
        now = now,
    )

    private val renderedCache = TtlDiskCache(
        directory = File(rootDir, "rendered"),
        indexFile = File(indexDir, "rendered.index"),
        ttl = renderedTtl,
        scope = scope,
        saveDelay = saveDelay,
        dispatcher = dispatcher,
        now = now,
    )

    private val manifestFile = File(indexDir, MANIFEST_FILE_NAME)
    private val manifestMutex = Mutex()
    private val manifestEntries = LinkedHashMap<String, ManifestEntry>()
    private var manifestLoaded = false
    private val manifestSaveRequests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch(dispatcher) {
            metaCache.warmUp()
            renderedCache.warmUp()
            manifestMutex.withLock {
                ensureManifestLoadedLocked()
            }
        }
        scope.launch(dispatcher) {
            for (saveSignal in manifestSaveRequests) {
                delay(saveDelay)
                manifestMutex.withLock {
                    if (manifestLoaded) {
                        persistManifestLocked()
                    }
                }
            }
        }
    }

    suspend fun getMeta(
        imageHash: String,
        configFingerprint: String,
        mangaId: Long? = null,
    ): PageTranslationMeta? {
        val key = metaKey(imageHash, configFingerprint)
        val input = metaCache.open(key) ?: run {
            removeManifestKey(key)
            return null
        }
        return try {
            val raw = withContext(dispatcher) { input.bufferedReader().use { it.readText() } }
            json.decodeFromString<PageTranslationMeta>(raw).also { meta ->
                touchManifestKey(key = key, layer = CacheLayer.META, mangaId = mangaId)
                debugLogger?.debug(STAGE) {
                    "Meta cache hit hash=${imageHash.take(10)} blocks=${meta.blocks.size} engine=${meta.engineUsed}"
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.WARN, e) { "Failed to read page translation metadata from cache" }
            debugLogger?.warn(STAGE) { "Corrupt meta cache evicted hash=${imageHash.take(10)}: ${e.message}" }
            metaCache.remove(key)
            removeManifestKey(key)
            null
        }
    }

    suspend fun putMeta(
        imageHash: String,
        configFingerprint: String,
        meta: PageTranslationMeta,
        mangaId: Long? = null,
    ) {
        val key = metaKey(imageHash, configFingerprint)
        try {
            val encoded = json.encodeToString(meta).encodeToByteArray()
            val file = metaCache.put(key) { out -> out.write(encoded) }
            recordManifestPut(
                key = key,
                layer = CacheLayer.META,
                sizeBytes = file.length().takeIf { it > 0L } ?: encoded.size.toLong(),
                mangaId = mangaId,
            )
            debugLogger?.debug(STAGE) {
                "Stored meta hash=${imageHash.take(10)} mangaId=${mangaId ?: UNKNOWN_MANGA_ID} " +
                    "blocks=${meta.blocks.size} bytes=${encoded.size}"
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.WARN, e) { "Failed to write page translation metadata to cache" }
        }
    }

    suspend fun getRenderedFile(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
        mangaId: Long? = null,
    ): File? {
        val key = renderedKey(imageHash, configFingerprint, renderFingerprint)
        val file = renderedCache.get(key)
        if (file == null) {
            removeManifestKey(key)
            return null
        }
        touchManifestKey(key = key, layer = CacheLayer.RENDERED, mangaId = mangaId, fallbackSizeBytes = file.length())
        return file
    }

    suspend fun openRendered(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
        mangaId: Long? = null,
    ): InputStream? {
        val file = getRenderedFile(imageHash, configFingerprint, renderFingerprint, mangaId) ?: return null
        return withContext(dispatcher) {
            try {
                file.inputStream()
            } catch (_: IOException) {
                null
            }
        }
    }

    suspend fun getRenderedBytes(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
        mangaId: Long? = null,
    ): ByteArray? {
        val stream = openRendered(imageHash, configFingerprint, renderFingerprint, mangaId) ?: return null
        return withContext(dispatcher) {
            stream.use { it.readBytes() }
        }
    }

    @IgnorableReturnValue
    suspend fun putRendered(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
        bytes: ByteArray,
        mangaId: Long? = null,
    ): File {
        val key = renderedKey(imageHash, configFingerprint, renderFingerprint)
        val storedFile = renderedCache.put(key) { out -> out.write(bytes) }
        recordManifestPut(
            key = key,
            layer = CacheLayer.RENDERED,
            sizeBytes = storedFile.length().takeIf { it > 0L } ?: bytes.size.toLong(),
            mangaId = mangaId,
        )
        debugLogger?.debug(STAGE) {
            "Stored rendered image hash=${imageHash.take(10)} mangaId=${mangaId ?: UNKNOWN_MANGA_ID} " +
                "render=$renderFingerprint bytes=${bytes.size}"
        }
        return storedFile
    }

    suspend fun cachedMangaSummary(): Map<Long, Long> = withContext(dispatcher) {
        manifestMutex.withLock {
            ensureManifestLoadedLocked()
            pruneMissingDiskFilesLocked()
            val totals = LinkedHashMap<Long, Long>()
            for (entry in manifestEntries.values) {
                if (entry.mangaId > 0L) {
                    totals[entry.mangaId] = (totals[entry.mangaId] ?: 0L) + entry.sizeBytes
                }
            }
            totals
        }
    }

    /**
     * Collects up to [maxLines] unique non-SFX `src => dst` sample lines from cached [PageTranslationMeta]
     * entries belonging to [mangaId] (most recently accessed pages first) for AI glossary extraction.
     */
    suspend fun gatherTranslatedSampleLines(
        mangaId: Long,
        maxLines: Int = DEFAULT_GLOSSARY_SAMPLE_LINES,
    ): List<String> = withContext(dispatcher) {
        if (mangaId <= 0L || maxLines <= 0) return@withContext emptyList()
        val orderedMetaKeys = manifestMutex.withLock {
            ensureManifestLoadedLocked()
            pruneMissingDiskFilesLocked()
            manifestEntries.entries
                .asSequence()
                .filter { (_, entry) -> entry.layer == CacheLayer.META && entry.mangaId == mangaId }
                .sortedByDescending { (_, entry) -> entry.lastAccessMs }
                .map { it.key }
                .toList()
        }
        if (orderedMetaKeys.isEmpty()) return@withContext emptyList()

        val collected = LinkedHashSet<String>(maxLines)
        for (key in orderedMetaKeys) {
            if (collected.size >= maxLines) break
            val stream = metaCache.open(key) ?: continue
            val meta = try {
                val raw = stream.bufferedReader().use { it.readText() }
                json.decodeFromString<PageTranslationMeta>(raw)
            } catch (_: Exception) {
                continue
            }
            for (block in meta.blocks) {
                if (block.isSfx) continue
                val src = block.originalText.trim()
                val dst = block.translatedText.trim()
                if (src.isEmpty() || dst.isEmpty()) continue
                collected.add("$src => $dst")
                if (collected.size >= maxLines) break
            }
        }
        collected.toList()
    }

    @IgnorableReturnValue
    suspend fun evictManga(mangaId: Long): Int = withContext(dispatcher) {
        if (mangaId <= 0L) return@withContext 0
        val evictedCount = manifestMutex.withLock {
            ensureManifestLoadedLocked()
            val targets = manifestEntries.entries
                .filter { (_, entry) -> entry.mangaId == mangaId }
                .map { it.key to it.value }
            if (targets.isEmpty()) return@withLock 0

            for ((key, entry) in targets) {
                removeLayerEntry(key, entry.layer)
                manifestEntries.remove(key)
            }
            scheduleManifestSaveLocked()
            debugLogger?.info(STAGE) { "Evicted manga cache mangaId=$mangaId entries=${targets.size}" }
            targets.size
        }
        onCacheClearedOrEvicted(setOf(mangaId))
        evictedCount
    }

    @IgnorableReturnValue
    suspend fun evictNonProtectedExcept(
        keepMangaId: Long?,
        protectedIds: Set<Long> = protectedIdsProvider(),
    ): Int = withContext(dispatcher) {
        var affectedMangaIds: Set<Long> = emptySet()
        val evictedCount = manifestMutex.withLock {
            ensureManifestLoadedLocked()
            pruneMissingDiskFilesLocked()
            val targets = manifestEntries.entries
                .filter { (_, entry) ->
                    val isProtected = entry.mangaId > 0L && entry.mangaId in protectedIds
                    val isKept = keepMangaId != null && keepMangaId > 0L && entry.mangaId == keepMangaId
                    !isProtected && !isKept
                }
                .map { it.key to it.value }

            if (targets.isEmpty()) return@withLock 0
            val affected = HashSet<Long>()
            for ((key, entry) in targets) {
                removeLayerEntry(key, entry.layer)
                manifestEntries.remove(key)
                if (entry.mangaId > 0L) {
                    affected.add(entry.mangaId)
                }
            }
            affectedMangaIds = affected
            scheduleManifestSaveLocked()
            debugLogger?.info(STAGE) {
                "Evicted non-protected cache keepMangaId=${keepMangaId ?: UNKNOWN_MANGA_ID} " +
                    "protectedCount=${protectedIds.size} entries=${targets.size}"
            }
            targets.size
        }
        if (affectedMangaIds.isNotEmpty()) {
            onCacheClearedOrEvicted(affectedMangaIds)
        }
        evictedCount
    }

    @IgnorableReturnValue
    suspend fun enforceSizeLimit(
        maxBytes: Long,
        protectedIds: Set<Long> = protectedIdsProvider(),
    ): Int = withContext(dispatcher) {
        if (maxBytes <= 0L) return@withContext 0
        var affectedMangaIds: Set<Long> = emptySet()
        val evictedCount = manifestMutex.withLock {
            ensureManifestLoadedLocked()
            pruneMissingDiskFilesLocked()

            var currentBytes = manifestEntries.values.sumOf { it.sizeBytes }
            if (currentBytes <= maxBytes) return@withLock 0

            val targetBytes = (maxBytes * LRU_TARGET_RATIO).toLong().coerceAtLeast(0L)
            val candidates = manifestEntries.entries
                .filter { (_, entry) -> entry.mangaId <= 0L || entry.mangaId !in protectedIds }
                .sortedWith(
                    compareBy<Map.Entry<String, ManifestEntry>> { it.value.lastAccessMs }
                        .thenByDescending { it.value.layer == CacheLayer.RENDERED },
                )
                .map { it.key to it.value }

            var evicted = 0
            val startBytes = currentBytes
            val affected = HashSet<Long>()
            for ((key, entry) in candidates) {
                if (currentBytes <= targetBytes) break
                removeLayerEntry(key, entry.layer)
                manifestEntries.remove(key)
                currentBytes = (currentBytes - entry.sizeBytes).coerceAtLeast(0L)
                if (entry.mangaId > 0L) {
                    affected.add(entry.mangaId)
                }
                evicted++
            }
            affectedMangaIds = affected

            if (evicted > 0) {
                scheduleManifestSaveLocked()
                debugLogger?.info(STAGE) {
                    "LRU size limit enforced: evicted=$evicted before=${startBytes}B " +
                        "after=${currentBytes}B max=${maxBytes}B target=${targetBytes}B"
                }
            }
            evicted
        }
        if (affectedMangaIds.isNotEmpty()) {
            onCacheClearedOrEvicted(affectedMangaIds)
        }
        evictedCount
    }

    suspend fun totalSizeBytes(): Long = metaCache.totalSize() + renderedCache.totalSize()

    suspend fun readableSize(): String = formatSize(totalSizeBytes())

    @IgnorableReturnValue
    suspend fun clear(
        includeProtected: Boolean = true,
        protectedIds: Set<Long> = protectedIdsProvider(),
    ): Int = withContext(dispatcher) {
        if (includeProtected || protectedIds.isEmpty()) {
            val removed = metaCache.clear() + renderedCache.clear()
            manifestMutex.withLock {
                ensureManifestLoadedLocked()
                manifestEntries.clear()
                persistManifestLocked()
            }
            onCacheClearedOrEvicted(null)
            debugLogger?.info(STAGE) { "Cleared all translation cache entries=$removed" }
            removed
        } else {
            val nonProtectedIds = preferencesOrManifestNonProtectedIds(protectedIds)
            val evicted = evictNonProtectedExcept(keepMangaId = null, protectedIds = protectedIds)
            if (nonProtectedIds.isNotEmpty()) {
                onCacheClearedOrEvicted(nonProtectedIds)
            }
            evicted
        }
    }

    private suspend fun preferencesOrManifestNonProtectedIds(protectedIds: Set<Long>): Set<Long> {
        return manifestMutex.withLock {
            ensureManifestLoadedLocked()
            manifestEntries.values
                .asSequence()
                .map { it.mangaId }
                .filter { it > 0L && it !in protectedIds }
                .toSet()
        }
    }

    private suspend fun recordManifestPut(
        key: String,
        layer: CacheLayer,
        sizeBytes: Long,
        mangaId: Long?,
    ) = withContext(dispatcher) {
        manifestMutex.withLock {
            ensureManifestLoadedLocked()
            val previousMangaId = manifestEntries[key]?.mangaId ?: UNKNOWN_MANGA_ID
            val resolvedMangaId = if (mangaId != null && mangaId > 0L) mangaId else previousMangaId
            manifestEntries[key] = ManifestEntry(
                mangaId = resolvedMangaId,
                sizeBytes = sizeBytes.coerceAtLeast(0L),
                lastAccessMs = now(),
                layer = layer,
            )
            scheduleManifestSaveLocked()
        }
    }

    private suspend fun touchManifestKey(
        key: String,
        layer: CacheLayer,
        mangaId: Long?,
        fallbackSizeBytes: Long? = null,
    ) = withContext(dispatcher) {
        manifestMutex.withLock {
            ensureManifestLoadedLocked()
            val existing = manifestEntries[key]
            val resolvedMangaId = when {
                existing != null && existing.mangaId > 0L -> existing.mangaId
                mangaId != null && mangaId > 0L -> mangaId
                else -> UNKNOWN_MANGA_ID
            }
            val resolvedSize = existing?.sizeBytes
                ?: fallbackSizeBytes
                ?: diskFileFor(key, layer).length().coerceAtLeast(0L)
            manifestEntries[key] = ManifestEntry(
                mangaId = resolvedMangaId,
                sizeBytes = resolvedSize,
                lastAccessMs = now(),
                layer = layer,
            )
            scheduleManifestSaveLocked()
        }
    }

    private suspend fun removeManifestKey(key: String) = withContext(dispatcher) {
        manifestMutex.withLock {
            ensureManifestLoadedLocked()
            if (manifestEntries.remove(key) != null) {
                scheduleManifestSaveLocked()
            }
        }
    }

    private suspend fun removeLayerEntry(key: String, layer: CacheLayer) {
        when (layer) {
            CacheLayer.META -> metaCache.remove(key)
            CacheLayer.RENDERED -> renderedCache.remove(key)
        }
    }

    private fun ensureManifestLoadedLocked() {
        if (manifestLoaded) return
        manifestLoaded = true

        indexDir.listFiles { file -> file.name.startsWith("$MANIFEST_FILE_NAME.$TEMP_INFIX") }
            ?.forEach { it.delete() }

        if (manifestFile.isFile) {
            try {
                val raw = manifestFile.readText()
                val payload = json.decodeFromString<CacheManifestPayload>(raw)
                manifestEntries.putAll(payload.entries)
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed to read translation cache manifest; starting fresh" }
            }
        }
        pruneMissingDiskFilesLocked()
    }

    private fun pruneMissingDiskFilesLocked() {
        var changed = false
        val iterator = manifestEntries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (!diskFileFor(key, entry.layer).isFile) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) {
            scheduleManifestSaveLocked()
        }
    }

    private fun scheduleManifestSaveLocked() {
        if (saveDelay <= Duration.ZERO) {
            persistManifestLocked()
        } else {
            manifestSaveRequests.trySend(Unit)
        }
    }

    private fun persistManifestLocked() {
        val temp = File(indexDir, "$MANIFEST_FILE_NAME.$TEMP_INFIX${UUID.randomUUID()}")
        try {
            indexDir.mkdirs()
            val payload = CacheManifestPayload(entries = LinkedHashMap(manifestEntries))
            temp.writeText(json.encodeToString(payload))
            try {
                Files.move(
                    temp.toPath(),
                    manifestFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(
                    temp.toPath(),
                    manifestFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e) { "Failed to persist translation cache manifest" }
        } finally {
            temp.delete()
        }
    }

    private fun diskFileFor(key: String, layer: CacheLayer): File {
        val dir = when (layer) {
            CacheLayer.META -> metaCache.directory
            CacheLayer.RENDERED -> renderedCache.directory
        }
        val hashedName = key.encodeUtf8().sha256().hex()
        return File(dir, hashedName)
    }

    private fun metaKey(imageHash: String, configFingerprint: String): String =
        "$imageHash|$configFingerprint"

    private fun renderedKey(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
    ): String = "$imageHash|$configFingerprint|$renderFingerprint"

    companion object {
        const val CACHE_DIR_NAME = "translation_cache"
        const val MANIFEST_FILE_NAME = "cache_manifest.json"
        const val DEFAULT_GLOSSARY_SAMPLE_LINES = 30
        private const val STAGE = "CACHE"
        private const val TEMP_INFIX = "tmp-"
        private const val UNKNOWN_MANGA_ID = -1L
        private const val LRU_TARGET_RATIO = 0.80
    }
}
