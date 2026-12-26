package mihon.feature.translation.data.vision

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure JVM vocabulary parser, softmax confidence gate, hallucination filter, repetition loop stopper,
 * and Japanese text normalizer for [OnnxMangaOcrEngine].
 */
internal object MangaOcrPostProcessor {

    const val BOS_TOKEN_ID = 2
    const val EOS_TOKEN_ID = 3
    const val LAST_SPECIAL_TOKEN_ID = 4
    const val MAX_DECODE_TOKENS = 128
    const val MAX_IDENTICAL_REPEAT = 6

    const val MIN_BUBBLE_TEXT_OCR_PROB = 0.45f
    const val VERY_HIGH_DET_FREE_TEXT_SCORE = 0.85f
    const val HIGH_DET_FREE_TEXT_SCORE = 0.80f
    const val MID_HIGH_DET_LARGE_FREE_TEXT_SCORE = 0.75f
    const val MID_DET_FREE_TEXT_SCORE = 0.65f
    const val MIN_HIGH_DET_FREE_TEXT_OCR_PROB = 0.65f
    const val MIN_MID_DET_FREE_TEXT_OCR_PROB = 0.80f
    const val MIN_LOW_DET_FREE_TEXT_OCR_PROB = 0.85f
    const val STRICT_LONG_FREE_TEXT_OCR_PROB = 0.88f
    const val MID_HIGH_DET_LARGE_LONG_FREE_TEXT_OCR_PROB = 0.80f
    const val HIGH_DET_LONG_FREE_TEXT_OCR_PROB = 0.78f
    const val LARGE_NARRATION_LONG_FREE_TEXT_OCR_PROB = 0.70f
    const val LARGE_NARRATION_MIN_AREA_PX = 25_000f
    const val MAX_LOW_CONFIDENCE_FREE_TEXT_CORE_LEN = 45
    const val MIN_HALLUCINATION_ASCII_LETTERS = 10

    const val LIGHT_ON_DARK_MAX_BG_LUM = 110f
    const val LIGHT_ON_DARK_MIN_INK_DELTA = 35f
    const val LOW_CONTRAST_LIGHT_BG_MIN_SPAN = 20f
    const val LOW_CONTRAST_LIGHT_BG_MAX_SPAN = 175f
    private const val NORMALIZED_PAPER_WHITE = 248f
    private const val NORMALIZED_INK_BLACK = 8f

    const val INNER_CORE_BORDER_RATIO = 0.10f
    const val MIN_INK_STD_DEV = 14f
    const val INK_CONTRAST_DELTA = 28f
    const val MIN_INK_CONTRAST_RATIO = 0.015f
    const val DARK_BG_MEAN_THRESHOLD = 45f
    const val BRIGHT_INK_THRESHOLD = 120f
    const val MIN_DARK_BG_BRIGHT_INK_RATIO = 0.015f

    private val SPECIAL_TOKEN_REGEX = Regex("^(\\[[A-Z0-9_]+]|<[^>]+>)$")
    private val MULTI_DOT_REGEX = Regex("(\\.{2,}|．{2,}|・{3,})")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val URL_HALLUCINATION_REGEX = Regex("(?i)(https?://|www\\.|[a-z0-9-]+\\.(com|jp|net|org)\\b)")

    data class TokenPrediction(
        val tokenId: Int,
        val probability: Float,
    )

    data class InkContrastMetrics(
        val mean: Float,
        val stdDev: Float,
        val contrastRatio: Float,
        val brightInkRatio: Float,
        val hasSufficientContrast: Boolean,
    )

    fun parseVocab(lines: Sequence<String>): List<String> {
        return lines.map { it.trimEnd('\r', '\n') }.toList()
    }

