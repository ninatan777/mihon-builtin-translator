package mihon.feature.translation.data.translator

import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.model.TranslationModelId
import mihon.feature.translation.data.model.TranslationModelManager
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import org.nehuatl.llamacpp.LlamaContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal interface LlamaBackend {

    data class CompletionOutput(
        val text: String,
        val promptTokens: Long,
        val completionTokens: Long,
    )

    interface Session {
        fun complete(
            prompt: String,
            stopWords: List<String>,
            maxTokens: Int,
            threads: Int,
            shouldCancel: () -> Boolean,
        ): CompletionOutput

        fun release()
    }

    fun load(
        modelFile: File,
        nCtx: Int,
        threads: Int,
    ): Session
}

internal class LlamaNativeUnavailableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal object AndroidJniLlamaBackend : LlamaBackend {

    private val nextContextId = AtomicInteger(1)

    override fun load(
        modelFile: File,
        nCtx: Int,
        threads: Int,
    ): LlamaBackend.Session {
        if (!hasGgufHeader(modelFile)) {
            throw IllegalArgumentException("Invalid GGUF model file: ${modelFile.name}")
        }

        val pfd = ParcelFileDescriptor.open(modelFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val detachedFd = pfd.detachFd()
        val contextId = nextContextId.getAndIncrement()
        val initParams: Map<String, Any> = mapOf(
            "model" to Uri.fromFile(modelFile).toString(),
            "model_fd" to detachedFd,
            "n_ctx" to nCtx,
            "n_batch" to DEFAULT_N_BATCH,
            "n_threads" to threads,
            "n_gpu_layers" to 0,
            "use_mmap" to true,
            "use_mlock" to false,
            "embedding" to false,
            "vocab_only" to false,
        )

        val llamaContext = try {
            LlamaContext(contextId, initParams)
        } catch (err: UnsatisfiedLinkError) {
            closeDetachedFdQuietly(detachedFd)
            throw LlamaNativeUnavailableException("llama.cpp JNI library unavailable on this device", err)
        } catch (err: NoClassDefFoundError) {
            closeDetachedFdQuietly(detachedFd)
            throw LlamaNativeUnavailableException("llama.cpp native runtime failed to initialize", err)
        } catch (e: Throwable) {
            closeDetachedFdQuietly(detachedFd)
            throw e
        }

        return object : LlamaBackend.Session {
            override fun complete(
                prompt: String,
                stopWords: List<String>,
                maxTokens: Int,
                threads: Int,
                shouldCancel: () -> Boolean,
            ): LlamaBackend.CompletionOutput {
                val streamedText = StringBuilder()
                var streamedTokens = 0L
                var stopRequested = false

                llamaContext.setTokenCallback { piece ->
                    if (shouldCancel()) {
                        if (!stopRequested) {
                            stopRequested = true
                            val _ = runCatching { llamaContext.stopCompletion() }
                        }
                    } else {
                        streamedText.append(piece)
                        streamedTokens++
                    }
                }

                val completionParams: Map<String, Any> = mapOf(
                    "prompt" to prompt,
                    "n_threads" to threads,
                    "n_predict" to maxTokens,
                    "temperature" to 0.1,
                    "top_p" to 0.3,
                    "top_k" to 40,
                    "penalty_repeat" to 1.08,
                    "penalty_freq" to 0.05,
                    "stop" to stopWords,
                    "emit_partial_completion" to true,
                )

                val resultMap = try {
                    llamaContext.completion(completionParams)
                } finally {
                    val _ = runCatching { llamaContext.setTokenCallback {} }
                }

                val rawText = (resultMap["text"] as? String)?.takeIf { it.isNotEmpty() }
                    ?: (resultMap["content"] as? String)?.takeIf { it.isNotEmpty() }
                    ?: streamedText.toString()
                val promptTokens = (resultMap["tokens_evaluated"] as? Number)?.toLong() ?: 0L
                val predictedTokens = (resultMap["tokens_predicted"] as? Number)?.toLong()
                    ?.takeIf { it > 0L } ?: streamedTokens

                return LlamaBackend.CompletionOutput(
                    text = rawText,
                    promptTokens = promptTokens.coerceAtLeast(0L),
                    completionTokens = predictedTokens.coerceAtLeast(0L),
                )
            }

            override fun release() {
                val _ = runCatching { llamaContext.stopCompletion() }
                val _ = runCatching { llamaContext.release() }
            }
        }
    }

    private fun hasGgufHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return try {
            val header = ByteArray(4)
            val count = FileInputStream(file).use { it.read(header) }
            count == 4 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() &&
                header[3] == 'F'.code.toByte()
        } catch (_: Exception) {
            false
        }
    }

    private fun closeDetachedFdQuietly(fd: Int) {
        if (fd < 0) return
        val _ = runCatching {
            ParcelFileDescriptor.adoptFd(fd).close()
        }
    }

    private const val DEFAULT_N_BATCH = 512
}

