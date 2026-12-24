package mihon.feature.translation.data

import android.content.Context
import android.text.format.Formatter
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.common.cache.TtlDiskCache
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.domain.model.PageTranslationMeta
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.InputStream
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
 */
@SingleIn(AppScope::class)
class TranslationCache(
    rootDir: File,
    indexDir: File,
    private val json: Json,
    scope: CoroutineScope,
    private val formatSize: (Long) -> String,
    metaTtl: Duration = 30.days,
    renderedTtl: Duration = 14.days,
    saveDelay: Duration = 2.seconds,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    now: () -> Long = System::currentTimeMillis,
    private val debugLogger: TranslationDebugLogger? = null,
) {

    constructor(
        context: Context,
        json: Json,
        scope: CoroutineScope,
        debugLogger: TranslationDebugLogger? = null,
    ) : this(
        rootDir = File(context.cacheDir, CACHE_DIR_NAME),
        indexDir = File(context.noBackupFilesDir, CACHE_DIR_NAME),
        json = json,
        scope = scope,
        formatSize = { bytes -> Formatter.formatFileSize(context, bytes) },
        debugLogger = debugLogger,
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

    init {
        scope.launch(dispatcher) {
            metaCache.warmUp()
            renderedCache.warmUp()
        }
    }

    suspend fun getMeta(imageHash: String, configFingerprint: String): PageTranslationMeta? {
        val key = metaKey(imageHash, configFingerprint)
        val input = metaCache.open(key) ?: return null
        return try {
            val raw = withContext(dispatcher) { input.bufferedReader().use { it.readText() } }
            json.decodeFromString<PageTranslationMeta>(raw).also { meta ->
                debugLogger?.debug(STAGE) {
                    "Meta cache hit hash=${imageHash.take(10)} blocks=${meta.blocks.size} engine=${meta.engineUsed}"
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.WARN, e) { "Failed to read page translation metadata from cache" }
            debugLogger?.warn(STAGE) { "Corrupt meta cache evicted hash=${imageHash.take(10)}: ${e.message}" }
            metaCache.remove(key)
            null
        }
    }

    suspend fun putMeta(imageHash: String, configFingerprint: String, meta: PageTranslationMeta) {
        val key = metaKey(imageHash, configFingerprint)
        try {
            val encoded = json.encodeToString(meta).encodeToByteArray()
            metaCache.put(key) { out -> out.write(encoded) }
            debugLogger?.debug(STAGE) {
                "Stored meta hash=${imageHash.take(10)} blocks=${meta.blocks.size} bytes=${encoded.size}"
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
    ): File? {
        return renderedCache.get(renderedKey(imageHash, configFingerprint, renderFingerprint))
    }

    suspend fun openRendered(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
    ): InputStream? {
        return renderedCache.open(renderedKey(imageHash, configFingerprint, renderFingerprint))
    }

    suspend fun getRenderedBytes(
        imageHash: String,
        configFingerprint: String,
        renderFingerprint: String,
    ): ByteArray? {
        val stream = openRendered(imageHash, configFingerprint, renderFingerprint) ?: return null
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
    ): File {
        val key = renderedKey(imageHash, configFingerprint, renderFingerprint)
        return renderedCache.put(key) { out -> out.write(bytes) }.also {
            debugLogger?.debug(STAGE) {
                "Stored rendered image hash=${imageHash.take(10)} render=$renderFingerprint bytes=${bytes.size}"
            }
        }
    }

    suspend fun totalSizeBytes(): Long = metaCache.totalSize() + renderedCache.totalSize()

    suspend fun readableSize(): String = formatSize(totalSizeBytes())

    @IgnorableReturnValue
    suspend fun clear(): Int = (metaCache.clear() + renderedCache.clear()).also { removed ->
        debugLogger?.info(STAGE) { "Cleared translation cache entries=$removed" }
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
        private const val STAGE = "CACHE"
    }
}