    /**
     * Returns true when [generatedTokens] shows an autoregressive repetition loop:
     * - strictly more than [MAX_IDENTICAL_REPEAT] identical tokens in a row, or
     * - a 2-gram repeated 4 times consecutively, or
     * - a 3-gram repeated 3 times consecutively.
     */
    fun shouldStopOnRepetition(generatedTokens: List<Int>): Boolean {
        val n = generatedTokens.size
        if (n > MAX_IDENTICAL_REPEAT) {
            val tail = generatedTokens[n - 1]
            var identical = 1
            for (i in n - 2 downTo 0) {
                if (generatedTokens[i] == tail) {
                    identical++
                    if (identical > MAX_IDENTICAL_REPEAT) return true
                } else {
                    break
                }
            }
        }

        if (hasTrailingNgramLoop(generatedTokens, ngramSize = 3, minRepeats = 3)) return true
        if (hasTrailingNgramLoop(generatedTokens, ngramSize = 2, minRepeats = 4)) return true
        return false
    }

    fun trimRepetitionTail(generatedTokens: List<Int>): List<Int> {
        if (generatedTokens.isEmpty()) return generatedTokens
        val copy = generatedTokens.toMutableList()

        // Trim > MAX_IDENTICAL_REPEAT trailing identical tokens down to at most 3 (e.g. "哈哈哈" or "！！！")
        if (copy.size > MAX_IDENTICAL_REPEAT) {
            val tail = copy.last()
            var runLength = 0
            for (i in copy.lastIndex downTo 0) {
                if (copy[i] == tail) runLength++ else break
            }
            if (runLength > MAX_IDENTICAL_REPEAT) {
                val removeCount = runLength - 3
                repeat(removeCount) { copy.removeAt(copy.lastIndex) }
            }
        }

        // Collapse trailing 3-gram or 2-gram loop back to a single occurrence
        for ((ngram, minRepeats) in listOf(3 to 3, 2 to 4)) {
            if (hasTrailingNgramLoop(copy, ngram, minRepeats)) {
                repeat(ngram * (minRepeats - 1)) {
                    copy.removeAt(copy.lastIndex)
                }
            }
        }
        return copy
    }

    private fun hasTrailingNgramLoop(tokens: List<Int>, ngramSize: Int, minRepeats: Int): Boolean {
        val totalWindow = ngramSize * minRepeats
        if (tokens.size < totalWindow) return false
        val patternStart = tokens.size - ngramSize
        for (rep in 1 until minRepeats) {
            val blockStart = tokens.size - (rep + 1) * ngramSize
            for (offset in 0 until ngramSize) {
                if (tokens[blockStart + offset] != tokens[patternStart + offset]) {
                    return false
                }
            }
        }
        return true
    }

    fun decodeTokens(tokenIds: List<Int>, vocab: List<String>): String {
        if (tokenIds.isEmpty() || vocab.isEmpty()) return ""
        val trimmedIds = trimRepetitionTail(tokenIds)
        val rawBuilder = StringBuilder(trimmedIds.size * 2)

        for (id in trimmedIds) {
            if (id == EOS_TOKEN_ID) break
            if (id <= LAST_SPECIAL_TOKEN_ID || id !in vocab.indices) continue
            val token = vocab[id]
            if (token.isEmpty() || SPECIAL_TOKEN_REGEX.matches(token)) continue
            val cleanPiece = token.removePrefix("##")
            rawBuilder.append(cleanPiece)
        }

        return normalizeJapaneseText(rawBuilder.toString())
    }

