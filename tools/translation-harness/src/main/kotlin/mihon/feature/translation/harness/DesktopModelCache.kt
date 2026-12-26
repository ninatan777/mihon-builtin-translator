package mihon.feature.translation.harness

import mihon.feature.translation.data.model.TranslationModelId
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

class DesktopModelCache(
    val modelsDir: File,
    private val mirrorBaseUrl: String = TranslationModelId.DEFAULT_MIRROR_BASE_URL,
) {

    data class VisionModelPaths(
        val detectorFile: File,
        val ocrEncoderFile: File,
        val ocrDecoderFile: File,
        val ocrVocabFile: File,
    )

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    fun fileFor(model: TranslationModelId): File = File(modelsDir, model.localFileName)

    fun isInstalled(model: TranslationModelId): Boolean {
        val file = fileFor(model)
        if (!file.isFile) return false
        return if (model.sha256 != null) {
            file.length() == model.expectedBytes
        } else {
            file.length() > 1_000L
        }
    }

    fun ensureVisionModels(downloadIfMissing: Boolean): VisionModelPaths {
        modelsDir.mkdirs()
        val missing = TranslationModelId.M2_VISION_MODELS.filterNot(::isInstalled)
        if (missing.isNotEmpty()) {
            if (!downloadIfMissing) {
                val names = missing.joinToString(", ") { it.localFileName }
                error(
                    "Missing vision models ($names) in ${modelsDir.absolutePath}. " +
                        "Re-run with --download-models to fetch the ~184 MB pack.",
                )
            }
            println("[MODEL] Downloading ${missing.size} model file(s) into ${modelsDir.absolutePath} ...")
            for (model in missing) {
                downloadModelWithResume(model)
            }
        }

        return VisionModelPaths(
            detectorFile = fileFor(TranslationModelId.DETECTOR),
            ocrEncoderFile = fileFor(TranslationModelId.OCR_ENCODER),
            ocrDecoderFile = fileFor(TranslationModelId.OCR_DECODER),
            ocrVocabFile = fileFor(TranslationModelId.OCR_VOCAB),
        )
    }

    private fun downloadModelWithResume(model: TranslationModelId) {
        val targetFile = fileFor(model)
        val partFile = File(modelsDir, "${model.localFileName}.part")
        val url = model.resolveDownloadUrl(mirrorBaseUrl)
        val expectedMb = String.format(Locale.US, "%.2f", model.expectedBytes / (1024.0 * 1024.0))
        println("[MODEL] Fetching ${model.localFileName} (~$expectedMb MB) from $url")

        var lastError: IOException? = null
        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            try {
                streamToPartFile(url = url, partFile = partFile)
                verifyDownloadedFile(model = model, partFile = partFile)
                Files.move(
                    partFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                val finalMb = String.format(Locale.US, "%.2f", targetFile.length() / (1024.0 * 1024.0))
                println("[MODEL] Ready: ${targetFile.name} ($finalMb MB)")
                return
            } catch (e: IOException) {
                lastError = e
                println("[MODEL] Attempt $attempt/$MAX_DOWNLOAD_ATTEMPTS interrupted (${e.message}); resuming...")
                Thread.sleep(1_200L * attempt)
            }
        }
        throw IOException("Failed downloading ${model.localFileName} after $MAX_DOWNLOAD_ATTEMPTS attempts", lastError)
    }

    private fun streamToPartFile(url: String, partFile: File) {
        val existingBytes = if (partFile.isFile) partFile.length() else 0L
        val reqBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        downloadClient.newCall(reqBuilder.build()).execute().use { response ->
            if (response.code == 416 && existingBytes > 0L) {
                return
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} downloading $url")
            }
            val append = response.code == 206 && existingBytes > 0L
            val body = response.body
            FileOutputStream(partFile, append).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    private fun verifyDownloadedFile(model: TranslationModelId, partFile: File) {
        val expectedHash = model.sha256
        if (expectedHash == null) {
            if (partFile.length() < 1_000L) {
                val _ = partFile.delete()
                throw IOException("Downloaded ${model.localFileName} is unexpectedly small (${partFile.length()} B)")
            }
            return
        }
        if (partFile.length() != model.expectedBytes) {
            val actualLen = partFile.length()
            if (actualLen > model.expectedBytes) {
                val _ = partFile.delete()
            }
            throw IOException(
                "Incomplete size for ${model.localFileName}: expected ${model.expectedBytes}, got $actualLen",
            )
        }
        val actualHash = sha256Hex(partFile)
        if (!actualHash.equals(expectedHash, ignoreCase = true)) {
            val _ = partFile.delete()
            throw IOException(
                "SHA-256 mismatch for ${model.localFileName}: expected $expectedHash, got $actualHash",
            )
        }
    }

    companion object {
        private const val MAX_DOWNLOAD_ATTEMPTS = 5

        fun resolveDefaultModelsDir(cliOverride: String?): File {
            val explicit = cliOverride?.trim()?.takeIf { it.isNotEmpty() }
            if (explicit != null) return File(explicit)

            val fromEnv = System.getenv("MIHON_HARNESS_MODELS_DIR")?.trim()?.takeIf { it.isNotEmpty() }
            if (fromEnv != null) return File(fromEnv)

            return File(System.getProperty("user.home"), ".mihon-dev-harness/models")
        }

        private fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { b -> "%02x".format(b) }
        }
    }
}
