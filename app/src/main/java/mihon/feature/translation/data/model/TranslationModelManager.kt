package mihon.feature.translation.data.model

import android.content.Context
import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@SingleIn(AppScope::class)
class TranslationModelManager(
    private val modelsDir: File,
    private val client: OkHttpClient,
    private val preferences: TranslationPreferences,
    parentScope: CoroutineScope,
    private val openUriInputStream: (String) -> InputStream?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val debugLogger: TranslationDebugLogger? = null,
    private val expectedSha256Provider: (TranslationModelId) -> String? = { it.sha256 },
) {

    constructor(
        context: Context,
        client: OkHttpClient,
        preferences: TranslationPreferences,
        parentScope: CoroutineScope,
        debugLogger: TranslationDebugLogger? = null,
    ) : this(
        modelsDir = File(context.filesDir, MODELS_DIR_NAME),
        client = client,
        preferences = preferences,
        parentScope = parentScope,
        openUriInputStream = { uriString ->
            context.contentResolver.openInputStream(uriString.toUri())
        },
        debugLogger = debugLogger,
    )

    private val managerScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + dispatcher)
    private val modelMutexes = TranslationModelId.entries.associateWith { Mutex() }
    private val activeJobs = ConcurrentHashMap<TranslationModelId, Job>()
    private var batchDownloadJob: Job? = null
    private val changeListeners = CopyOnWriteArrayList<(Set<TranslationModelId>) -> Unit>()

    private val _modelVersion = MutableStateFlow(1L)
    val modelVersion: StateFlow<Long> = _modelVersion.asStateFlow()

    private val _states = MutableStateFlow<Map<TranslationModelId, ModelInstallState>>(scanDiskStates())
    val states: StateFlow<Map<TranslationModelId, ModelInstallState>> = _states.asStateFlow()

    val isDetectorReady: Boolean
        get() = isInstalled(TranslationModelId.DETECTOR)

    val isOcrEngineReady: Boolean
        get() = isInstalled(TranslationModelId.OCR_ENCODER) &&
            isInstalled(TranslationModelId.OCR_DECODER) &&
            isInstalled(TranslationModelId.OCR_VOCAB)

    val isAllM2Installed: Boolean
        get() = TranslationModelId.M2_VISION_MODELS.all(::isInstalled)

    val isLocalLlmReady: Boolean
        get() = isInstalled(TranslationModelId.LOCAL_LLM_SAKURA_1_5B)

    fun isInstalled(id: TranslationModelId): Boolean {
        val state = _states.value[id]
        if (state !is ModelInstallState.Installed) return false
        val file = finalFile(id)
        return file.isFile && file.length() > 0L
    }

    fun getModelFile(id: TranslationModelId): File? {
        if (!isInstalled(id)) return null
        return finalFile(id).takeIf { it.isFile && it.length() > 0L }
    }

    fun registerOnModelChanged(listener: (Set<TranslationModelId>) -> Unit) {
        changeListeners.add(listener)
    }

    fun refreshStatesFromDisk() {
        _states.value = scanDiskStates()
    }

    fun downloadAllModels(): Job {
        if (batchDownloadJob?.isActive == true) return batchDownloadJob!!
        val job = managerScope.launch {
            val _ = downloadAllModelsAwait()
        }
        batchDownloadJob = job
        return job
    }

    suspend fun downloadAllModelsAwait(): Boolean {
        var allSucceeded = true
        for (id in TranslationModelId.M2_VISION_MODELS) {
            currentCoroutineContext().ensureActive()
            if (isInstalled(id)) continue
            val ok = downloadModelAwait(id)
            if (!ok) {
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    fun downloadModel(id: TranslationModelId): Job {
        activeJobs[id]?.takeIf { it.isActive }?.let { return it }
        val job = managerScope.launch {
            val _ = downloadModelAwait(id)
        }
        activeJobs[id] = job
        job.invokeOnCompletion {
            activeJobs.remove(id, job)
        }
        return job
    }

    suspend fun downloadModelAwait(id: TranslationModelId): Boolean = withContext(dispatcher) {
        val mutex = modelMutexes.getValue(id)
        mutex.withLock {
            val url = id.resolveDownloadUrl(preferences.modelMirrorBaseUrl.get())
            if (url.toHttpUrlOrNull() == null) {
                updateState(id, ModelInstallState.Error(ModelErrorKind.HTTP, detail = "Invalid mirror URL"))
                return@withLock false
            }

            modelsDir.mkdirs()
            val part = partFile(id)
            val destination = finalFile(id)

            try {
                val downloaded = executeDownloadWithAutoRetry(id, url, part)
                if (!downloaded) return@withLock false

                updateState(id, ModelInstallState.Verifying)
                currentCoroutineContext().ensureActive()

                val expectedSha = expectedSha256Provider(id)
                if (expectedSha != null) {
                    val actualSha = computeSha256Hex(part)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        debugLogger?.error(STAGE) {
                            "SHA-256 mismatch for ${id.localFileName}: expected=$expectedSha actual=$actualSha"
                        }
                        part.delete()
                        updateState(
                            id,
                            ModelInstallState.Error(
                                kind = ModelErrorKind.HASH_MISMATCH,
                                detail = actualSha.take(12),
                            ),
                        )
                        return@withLock false
                    }
                } else if (part.length() < MIN_VOCAB_BYTES) {
                    part.delete()
                    updateState(id, ModelInstallState.Error(kind = ModelErrorKind.INVALID_FILE))
                    return@withLock false
                }

                notifyModelChanging(setOf(id))
                atomicMove(part, destination)
                importedMarkerFile(id).delete()
                val finalSize = destination.length()
                updateState(id, ModelInstallState.Installed(fileSizeBytes = finalSize, importedManually = false))
                bumpVersion()
                debugLogger?.info(STAGE) { "Installed ${id.localFileName} ($finalSize bytes)" }
                true
            } catch (e: CancellationException) {
                restoreRestingState(id)
                debugLogger?.info(STAGE) {
                    "Cancelled download for ${id.localFileName} (kept .part=${part.length()}B)"
                }
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                debugLogger?.error(STAGE) { "Network error downloading ${id.localFileName}: ${e.message}" }
                updateState(id, ModelInstallState.Error(ModelErrorKind.NETWORK, detail = e.message.orEmpty()))
                false
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                debugLogger?.error(STAGE) { "Unexpected error downloading ${id.localFileName}: ${e.message}" }
                updateState(id, ModelInstallState.Error(ModelErrorKind.IO, detail = e.message.orEmpty()))
                false
            }
        }
    }

    private suspend fun executeDownloadWithAutoRetry(
        id: TranslationModelId,
        url: String,
        part: File,
    ): Boolean {
        var retryAttempt = 0
        while (true) {
            try {
                return executeDownloadWithResume(id, url, part)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (retryAttempt >= MAX_DOWNLOAD_RETRIES) {
                    throw e
                }
                retryAttempt++
                val delayMs = RETRY_BASE_DELAY_MS * retryAttempt
                val resumeBytes = if (part.isFile) part.length().coerceAtLeast(0L) else 0L
                debugLogger?.warn(STAGE) {
                    "Auto-retrying download for ${id.localFileName} " +
                        "($retryAttempt/$MAX_DOWNLOAD_RETRIES) in ${delayMs}ms " +
                        "from ${resumeBytes}B after error: ${e.message}"
                }
                delay(delayMs)
            }
        }
    }

    private suspend fun executeDownloadWithResume(
        id: TranslationModelId,
        url: String,
        part: File,
        allowRetryOn416: Boolean = true,
    ): Boolean {
        val existingBytes = if (part.isFile) part.length().coerceAtLeast(0L) else 0L
        val requestBuilder = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        debugLogger?.info(STAGE) { "Downloading ${id.localFileName} from $url (resumeFrom=$existingBytes)" }

        client.newCall(requestBuilder.build()).await().use { response ->
            val code = response.code
            if (code == 416 && existingBytes > 0L && allowRetryOn416) {
                // Server reports range not satisfiable; if .part already matches expected size, verify directly
                if (existingBytes == id.expectedBytes) {
                    return true
                }
                part.delete()
                return executeDownloadWithResume(id, url, part, allowRetryOn416 = false)
            }

            if (code !in 200..299) {
                debugLogger?.warn(STAGE) { "HTTP $code downloading ${id.localFileName}" }
                updateState(id, ModelInstallState.Error(ModelErrorKind.HTTP, httpCode = code))
                return false
            }

            val append = code == 206 && existingBytes > 0L
            val startOffset = if (append) existingBytes else 0L
            val contentLength = response.body.contentLength()
            val totalBytes = when {
                contentLength > 0L -> startOffset + contentLength
                id.expectedBytes > 0L -> id.expectedBytes
                else -> -1L
            }

            updateState(id, ModelInstallState.Downloading(downloadedBytes = startOffset, totalBytes = totalBytes))

            var written = startOffset
            var lastEmittedBytes = startOffset
            val emitStepBytes = ((totalBytes.takeIf { it > 0L } ?: 1_000_000L) / 100L).coerceAtLeast(32_768L)
            val buffer = ByteArray(BUFFER_SIZE)

            response.body.byteStream().use { input ->
                FileOutputStream(part, append).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        written += read
                        if (written - lastEmittedBytes >= emitStepBytes) {
                            lastEmittedBytes = written
                            updateState(
                                id,
                                ModelInstallState.Downloading(downloadedBytes = written, totalBytes = totalBytes),
                            )
                        }
                    }
                    output.fd.sync()
                }
            }
            updateState(id, ModelInstallState.Downloading(downloadedBytes = written, totalBytes = totalBytes))
            return true
        }
    }

    fun cancelDownload(id: TranslationModelId) {
        activeJobs.remove(id)?.cancel()
        restoreRestingState(id)
    }

    fun cancelAllDownloads() {
        batchDownloadJob?.cancel()
        batchDownloadJob = null
        val ids = activeJobs.keys.toList()
        for (id in ids) {
            activeJobs.remove(id)?.cancel()
            restoreRestingState(id)
        }
    }

    fun importModelFromUri(id: TranslationModelId, uriString: String): Job {
        cancelDownload(id)
        val job = managerScope.launch {
            val _ = importModelAwait(id) { openUriInputStream(uriString) }
        }
        activeJobs[id] = job
        job.invokeOnCompletion { activeJobs.remove(id, job) }
        return job
    }

    suspend fun importModelAwait(
        id: TranslationModelId,
        openStream: () -> InputStream?,
    ): Boolean = withContext(dispatcher) {
        cancelDownload(id)
        val mutex = modelMutexes.getValue(id)
        mutex.withLock {
            modelsDir.mkdirs()
            val tempImport = File(modelsDir, "${id.localFileName}.import.tmp")
            val destination = finalFile(id)
            try {
                updateState(id, ModelInstallState.Verifying)
                val input = openStream()
                if (input == null) {
                    updateState(id, ModelInstallState.Error(ModelErrorKind.IO))
                    return@withLock false
                }
                input.use { src ->
                    FileOutputStream(tempImport, false).use { dst ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = src.read(buffer)
                            if (n < 0) break
                            if (n > 0) dst.write(buffer, 0, n)
                        }
                        dst.fd.sync()
                    }
                }

                val minValidBytes = if (id == TranslationModelId.OCR_VOCAB) MIN_VOCAB_BYTES else MIN_ONNX_BYTES
                if (tempImport.length() < minValidBytes) {
                    tempImport.delete()
                    updateState(id, ModelInstallState.Error(ModelErrorKind.INVALID_FILE))
                    return@withLock false
                }
                if (id == TranslationModelId.LOCAL_LLM_SAKURA_1_5B && !hasGgufMagicHeader(tempImport)) {
                    tempImport.delete()
                    updateState(id, ModelInstallState.Error(ModelErrorKind.INVALID_FILE))
                    return@withLock false
                }

                notifyModelChanging(setOf(id))
                atomicMove(tempImport, destination)
                partFile(id).delete()
                importedMarkerFile(id).writeText("imported")
                val size = destination.length()
                updateState(id, ModelInstallState.Installed(fileSizeBytes = size, importedManually = true))
                bumpVersion()
                debugLogger?.info(STAGE) { "Manually imported ${id.localFileName} ($size bytes)" }
                true
            } catch (e: CancellationException) {
                tempImport.delete()
                restoreRestingState(id)
                throw e
            } catch (e: Exception) {
                tempImport.delete()
                debugLogger?.error(STAGE) { "Failed importing ${id.localFileName}: ${e.message}" }
                updateState(id, ModelInstallState.Error(ModelErrorKind.IO, detail = e.message.orEmpty()))
                false
            } finally {
                tempImport.delete()
            }
        }
    }

    suspend fun deleteModel(id: TranslationModelId) {
        withContext(dispatcher) {
            cancelDownload(id)
            val mutex = modelMutexes.getValue(id)
            mutex.withLock {
                notifyModelChanging(setOf(id))
                finalFile(id).delete()
                partFile(id).delete()
                importedMarkerFile(id).delete()
                updateState(id, ModelInstallState.NotInstalled)
                bumpVersion()
                debugLogger?.info(STAGE) { "Deleted model ${id.localFileName}" }
            }
        }
    }

    suspend fun deleteAllModels() {
        withContext(dispatcher) {
            cancelAllDownloads()
            for (id in TranslationModelId.entries) {
                deleteModel(id)
            }
        }
    }

    private fun scanDiskStates(): Map<TranslationModelId, ModelInstallState> {
        return TranslationModelId.entries.associateWith { id ->
            val file = finalFile(id)
            if (file.isFile && file.length() > 0L) {
                ModelInstallState.Installed(
                    fileSizeBytes = file.length(),
                    importedManually = importedMarkerFile(id).isFile,
                )
            } else {
                ModelInstallState.NotInstalled
            }
        }
    }

    private fun restoreRestingState(id: TranslationModelId) {
        val file = finalFile(id)
        val resting = if (file.isFile && file.length() > 0L) {
            ModelInstallState.Installed(
                fileSizeBytes = file.length(),
                importedManually = importedMarkerFile(id).isFile,
            )
        } else {
            ModelInstallState.NotInstalled
        }
        updateState(id, resting)
    }

    private fun updateState(id: TranslationModelId, state: ModelInstallState) {
        _states.update { current ->
            current + (id to state)
        }
    }

    private fun bumpVersion() {
        _modelVersion.update { it + 1L }
    }

    private fun notifyModelChanging(ids: Set<TranslationModelId>) {
        for (listener in changeListeners) {
            try {
                listener(ids)
            } catch (_: Exception) {
            }
        }
    }

    private fun finalFile(id: TranslationModelId): File = File(modelsDir, id.localFileName)

    private fun partFile(id: TranslationModelId): File = File(modelsDir, "${id.localFileName}.part")

    private fun importedMarkerFile(id: TranslationModelId): File = File(modelsDir, "${id.localFileName}.imported")

    private fun hasGgufMagicHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return try {
            val header = ByteArray(4)
            val readCount = FileInputStream(file).use { it.read(header) }
            readCount == 4 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() &&
                header[3] == 'F'.code.toByte()
        } catch (_: IOException) {
            false
        }
    }

    private suspend fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun atomicMove(from: File, to: File) {
        try {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val MODELS_DIR_NAME = "translation_models"
        const val MAX_DOWNLOAD_RETRIES = 5
        const val RETRY_BASE_DELAY_MS = 1_500L
        private const val STAGE = "MODEL"
        private const val BUFFER_SIZE = 64 * 1024
        private const val MIN_VOCAB_BYTES = 16L
        private const val MIN_ONNX_BYTES = 128L
    }
}