    fun normalizeJapaneseText(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw
            .replace('\u3000', ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        // Remove spaces adjacent to CJK/Japanese characters while preserving spaces between ASCII words
        val sb = StringBuilder(text.length)
        for (i in text.indices) {
            val ch = text[i]
            if (ch == ' ') {
                val prev = text.getOrNull(i - 1)
                val next = text.getOrNull(i + 1)
                if (prev != null && next != null && isAsciiWordChar(prev) && isAsciiWordChar(next)) {
                    sb.append(' ')
                }
            } else {
                sb.append(ch)
            }
        }

        text = sb.toString()
            .replace(MULTI_DOT_REGEX, "…")
            .replace("!", "！")
            .replace("?", "？")
            .trim()

        return text
    }

    private fun isAsciiWordChar(ch: Char): Boolean {
        return ch.code in 0x21..0x7E && ch.isLetterOrDigit()
    }

    /**
     * Computes the argmax token ID and its numerically stable softmax probability from a single-step [logits] vector.
     */
    fun argmaxWithSoftmaxProb(logits: FloatArray): TokenPrediction {
        if (logits.isEmpty()) return TokenPrediction(tokenId = -1, probability = 0f)

        var bestId = 0
        var maxLogit = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
            val v = logits[i]
            if (v > maxLogit) {
                maxLogit = v
                bestId = i
            }
        }
        if (!maxLogit.isFinite()) {
            return TokenPrediction(tokenId = -1, probability = 0f)
        }

        var sumExp = 0.0
        for (v in logits) {
            if (v.isFinite()) {
                sumExp += exp((v - maxLogit).toDouble())
            }
        }
        val prob = if (sumExp > 0.0) (1.0 / sumExp).toFloat().coerceIn(0f, 1f) else 0f
        return TokenPrediction(tokenId = bestId, probability = prob)
    }

    /**
     * Filters Manga-OCR hallucinations caused by non-text artwork crops (curtain folds, halftone lines, borders).
     */
    fun isLikelyHallucination(
        text: String,
        avgTokenProb: Float,
        isFreeText: Boolean,
        boxWidth: Float = 0f,
        boxHeight: Float = 0f,
        detScore: Float = 1f,
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false

        val minProb = if (isFreeText) {
            minFreeTextOcrProb(detScore)
        } else {
            MIN_BUBBLE_TEXT_OCR_PROB
        }
        if (avgTokenProb < minProb) return true

        if (URL_HALLUCINATION_REGEX.containsMatchIn(trimmed)) return true

        var coreLen = 0
        var asciiLetters = 0
        var hasAsciiUpper = false
        var hasAsciiLower = false
        var hasSlash = false

        for (ch in trimmed) {
            if (ch.isLetterOrDigit()) {
                coreLen++
            }
            when (ch) {
                in 'A'..'Z' -> {
                    asciiLetters++
                    hasAsciiUpper = true
                }
                in 'a'..'z' -> {
                    asciiLetters++
                    hasAsciiLower = true
                }
                '/' -> hasSlash = true
            }
        }

        if (isFreeText) {
            if (asciiLetters >= MIN_HALLUCINATION_ASCII_LETTERS && (hasSlash || (hasAsciiUpper && hasAsciiLower))) {
                return true
            }
            val boxArea = boxWidth * boxHeight
            val minLongProb = minLongFreeTextOcrProb(detScore = detScore, boxArea = boxArea)
            if (coreLen > MAX_LOW_CONFIDENCE_FREE_TEXT_CORE_LEN && avgTokenProb < minLongProb) {
                return true
            }
            if (boxArea in 1f..3_200f && coreLen > 28 && avgTokenProb < 0.85f) {
                return true
            }
        }

        return false
    }

    internal fun minLongFreeTextOcrProb(
        detScore: Float,
        boxArea: Float,
    ): Float {
        val isLargeBox = boxArea >= LARGE_NARRATION_MIN_AREA_PX
        return when {
            detScore >= VERY_HIGH_DET_FREE_TEXT_SCORE && (boxArea == 0f || isLargeBox) ->
                LARGE_NARRATION_LONG_FREE_TEXT_OCR_PROB
            detScore >= HIGH_DET_FREE_TEXT_SCORE ->
                HIGH_DET_LONG_FREE_TEXT_OCR_PROB
            detScore >= MID_HIGH_DET_LARGE_FREE_TEXT_SCORE && isLargeBox ->
                MID_HIGH_DET_LARGE_LONG_FREE_TEXT_OCR_PROB
            else -> STRICT_LONG_FREE_TEXT_OCR_PROB
        }
    }

