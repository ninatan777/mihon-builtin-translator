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
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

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
        const val DEFAULT_VARIABLE_FONT_WEIGHT = 500f

        private const val TAG_TTCF = 0x74746366L
        private const val TAG_OTTO = 0x4F54544FL
        private const val TAG_TRUE = 0x74727565L
        private const val TAG_TYP1 = 0x74797031L
        private const val TAG_SFNT_TRUETYPE = 0x00010000L
        private const val TAG_FVAR = 0x66766172L
        private const val TAG_WGHT = 0x77676874L
        private const val FIXED_16_16_SCALE = 65536f

        data class WeightAxisRange(
            val minValue: Float,
            val defaultValue: Float,
            val maxValue: Float,
        ) {
            fun clampWeight(preferredWeight: Float = DEFAULT_VARIABLE_FONT_WEIGHT): Float {
                return preferredWeight.coerceIn(minValue, maxValue)
            }
        }

        private interface BinarySliceReader {
            val length: Long
            fun readUInt16(offset: Long): Int
            fun readInt32(offset: Long): Int
            fun readUInt32(offset: Long): Long = readInt32(offset).toLong() and 0xFFFFFFFFL
        }

        private class ByteArraySliceReader(private val bytes: ByteArray) : BinarySliceReader {
            override val length: Long
                get() = bytes.size.toLong()

            override fun readUInt16(offset: Long): Int {
                val pos = offset.toInt()
                return ((bytes[pos].toInt() and 0xFF) shl 8) or
                    (bytes[pos + 1].toInt() and 0xFF)
            }

            override fun readInt32(offset: Long): Int {
                val pos = offset.toInt()
                return ((bytes[pos].toInt() and 0xFF) shl 24) or
                    ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                    (bytes[pos + 3].toInt() and 0xFF)
            }
        }

        private class RandomAccessFileSliceReader(private val raf: RandomAccessFile) : BinarySliceReader {
            override val length: Long = raf.length()

            override fun readUInt16(offset: Long): Int {
                raf.seek(offset)
                return raf.readUnsignedShort()
            }

            override fun readInt32(offset: Long): Int {
                raf.seek(offset)
                return raf.readInt()
            }
        }

        internal fun parseVariableWeightAxis(bytes: ByteArray): WeightAxisRange? {
            return try {
                parseVariableWeightAxis(ByteArraySliceReader(bytes))
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseVariableWeightAxis(file: File): WeightAxisRange? {
            if (!file.isFile || file.length() < 16L) return null
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    parseVariableWeightAxis(RandomAccessFileSliceReader(raf))
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun parseVariableWeightAxis(reader: BinarySliceReader): WeightAxisRange? {
            val totalLen = reader.length
            if (totalLen < 16L) return null

            val rootTag = reader.readUInt32(0L)
            val sfntOffset = when (rootTag) {
                TAG_TTCF -> {
                    if (totalLen < 16L) return null
                    val numFonts = reader.readUInt32(8L)
                    if (numFonts < 1L) return null
                    val firstOffset = reader.readUInt32(12L)
                    if (firstOffset < 16L || firstOffset + 12L > totalLen) return null
                    firstOffset
                }
                TAG_SFNT_TRUETYPE, TAG_OTTO, TAG_TRUE, TAG_TYP1 -> 0L
                else -> return null
            }

            val numTables = reader.readUInt16(sfntOffset + 4L)
            if (numTables !in 1..256) return null
            val dirEnd = sfntOffset + 12L + numTables.toLong() * 16L
            if (dirEnd > totalLen) return null

            var fvarOffset = -1L
            var fvarLength = 0L
            for (i in 0 until numTables) {
                val recOffset = sfntOffset + 12L + i.toLong() * 16L
                if (reader.readUInt32(recOffset) == TAG_FVAR) {
                    fvarOffset = reader.readUInt32(recOffset + 8L)
                    fvarLength = reader.readUInt32(recOffset + 12L)
                    break
                }
            }
            if (fvarOffset < 0L || fvarLength < 16L || fvarOffset + fvarLength > totalLen) {
                return null
            }

            val majorVersion = reader.readUInt16(fvarOffset)
            if (majorVersion != 1) return null
            val axesArrayOffset = reader.readUInt16(fvarOffset + 4L)
            val axisCount = reader.readUInt16(fvarOffset + 8L)
            val axisSize = reader.readUInt16(fvarOffset + 10L)
            if (axesArrayOffset < 16 || axisCount !in 1..64 || axisSize < 20) return null

            val axesEnd = fvarOffset + axesArrayOffset.toLong() + axisCount.toLong() * axisSize.toLong()
            if (axesEnd > fvarOffset + fvarLength || axesEnd > totalLen) return null

            for (i in 0 until axisCount) {
                val axisOffset = fvarOffset + axesArrayOffset.toLong() + i.toLong() * axisSize.toLong()
                if (reader.readUInt32(axisOffset) == TAG_WGHT) {
                    val minVal = reader.readInt32(axisOffset + 4L) / FIXED_16_16_SCALE
                    val defVal = reader.readInt32(axisOffset + 8L) / FIXED_16_16_SCALE
                    val maxVal = reader.readInt32(axisOffset + 12L) / FIXED_16_16_SCALE
                    if (
                        minVal.isFinite() &&
                        maxVal.isFinite() &&
                        minVal >= 1f &&
                        maxVal <= 2000f &&
                        minVal <= maxVal
                    ) {
                        return WeightAxisRange(
                            minValue = minVal,
                            defaultValue = defVal.coerceIn(minVal, maxVal),
                            maxValue = maxVal,
                        )
                    }
                }
            }
            return null
        }

        internal fun formatWeightVariationSetting(
            axisRange: WeightAxisRange,
            preferredWeight: Float = DEFAULT_VARIABLE_FONT_WEIGHT,
        ): String {
            val clamped = axisRange.clampWeight(preferredWeight)
            val roundedInt = clamped.roundToInt()
            val literal = if (abs(clamped - roundedInt.toFloat()) < 0.01f) {
                roundedInt.toString()
            } else {
                String.format(Locale.US, "%.2f", clamped)
            }
            return "'wght' $literal"
        }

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
            val weightAxis = parseVariableWeightAxis(file)
            if (weightAxis != null) {
                val variationSetting = formatWeightVariationSetting(weightAxis)
                val variableTypeface = try {
                    Typeface.Builder(file)
                        .setFontVariationSettings(variationSetting)
                        .build()
                        ?.takeIf { it !== Typeface.DEFAULT }
                } catch (_: Throwable) {
                    null
                }
                if (variableTypeface != null) return variableTypeface
            }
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
