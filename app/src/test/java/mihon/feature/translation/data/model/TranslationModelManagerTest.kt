package mihon.feature.translation.data.model

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationPreferences
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationModelManagerTest {

    @TempDir
    lateinit var tempDir: File

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    private fun clientWithHandler(handler: (Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
    }

    private fun binaryResponse(
        request: Request,
        code: Int,
        bytes: ByteArray,
    ): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
            .build()
    }

    @Test
    fun `resolveDownloadUrl supports default hf-mirror official HuggingFace and custom mirror`() {
        TranslationModelId.DETECTOR.resolveDownloadUrl("") shouldBe
            "https://hf-mirror.com/ogkalu/comic-text-and-bubble-detector/resolve/main/detector_int8.onnx"

        TranslationModelId.OCR_ENCODER.resolveDownloadUrl("https://huggingface.co/") shouldBe
            "https://huggingface.co/l0wgear/manga-ocr-2025-onnx/resolve/main/encoder_model.onnx"

        TranslationModelId.OCR_VOCAB.resolveDownloadUrl("https://mirror.example.com/hf/") shouldBe
            "https://mirror.example.com/hf/l0wgear/manga-ocr-2025-onnx/resolve/main/vocab.txt"
    }

    @Test
    fun `downloads verifies SHA-256 renames atomically and rejects mismatched checksum`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelsDir = File(tempDir, "models")
        val preferences = TranslationPreferences(InMemoryPreferenceStore())
        val validPayload = ByteArray(256) { (it * 7 + 3).toByte() }
        val validSha = sha256Hex(validPayload)

        var serveCorrupted = true
        val requestedUrls = mutableListOf<String>()
        val client = clientWithHandler { req ->
            requestedUrls.add(req.url.toString())
            val body = if (serveCorrupted) ByteArray(256) { 0x42 } else validPayload
            binaryResponse(req, 200, body)
        }

        val changedNotifications = mutableListOf<Set<TranslationModelId>>()
        val manager = TranslationModelManager(
            modelsDir = modelsDir,
            client = client,
            preferences = preferences,
            parentScope = backgroundScope,
            openUriInputStream = { null },
            dispatcher = dispatcher,
            expectedSha256Provider = { id ->
                if (id == TranslationModelId.DETECTOR) validSha else id.sha256
            },
        )
        manager.registerOnModelChanged { changedNotifications.add(it) }

        // First attempt returns corrupted payload -> HASH_MISMATCH and .part deleted
        manager.downloadModelAwait(TranslationModelId.DETECTOR) shouldBe false
        val failedState = manager.states.value[TranslationModelId.DETECTOR]
            .shouldBeInstanceOf<ModelInstallState.Error>()
        failedState.kind shouldBe ModelErrorKind.HASH_MISMATCH
        File(modelsDir, "detector_int8.onnx.part").exists() shouldBe false
        manager.isDetectorReady shouldBe false

        // Second attempt returns valid payload -> verified, moved atomically, marked Installed
        serveCorrupted = false
        val initialVersion = manager.modelVersion.value
        manager.downloadModelAwait(TranslationModelId.DETECTOR) shouldBe true

        val installedState = manager.states.value[TranslationModelId.DETECTOR]
            .shouldBeInstanceOf<ModelInstallState.Installed>()
        installedState.importedManually shouldBe false
        installedState.fileSizeBytes shouldBe validPayload.size.toLong()
        manager.isDetectorReady shouldBe true
        manager.modelVersion.value shouldBeGreaterThan initialVersion
        changedNotifications shouldContain setOf(TranslationModelId.DETECTOR)
        requestedUrls.first() shouldBe
            "https://hf-mirror.com/ogkalu/comic-text-and-bubble-detector/resolve/main/detector_int8.onnx"
    }

    @Test
    fun `resumes interrupted download from part file via HTTP 206 Range header`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelsDir = File(tempDir, "resume_models").apply { mkdirs() }
        val preferences = TranslationPreferences(InMemoryPreferenceStore())
        val fullVocabBytes = (0 until 40).joinToString("\n") { "tok_$it" }.encodeToByteArray()
        val splitAt = 25

        // Seed existing .part file
        val partFile = File(modelsDir, "${TranslationModelId.OCR_VOCAB.localFileName}.part")
        partFile.writeBytes(fullVocabBytes.copyOfRange(0, splitAt))

        var capturedRangeHeader: String? = null
        val client = clientWithHandler { req ->
            capturedRangeHeader = req.header("Range")
            val remaining = fullVocabBytes.copyOfRange(splitAt, fullVocabBytes.size)
            binaryResponse(req, 206, remaining)
        }

        val manager = TranslationModelManager(
            modelsDir = modelsDir,
            client = client,
            preferences = preferences,
            parentScope = backgroundScope,
            openUriInputStream = { null },
            dispatcher = dispatcher,
        )

        manager.downloadModelAwait(TranslationModelId.OCR_VOCAB) shouldBe true
        capturedRangeHeader shouldBe "bytes=$splitAt-"
        partFile.exists() shouldBe false

        val installedFile = manager.getModelFile(TranslationModelId.OCR_VOCAB)
        installedFile?.readBytes() shouldBe fullVocabBytes
    }

    @Test
    fun `SAF manual import skips strict official SHA-256 and delete triggers hot-reload listener`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelsDir = File(tempDir, "import_models")
        val preferences = TranslationPreferences(InMemoryPreferenceStore())
        // Custom quantized detector bytes that intentionally do NOT match official SHA-256
        val customModelBytes = ByteArray(512) { (it % 127).toByte() }

        val manager = TranslationModelManager(
            modelsDir = modelsDir,
            client = OkHttpClient(),
            preferences = preferences,
            parentScope = backgroundScope,
            openUriInputStream = { ByteArrayInputStream(customModelBytes) },
            dispatcher = dispatcher,
        )

        val changedEvents = mutableListOf<Set<TranslationModelId>>()
        manager.registerOnModelChanged { changedEvents.add(it) }

        val imported = manager.importModelAwait(TranslationModelId.DETECTOR) {
            ByteArrayInputStream(customModelBytes)
        }
        imported shouldBe true

        val stateAfterImport = manager.states.value[TranslationModelId.DETECTOR]
            .shouldBeInstanceOf<ModelInstallState.Installed>()
        stateAfterImport.importedManually shouldBe true
        stateAfterImport.fileSizeBytes shouldBe customModelBytes.size.toLong()
        manager.isDetectorReady shouldBe true

        val versionAfterImport = manager.modelVersion.value
        manager.deleteModel(TranslationModelId.DETECTOR)

        manager.states.value[TranslationModelId.DETECTOR] shouldBe ModelInstallState.NotInstalled
        manager.isDetectorReady shouldBe false
        manager.modelVersion.value shouldBeGreaterThan versionAfterImport
        changedEvents.size shouldBe 2
    }

    @Test
    fun `auto-retries transient mid-stream IOException and resumes from partial file via HTTP 206 Range`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelsDir = File(tempDir, "auto_retry_models")
        val preferences = TranslationPreferences(InMemoryPreferenceStore())

        // Build a 128 KB payload starting with GGUF magic bytes
        val fullPayload = ByteArray(128 * 1024) { idx ->
            when (idx) {
                0 -> 'G'.code.toByte()
                1 -> 'G'.code.toByte()
                2 -> 'U'.code.toByte()
                3 -> 'F'.code.toByte()
                else -> ((idx * 13 + 5) and 0xFF).toByte()
            }
        }
        val validSha = sha256Hex(fullPayload)
        val firstDropAt = 40 * 1024
        val secondDropAt = 90 * 1024

        val capturedRanges = mutableListOf<String?>()
        var callCount = 0

        val client = clientWithHandler { req ->
            callCount++
            val rangeHeader = req.header("Range")
            capturedRanges.add(rangeHeader)

            when (callCount) {
                1 -> {
                    val partial = fullPayload.copyOfRange(0, firstDropAt)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(abortingResponseBody(partial, fullPayload.size.toLong()))
                        .build()
                }
                2 -> {
                    val partial = fullPayload.copyOfRange(firstDropAt, secondDropAt)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .body(abortingResponseBody(partial, (fullPayload.size - firstDropAt).toLong()))
                        .build()
                }
                else -> {
                    val remaining = fullPayload.copyOfRange(secondDropAt, fullPayload.size)
                    binaryResponse(req, 206, remaining)
                }
            }
        }

        val manager = TranslationModelManager(
            modelsDir = modelsDir,
            client = client,
            preferences = preferences,
            parentScope = backgroundScope,
            openUriInputStream = { null },
            dispatcher = dispatcher,
            expectedSha256Provider = { id ->
                if (id == TranslationModelId.LOCAL_LLM_SAKURA_1_5B) validSha else id.sha256
            },
        )

        manager.downloadModelAwait(TranslationModelId.LOCAL_LLM_SAKURA_1_5B) shouldBe true
        callCount shouldBe 3
        capturedRanges shouldBe listOf(null, "bytes=$firstDropAt-", "bytes=$secondDropAt-")
        manager.isLocalLlmReady shouldBe true
        File(modelsDir, "${TranslationModelId.LOCAL_LLM_SAKURA_1_5B.localFileName}.part").exists() shouldBe false
        manager.getModelFile(TranslationModelId.LOCAL_LLM_SAKURA_1_5B)?.readBytes() shouldBe fullPayload
    }

    private fun abortingResponseBody(bytesBeforeAbort: ByteArray, advertisedContentLength: Long): ResponseBody {
        val mediaType: MediaType = "application/octet-stream".toMediaType()
        val source = object : Source {
            private var offset = 0

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (offset < bytesBeforeAbort.size) {
                    val toCopy = minOf(byteCount.toInt(), bytesBeforeAbort.size - offset)
                    sink.write(bytesBeforeAbort, offset, toCopy)
                    offset += toCopy
                    return toCopy.toLong()
                }
                throw IOException("Software caused connection abort")
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() = Unit
        }
        val buffered: BufferedSource = source.buffer()
        return object : ResponseBody() {
            override fun contentType(): MediaType = mediaType
            override fun contentLength(): Long = advertisedContentLength
            override fun source(): BufferedSource = buffered
        }
    }
}