    internal fun minFreeTextOcrProb(detScore: Float): Float {
        return when {
            detScore >= HIGH_DET_FREE_TEXT_SCORE -> MIN_HIGH_DET_FREE_TEXT_OCR_PROB
            detScore >= MID_DET_FREE_TEXT_SCORE -> MIN_MID_DET_FREE_TEXT_OCR_PROB
            else -> MIN_LOW_DET_FREE_TEXT_OCR_PROB
        }
    }

    /**
     * Inspects the inner 80% core (`x in 10%..90%`, `y in 10%..90%`) of a grayscale crop (`0..255` or `-1..1`)
     * so solid-black panel borders, blank margins, and edge bleed never trigger Manga-OCR's memorized blank phrase.
     */
    fun hasSufficientInkContrast(
        grayPixels224: FloatArray,
        width: Int = 224,
        height: Int = 224,
    ): Boolean {
        return analyzeInkContrast(grayPixels224, width, height).hasSufficientContrast
    }

    fun analyzeInkContrast(
        grayPixels224: FloatArray,
        width: Int = 224,
        height: Int = 224,
    ): InkContrastMetrics {
        val totalPixels = width * height
        if (width <= 0 || height <= 0 || grayPixels224.size < totalPixels) {
            return InkContrastMetrics(
                mean = 0f,
                stdDev = 0f,
                contrastRatio = 0f,
                brightInkRatio = 0f,
                hasSufficientContrast = false,
            )
        }

        val marginX = (width * INNER_CORE_BORDER_RATIO).toInt()
        val marginY = (height * INNER_CORE_BORDER_RATIO).toInt()
        val xStart = marginX.coerceIn(0, width - 1)
        val xEnd = (width - marginX).coerceIn(xStart + 1, width)
        val yStart = marginY.coerceIn(0, height - 1)
        val yEnd = (height - marginY).coerceIn(yStart + 1, height)
        val innerCount = (xEnd - xStart) * (yEnd - yStart)
        if (innerCount <= 0) {
            return InkContrastMetrics(
                mean = 0f,
                stdDev = 0f,
                contrastRatio = 0f,
                brightInkRatio = 0f,
                hasSufficientContrast = false,
            )
        }

        var minRaw = Float.POSITIVE_INFINITY
        var maxRaw = Float.NEGATIVE_INFINITY
        for (i in 0 until totalPixels) {
            val v = grayPixels224[i]
            if (v < minRaw) minRaw = v
            if (v > maxRaw) maxRaw = v
        }
        val isNormalizedSigned = minRaw < -0.01f && maxRaw <= 1.01f

        var sum = 0.0
        for (y in yStart until yEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val v = toGrayscale255(grayPixels224[rowOffset + x], isNormalizedSigned)
                sum += v.toDouble()
            }
        }
        val mean = (sum / innerCount.toDouble()).toFloat()

