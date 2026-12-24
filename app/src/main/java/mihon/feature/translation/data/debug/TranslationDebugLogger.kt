package mihon.feature.translation.data.debug

import android.content.Context
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.feature.translation.data.TranslationPreferences
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Debug-build-only ring-buffered and daily-file logger for the real-time translation pipeline.
 *
 * Strictly no-op when [isDebugBuild] is false or [TranslationPreferences.debugLogEnabled] is disabled,
 * and always scrubs API keys or bearer tokens before buffering or writing to disk.
 */
@SingleIn(AppScope::class)
class TranslationDebugLogger(
    private val preferences: TranslationPreferences,
    parentScope: CoroutineScope,
    private val isDebugBuild: Boolean,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val appendLineToFile: (fileName: String, line: String) -> Unit,
    private val locationInfoProvider: () -> LogLocationInfo,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {

    constructor(
        context: Context,
        preferences: TranslationPreferences,
        parentScope: CoroutineScope,
        isDebugBuild: Boolean,
    ) : this(
        preferences = preferences,
        parentScope = parentScope,
        isDebugBuild = isDebugBuild,
        appendLineToFile = { fileName, line ->
            writeLineToAndroidStorage(context, preferences, fileName, line)
        },
        locationInfoProvider = {
            resolveAndroidLogLocation(context, preferences)
        },
    )

    data class LogLocationInfo(
        val isCustom: Boolean,
        val path: String,
    )

    private data class DiskLogWrite(
        val fileName: String,
        val line: String,
    )

    private val writerScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + ioDispatcher)
    private val writeChannel = Channel<DiskLogWrite>(
        capacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val idGenerator = AtomicLong(0L)
    private val bufferLock = Any()
    private val ringBuffer = ArrayDeque<TranslationLogEntry>(MAX_BUFFER_ENTRIES)
    private val _entries = MutableStateFlow<List<TranslationLogEntry>>(emptyList())
    val entries: StateFlow<List<TranslationLogEntry>> = _entries.asStateFlow()

    val isActive: Boolean
        get() = isDebugBuild && preferences.debugLogEnabled.get()

    init {
        if (isDebugBuild) {
            writerScope.launch {
                for (item in writeChannel) {
                    try {
                        appendLineToFile(item.fileName, item.line)
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "Translation debug log disk write failed" }
                    }
                }
            }
        }
    }

    fun debug(stage: String, pageNumber: Int? = null, message: () -> String) {
        log(TranslationLogLevel.DEBUG, stage, pageNumber, message)
    }

    fun info(stage: String, pageNumber: Int? = null, message: () -> String) {
        log(TranslationLogLevel.INFO, stage, pageNumber, message)
    }

    fun warn(stage: String, pageNumber: Int? = null, message: () -> String) {
        log(TranslationLogLevel.WARN, stage, pageNumber, message)
    }

    fun error(stage: String, pageNumber: Int? = null, message: () -> String) {
        log(TranslationLogLevel.ERROR, stage, pageNumber, message)
    }

    fun log(
        level: TranslationLogLevel,
        stage: String,
        pageNumber: Int? = null,
        message: () -> String,
    ) {
        if (!isActive) return

        val rawMessage = message()
        val sanitizedMessage = redactSecrets(rawMessage, preferences.cloudApiKey.get())
        val epochMs = nowEpochMs()
        val zonedDateTime = Instant.ofEpochMilli(epochMs).atZone(zoneId)
        val formattedTime = TIME_FORMATTER.format(zonedDateTime)
        val datePart = DATE_FORMATTER.format(zonedDateTime)

        val entry = TranslationLogEntry(
            id = idGenerator.incrementAndGet(),
            timestampMs = epochMs,
            formattedTime = formattedTime,
            level = level,
            stage = stage,
            pageNumber = pageNumber,
            message = sanitizedMessage,
        )

        synchronized(bufferLock) {
            if (ringBuffer.size >= MAX_BUFFER_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(entry)
            _entries.value = ringBuffer.toList()
        }

        val fileName = "translation-debug-$datePart.log"
        writeChannel.trySend(DiskLogWrite(fileName = fileName, line = entry.formatLine()))
    }

    fun clearLogs() {
        synchronized(bufferLock) {
            ringBuffer.clear()
            _entries.value = emptyList()
        }
    }

    fun currentLogLocationInfo(): LogLocationInfo = locationInfoProvider()

    fun currentLogLocationLabel(): String = locationInfoProvider().path

    fun formatAllEntries(): String {
        return _entries.value.joinToString("\n") { it.formatLine() }
    }

    companion object {
        const val MAX_BUFFER_ENTRIES = 400
        private const val DEFAULT_LOG_FOLDER = "translation_logs"

        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        private val BEARER_TOKEN_REGEX = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._\\-~+/=]+")
        private val SK_TOKEN_REGEX = Regex("\\bsk-[A-Za-z0-9_\\-]{6,}\\b")
        private val API_KEY_PARAM_REGEX = Regex("(?i)((?:api[-_]?key|authorization)[\"'\\s:=]+)([A-Za-z0-9._\\-]{6,})")

        internal fun redactSecrets(raw: String, configuredApiKey: String = ""): String {
            if (raw.isEmpty()) return raw
            var sanitized = raw
            val trimmedKey = configuredApiKey.trim()
            if (trimmedKey.length >= 4 && sanitized.contains(trimmedKey)) {
                sanitized = sanitized.replace(trimmedKey, "[REDACTED]")
            }
            sanitized = BEARER_TOKEN_REGEX.replace(sanitized, "$1[REDACTED]")
            sanitized = SK_TOKEN_REGEX.replace(sanitized, "sk-[REDACTED]")
            sanitized = API_KEY_PARAM_REGEX.replace(sanitized, "$1[REDACTED]")
            return sanitized
        }

        private fun defaultLogDirectory(context: Context): File {
            return context.getExternalFilesDir(DEFAULT_LOG_FOLDER)
                ?: File(context.filesDir, DEFAULT_LOG_FOLDER)
        }

        private fun resolveAndroidLogLocation(
            context: Context,
            preferences: TranslationPreferences,
        ): LogLocationInfo {
            val customUri = preferences.debugLogDirUri.get().trim()
            if (customUri.isNotEmpty()) {
                val uniFile = try {
                    UniFile.fromUri(context, customUri.toUri())
                } catch (_: Exception) {
                    null
                }
                val display = uniFile?.displayablePath?.takeIf { it.isNotBlank() } ?: customUri
                return LogLocationInfo(isCustom = true, path = display)
            }
            return LogLocationInfo(
                isCustom = false,
                path = defaultLogDirectory(context).absolutePath,
            )
        }

        private fun writeLineToAndroidStorage(
            context: Context,
            preferences: TranslationPreferences,
            fileName: String,
            line: String,
        ) {
            val customUri = preferences.debugLogDirUri.get().trim()
            if (customUri.isNotEmpty()) {
                try {
                    val treeDir = UniFile.fromUri(context, customUri.toUri())
                    val targetFile = treeDir?.findFile(fileName) ?: treeDir?.createFile(fileName)
                    if (targetFile != null) {
                        targetFile.openOutputStream(true).bufferedWriter(Charsets.UTF_8).use { writer ->
                            writer.append(line)
                            writer.newLine()
                        }
                        return
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) {
                        "Failed writing translation log to custom SAF dir, falling back to default"
                    }
                }
            }

            try {
                val dir = defaultLogDirectory(context)
                dir.mkdirs()
                FileOutputStream(File(dir, fileName), true).bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.append(line)
                    writer.newLine()
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed writing translation log to default dir" }
            }
        }
    }
}
