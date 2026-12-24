package mihon.feature.translation.data.font

import android.content.Context
import android.graphics.Typeface
import android.provider.OpenableColumns
import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * Imports, validates, and caches custom `.ttf` / `.otf` / `.ttc` comic typesetting fonts under
 * `filesDir/translation_fonts/` so [mihon.feature.translation.data.vision.CanvasTypesetter] can render translated
 * speech bubbles with user-selected typography and instant metadata-cache re-typesetting.
 */
@SingleIn(AppScope::class)
class TranslationFontManager internal constructor(
    private val fontsDir: File,
    private val preferences: TranslationPreferences,
    private val openUriInputStream: (String) -> InputStream?,
    private val resolveUriDisplayName: (String) -> String?,
    private val typefaceLoader: (File) -> Typeface?,
    private val defaultTypefaceProvider: () -> Typeface,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val debugLogger: TranslationDebugLogger? = null,
) {

    @Inject
    constructor(
        context: Context,
        preferences: TranslationPreferences,
        debugLogger: TranslationDebugLogger,
    ) : this(
        fontsDir = File(context.filesDir, FONTS_DIR_NAME),
        preferences = preferences,
        openUriInputStream = { uriString ->
            context.contentResolver.openInputStream(uriString.toUri())
        },
        resolveUriDisplayName = { uriString ->
            queryDisplayName(context, uriString)
        },
        typefaceLoader = { file ->
            loadAndroidTypeface(file)
        },
        defaultTypefaceProvider = {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        },
        debugLogger = debugLogger,
    )

    private val cacheLock = Any()
    private var cachedFileName: String? = null
    private var cachedTypeface: Typeface? = null
    private var cachedDefaultTypeface: Typeface? = null

    class InvalidFontException(message: String, cause: Throwable? = null) : IOException(message, cause)

    suspend fun importFontFromUri(uriString: String): Result<String> {
        val displayHint = resolveUriDisplayName(uriString)
            ?: uriString.substringAfterLast('/').substringAfterLast(':').takeIf { it.isNotBlank() }
        return importFontStream(displayNameHint = displayHint) {
            openUriInputStream(uriString)
        }
    }

    suspend fun importFontStream(
        displayNameHint: String?,
        openStream: () -> InputStream?,
    ): Result<String> = withContext(dispatcher) {
        fontsDir.mkdirs()
        val tempFile = File(fontsDir, "import_${UUID.randomUUID()}.tmp")
        try {
            val input = openStream()
                ?: return@withContext Result.failure(InvalidFontException("Unable to open selected font file"))

            val digest = MessageDigest.getInstance("SHA-256")
            var totalWritten = 0L

            input.use { src ->
                FileOutputStream(tempFile, false).use { dst ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = src.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        totalWritten += read
                        if (totalWritten > MAX_FONT_FILE_BYTES) {
                            throw InvalidFontException("Font file exceeds 160 MB limit")
                        }
                        digest.update(buffer, 0, read)
                        dst.write(buffer, 0, read)
                    }
                    dst.fd.sync()
                }
            }

            if (totalWritten < MIN_FONT_FILE_BYTES || !hasSupportedFontHeader(tempFile)) {
                return@withContext Result.failure(
                    InvalidFontException("Unsupported font format (expected .ttf, .otf, or .ttc)"),
                )
            }

            val loadedTypeface = try {
                typefaceLoader(tempFile)
            } catch (e: Exception) {
                return@withContext Result.failure(
                    InvalidFontException("Android failed to parse font file", e),
                )
            }
            if (loadedTypeface == null) {
                return@withContext Result.failure(
                    InvalidFontException("Invalid or corrupted font file"),
                )
            }

            val shaPrefix = digest.digest().joinToString("") { "%02x".format(it) }.take(8)
            val storedFileName = buildStoredFontFileName(displayNameHint, tempFile, shaPrefix)
            val destination = File(fontsDir, storedFileName)

            atomicMove(tempFile, destination)
            fontsDir.listFiles()?.forEach { existing ->
                if (existing.isFile && existing.name != storedFileName) {
                    val _ = existing.delete()
                }
            }

            synchronized(cacheLock) {
                cachedFileName = storedFileName
                cachedTypeface = loadedTypeface
            }
            preferences.customFontFileName.set(storedFileName)

            val cleanDisplayName = displayNameFor(storedFileName) ?: storedFileName
            debugLogger?.info(STAGE) {
                "Imported custom manga font '$cleanDisplayName' -> $storedFileName ($totalWritten bytes)"
            }
            Result.success(cleanDisplayName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvalidFontException) {
            debugLogger?.warn(STAGE) { "Rejected custom font import: ${e.message}" }
            Result.failure(e)
        } catch (e: Exception) {
            debugLogger?.error(STAGE) { "Failed importing custom font: ${e.message}" }
            Result.failure(InvalidFontException(e.message ?: "Failed to import font", e))
        } finally {
            if (tempFile.exists()) {
                val _ = tempFile.delete()
            }
        }
    }

    fun currentTypeface(): Typeface {
        val selectedName = preferences.customFontFileName.get().trim()
        if (selectedName.isEmpty()) {
            return defaultTypeface()
        }

        synchronized(cacheLock) {
            if (cachedFileName == selectedName && cachedTypeface != null) {
                return cachedTypeface!!
            }
        }

        val fontFile = File(fontsDir, selectedName)
        if (!fontFile.isFile || !hasSupportedFontHeader(fontFile)) {
            debugLogger?.warn(STAGE) { "Configured custom font '$selectedName' missing or invalid; falling back" }
            return defaultTypeface()
        }

        val loaded = try {
            typefaceLoader(fontFile)
        } catch (e: Exception) {
            debugLogger?.warn(STAGE) { "Failed loading custom font '$selectedName': ${e.message}" }
            null
        } ?: return defaultTypeface()

        synchronized(cacheLock) {
            cachedFileName = selectedName
            cachedTypeface = loaded
        }
        return loaded
    }

    fun resetToDefault() {
        preferences.customFontFileName.set("")
        synchronized(cacheLock) {
            cachedFileName = null
            cachedTypeface = null
        }
        fontsDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                val _ = file.delete()
            }
        }
        debugLogger?.info(STAGE) { "Reset custom manga font to system default" }
    }

    fun displayNameFor(storedFileName: String = preferences.customFontFileName.get()): String? {
        val trimmed = storedFileName.trim()
        if (trimmed.isEmpty()) return null
        val dotIndex = trimmed.lastIndexOf('.')
        val basePart = if (dotIndex > 0) trimmed.substring(0, dotIndex) else trimmed
        val extPart = if (dotIndex > 0) trimmed.substring(dotIndex) else ""
        val cleanBase = basePart.substringBeforeLast(HASH_DELIMITER, basePart)
        return "$cleanBase$extPart"
    }

    private fun defaultTypeface(): Typeface {
        synchronized(cacheLock) {
            val existing = cachedDefaultTypeface
            if (existing != null) return existing
            return defaultTypefaceProvider().also { cachedDefaultTypeface = it }
        }
    }

    companion object {
        const val FONTS_DIR_NAME = "translation_fonts"
        private const val STAGE = "FONT"
        private const val HASH_DELIMITER = "__"
        private const val BUFFER_SIZE = 32 * 1024
        private const val MIN_FONT_FILE_BYTES = 64L
        const val MAX_FONT_FILE_BYTES = 160L * 1024L * 1024L

        internal fun hasSupportedFontHeader(file: File): Boolean {
            if (!file.isFile || file.length() < 4L) return false
            val header = ByteArray(4)
            val count = try {
                FileInputStream(file).use { it.read(header) }
            } catch (_: IOException) {
                return false
            }
            if (count < 4) return false

            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            val b2 = header[2].toInt() and 0xFF
            val b3 = header[3].toInt() and 0xFF

            // TrueType 0x00010000
            if (b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true

            val asciiTag = String(header, Charsets.US_ASCII)
            return asciiTag == "OTTO" || asciiTag == "ttcf" || asciiTag == "true" || asciiTag == "typ1"
        }

        private fun buildStoredFontFileName(
            displayNameHint: String?,
            fontFile: File,
            shaPrefix: String,
        ): String {
            val rawName = displayNameHint
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.trim()
                .orEmpty()
            val rawDot = rawName.lastIndexOf('.')
            val rawBase = if (rawDot > 0) rawName.substring(0, rawDot) else rawName
            val rawExt = if (rawDot > 0) rawName.substring(rawDot + 1).lowercase() else ""

            val sanitizedBase = rawBase
                .replace(Regex("[^\\p{L}\\p{N}._-]+"), "_")
                .trim('_')
                .take(48)
                .ifEmpty { "custom_comic_font" }

            val ext = when {
                rawExt in setOf("ttf", "otf", "ttc") -> rawExt
                else -> inferExtensionFromHeader(fontFile)
            }
            return "$sanitizedBase$HASH_DELIMITER$shaPrefix.$ext"
        }

        private fun inferExtensionFromHeader(file: File): String {
            val header = ByteArray(4)
            val count = try {
                FileInputStream(file).use { it.read(header) }
            } catch (_: IOException) {
                0
            }
            if (count == 4) {
                when (String(header, Charsets.US_ASCII)) {
                    "OTTO" -> return "otf"
                    "ttcf" -> return "ttc"
                }
            }
            return "ttf"
        }

        private fun loadAndroidTypeface(file: File): Typeface? {
            val fromBuilder = try {
                Typeface.Builder(file).build()?.takeIf { it !== Typeface.DEFAULT }
            } catch (_: Throwable) {
                null
            }
            if (fromBuilder != null) return fromBuilder
            return Typeface.createFromFile(file)?.takeIf { it !== Typeface.DEFAULT }
        }

        private fun queryDisplayName(context: Context, uriString: String): String? {
            return try {
                context.contentResolver.query(
                    uriString.toUri(),
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) {
                        cursor.getString(index)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
            } catch (_: Exception) {
                null
            }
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
    }
}