        var varianceSum = 0.0
        var contrastPixels = 0
        var brightPixels = 0
        for (y in yStart until yEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val v = toGrayscale255(grayPixels224[rowOffset + x], isNormalizedSigned)
                val diff = abs(v - mean)
                varianceSum += (diff * diff).toDouble()
                if (diff >= INK_CONTRAST_DELTA) {
                    contrastPixels++
                }
                if (v > BRIGHT_INK_THRESHOLD) {
                    brightPixels++
                }
            }
        }

        val stdDev = sqrt(varianceSum / innerCount.toDouble()).toFloat()
        val contrastRatio = contrastPixels.toFloat() / innerCount.toFloat()
        val brightInkRatio = brightPixels.toFloat() / innerCount.toFloat()

        val lacksDarkBgBrightStrokes = mean < DARK_BG_MEAN_THRESHOLD &&
            brightInkRatio < MIN_DARK_BG_BRIGHT_INK_RATIO
        val sufficient = stdDev >= MIN_INK_STD_DEV &&
            contrastRatio >= MIN_INK_CONTRAST_RATIO &&
            !lacksDarkBgBrightStrokes

        return InkContrastMetrics(
            mean = mean,
            stdDev = stdDev,
            contrastRatio = contrastRatio,
            brightInkRatio = brightInkRatio,
            hasSufficientContrast = sufficient,
        )
    }

    /**
     * Normalizes grayscale polarity and dynamic range (`0..255`) AFTER [analyzeInkContrast]:
     * - Light-on-dark (`bgLum < 110` and `p98 - bgLum >= 35`, e.g. white text on `#3A3A3A` dark gray):
     *   inverts and stretches `bgLum..p98` to `248..8` so Manga-OCR sees crisp black ink on white paper.
     * - Low-contrast dark-on-light (`bgLum >= 110` and `(p98 - p2) in 20..175`):
     *   stretches `p2..p98` to `0..255`.
     * - Normal high-contrast black-on-white: returned untouched without extra allocation.
     */
    fun normalizeGrayscaleForOcr(
        grayPixels: FloatArray,
        width: Int = 224,
        height: Int = 224,
    ): FloatArray {
        val total = width * height
        if (width <= 0 || height <= 0 || grayPixels.size < total) return grayPixels

        val fullHist = IntArray(256)
        val weightedBgHist = IntArray(256)
        var weightedTotal = 0
        val borderX = max(2, width / 10)
        val borderY = max(2, height / 10)

        for (y in 0 until height) {
            val rowOffset = y * width
            val isBorderY = y < borderY || y >= height - borderY
            for (x in 0 until width) {
                val bin = grayPixels[rowOffset + x].roundToInt().coerceIn(0, 255)
                fullHist[bin]++
                val isBorder = isBorderY || x < borderX || x >= width - borderX
                val w = if (isBorder) 2 else 1
                weightedBgHist[bin] += w
                weightedTotal += w
            }
        }

        val p2 = percentileFromHistogram(fullHist, total, 0.02f)
        val p98 = percentileFromHistogram(fullHist, total, 0.98f)
        val bgLum = percentileFromHistogram(weightedBgHist, weightedTotal, 0.50f)

        if (bgLum < LIGHT_ON_DARK_MAX_BG_LUM && (p98 - bgLum) >= LIGHT_ON_DARK_MIN_INK_DELTA) {
            val darkAnchor = bgLum
            val brightAnchor = max(bgLum + LIGHT_ON_DARK_MIN_INK_DELTA, p98)
            val invSpan = 1f / (brightAnchor - darkAnchor)
            val inkRange = NORMALIZED_PAPER_WHITE - NORMALIZED_INK_BLACK
            val out = FloatArray(total)
            for (i in 0 until total) {
                val t = ((grayPixels[i] - darkAnchor) * invSpan).coerceIn(0f, 1f)
                out[i] = NORMALIZED_PAPER_WHITE - t * inkRange
            }
            return out
        }

        val dynamicSpan = p98 - p2
        if (
            bgLum >= LIGHT_ON_DARK_MAX_BG_LUM &&
            dynamicSpan in LOW_CONTRAST_LIGHT_BG_MIN_SPAN..LOW_CONTRAST_LIGHT_BG_MAX_SPAN
        ) {
            val invSpan = 255f / max(1f, dynamicSpan)
            val out = FloatArray(total)
            for (i in 0 until total) {
                out[i] = ((grayPixels[i] - p2) * invSpan).coerceIn(0f, 255f)
            }
            return out
        }

        return grayPixels
    }

    private fun percentileFromHistogram(hist: IntArray, totalCount: Int, fraction: Float): Float {
        if (totalCount <= 0) return 255f
        val target = (totalCount * fraction).roundToInt().coerceIn(1, totalCount)
        var acc = 0
        for (bin in 0..255) {
            acc += hist[bin]
            if (acc >= target) return bin.toFloat()
        }
        return 255f
    }

    private fun toGrayscale255(value: Float, isNormalizedSigned: Boolean): Float {
        return if (isNormalizedSigned) {
            ((value * 0.5f + 0.5f) * 255f).coerceIn(0f, 255f)
        } else {
            value.coerceIn(0f, 255f)
        }
    }
}