/**
 * On-device `llama.cpp` + Sakura-1.5B translator with zero startup RAM footprint, lazy loading on first
 * local/fallback request, mutex-serialized inference, and automatic 60-second idle memory release.
 */
@SingleIn(AppScope::class)
class LocalLlamaTranslator internal constructor(
    private val modelManager: TranslationModelManager,
    parentScope: CoroutineScope,
    private val backend: LlamaBackend = AndroidJniLlamaBackend,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val idleUnloadTimeout: Duration = DEFAULT_IDLE_UNLOAD_TIMEOUT,
    private val debugLogger: TranslationDebugLogger? = null,
) : TextTranslator {

    constructor(
        modelManager: TranslationModelManager,
        parentScope: CoroutineScope,
        debugLogger: TranslationDebugLogger? = null,
    ) : this(
        modelManager = modelManager,
        parentScope = parentScope,
        backend = AndroidJniLlamaBackend,
        dispatcher = Dispatchers.IO,
        idleUnloadTimeout = DEFAULT_IDLE_UNLOAD_TIMEOUT,
        debugLogger = debugLogger,
    )

    data class TestLocalModelResult(
        val latencyMs: Long,
        val translatedSample: String,
    )

    private data class LoadedSession(
        val session: LlamaBackend.Session,
        val modelVersion: Long,
        val modelPath: String,
        val threads: Int,
    )

    private val engineScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + dispatcher)
    private val engineMutex = Mutex()
    private var loadedSession: LoadedSession? = null
    private var idleUnloadJob: Job? = null

    private val _isLoadedInMemory = MutableStateFlow(false)
    val isLoadedInMemory: StateFlow<Boolean> = _isLoadedInMemory.asStateFlow()

    init {
        modelManager.registerOnModelChanged { changedIds ->
            if (TranslationModelId.LOCAL_LLM_SAKURA_1_5B in changedIds) {
                engineScope.launch {
                    unloadNow()
                }
            }
        }
    }

    override suspend fun translatePage(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): TranslationBatchResult = withContext(dispatcher) {
        if (blocks.isEmpty()) {
            return@withContext TranslationBatchResult.Success(
                translations = emptyMap(),
                engineUsed = ENGINE_LABEL,
                isLocalFallback = true,
            )
        }

        if (!modelManager.isLocalLlmReady) {
            return@withContext TranslationBatchResult.Failure(
                TranslationFailure.LocalModelUnavailable(MODEL_NOT_INSTALLED_MESSAGE),
            )
        }

        engineMutex.withLock {
            cancelIdleTimerLocked()
            try {
                currentCoroutineContext().ensureActive()
                val active = getOrLoadSessionLocked()
                val translations = LinkedHashMap<Int, String>(blocks.size)
                var totalPromptTokens = 0L
                var totalCompletionTokens = 0L
                val callContext = currentCoroutineContext()

                val pageMark = TimeSource.Monotonic.markNow()
                for (block in blocks) {
                    callContext.ensureActive()
                    val srcText = block.originalText.trim()
                    if (srcText.isEmpty()) continue

                    val prompt = SakuraPromptBuilder.buildPrompt(
                        japaneseText = srcText,
                        glossary = context.glossary,
                    )
                    val blockMark = TimeSource.Monotonic.markNow()
                    val completion = active.session.complete(
                        prompt = prompt,
                        stopWords = SakuraPromptBuilder.STOP_SEQUENCES,
                        maxTokens = MAX_PREDICT_TOKENS_PER_BLOCK,
                        threads = active.threads,
                        shouldCancel = { !callContext.isActive },
                    )
                    callContext.ensureActive()

                    val cleaned = SakuraPromptBuilder.cleanOutput(completion.text)
                    if (cleaned.isNotEmpty()) {
                        translations[block.id] = cleaned
                    }
                    totalPromptTokens += completion.promptTokens
                    totalCompletionTokens += completion.completionTokens
                    debugLogger?.debug(STAGE) {
                        "Sakura block #${block.id} (${blockMark.elapsedNow().inWholeMilliseconds}ms, " +
                            "tok=${completion.promptTokens}->${completion.completionTokens}): \"$cleaned\""
                    }
                }

                if (translations.isEmpty()) {
                    return@withLock TranslationBatchResult.Failure(
                        TranslationFailure.ParseError("Local Sakura-1.5B returned empty translation"),
                    )
                }

                debugLogger?.info(STAGE) {
                    "Sakura translated ${translations.size}/${blocks.size} blocks in " +
                        "${pageMark.elapsedNow().inWholeMilliseconds}ms " +
                        "(tok=$totalPromptTokens->$totalCompletionTokens)"
                }
                TranslationBatchResult.Success(
                    translations = translations,
                    engineUsed = ENGINE_LABEL,
                    isLocalFallback = true,
                    promptTokens = totalPromptTokens,
                    completionTokens = totalCompletionTokens,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlamaNativeUnavailableException) {
                debugLogger?.error(STAGE) { "Native llama.cpp unavailable: ${e.message}" }
                unloadLocked()
                TranslationBatchResult.Failure(
                    TranslationFailure.LocalModelUnavailable(e.message ?: MODEL_NOT_INSTALLED_MESSAGE),
                )
            } catch (e: UnsatisfiedLinkError) {
                debugLogger?.error(STAGE) { "UnsatisfiedLinkError loading llama.cpp: ${e.message}" }
                unloadLocked()
                TranslationBatchResult.Failure(
                    TranslationFailure.LocalModelUnavailable("llama.cpp JNI unavailable: ${e.message}"),
                )
            } catch (e: Throwable) {
                debugLogger?.error(STAGE) {
                    "Local Sakura-1.5B inference error: ${e.javaClass.simpleName} ${e.message}"
                }
                unloadLocked()
                TranslationBatchResult.Failure(
                    TranslationFailure.Unknown(
                        message = e.message ?: "Local Sakura-1.5B inference failed",
                        cause = e,
                    ),
                )
            } finally {
                if (loadedSession != null) {
                    scheduleIdleUnloadLocked()
                }
            }
        }
    }

    suspend fun testLocalModel(): Result<TestLocalModelResult> = withContext(dispatcher) {
        if (!modelManager.isLocalLlmReady) {
            return@withContext Result.failure(
                TranslationFailure.LocalModelUnavailable(MODEL_NOT_INSTALLED_MESSAGE),
            )
        }

        val startMark = TimeSource.Monotonic.markNow()
        val sampleBlock = TextBlock(
            id = 1,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 200f,
            isVertical = true,
            originalText = TEST_SAMPLE_JAPANESE,
        )
        when (val result = translatePage(listOf(sampleBlock), TranslationContext())) {
            is TranslationBatchResult.Success -> {
                val sample = result.translations[1].orEmpty()
                Result.success(
                    TestLocalModelResult(
                        latencyMs = startMark.elapsedNow().inWholeMilliseconds,
                        translatedSample = sample,
                    ),
                )
            }
            is TranslationBatchResult.Failure -> Result.failure(result.error)
        }
    }

    suspend fun unloadNow() {
        engineMutex.withLock {
            cancelIdleTimerLocked()
            unloadLocked()
        }
    }

    private fun getOrLoadSessionLocked(): LoadedSession {
        val modelFile = modelManager.getModelFile(TranslationModelId.LOCAL_LLM_SAKURA_1_5B)
            ?: throw LlamaNativeUnavailableException(MODEL_NOT_INSTALLED_MESSAGE)
        val currentVersion = modelManager.modelVersion.value
        val existing = loadedSession
        if (existing != null &&
            existing.modelVersion == currentVersion &&
            existing.modelPath == modelFile.absolutePath
        ) {
            return existing
        }

        unloadLocked()
        val threads = min(MAX_LLAMA_THREADS, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val loadMark = TimeSource.Monotonic.markNow()
        val session = backend.load(
            modelFile = modelFile,
            nCtx = DEFAULT_CONTEXT_SIZE,
            threads = threads,
        )
        val loaded = LoadedSession(
            session = session,
            modelVersion = currentVersion,
            modelPath = modelFile.absolutePath,
            threads = threads,
        )
        loadedSession = loaded
        _isLoadedInMemory.value = true
        debugLogger?.info(STAGE) {
            "Loaded Sakura-1.5B (${modelFile.name}) in ${loadMark.elapsedNow().inWholeMilliseconds}ms " +
                "(n_ctx=$DEFAULT_CONTEXT_SIZE, threads=$threads)"
        }
        return loaded
    }

    private fun unloadLocked() {
        val existing = loadedSession
        loadedSession = null
        _isLoadedInMemory.value = false
        if (existing != null) {
            val _ = runCatching { existing.session.release() }
            debugLogger?.info(STAGE) { "Unloaded Sakura-1.5B from memory" }
        }
    }

    private fun cancelIdleTimerLocked() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
    }

    private fun scheduleIdleUnloadLocked() {
        cancelIdleTimerLocked()
        if (idleUnloadTimeout <= Duration.ZERO) return
        idleUnloadJob = engineScope.launch {
            delay(idleUnloadTimeout)
            engineMutex.withLock {
                idleUnloadJob = null
                unloadLocked()
            }
        }
    }

    companion object {
        const val ENGINE_LABEL = "Sakura-1.5B"
        const val DEFAULT_CONTEXT_SIZE = 2048
        const val MAX_PREDICT_TOKENS_PER_BLOCK = 256
        private const val MAX_LLAMA_THREADS = 4
        private const val STAGE = "LOCAL_LLM"
        private const val MODEL_NOT_INSTALLED_MESSAGE = "Local Sakura-1.5B model is not installed"
        private const val TEST_SAMPLE_JAPANESE = "先輩、今日もいい天気ですね！"
        val DEFAULT_IDLE_UNLOAD_TIMEOUT: Duration = 60.seconds
    }
}
