package mihon.feature.translation.data.vision

import kotlin.math.exp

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

    const val MIN_FREE_TEXT_OCR_PROB = 0.65f
    const val MIN_BUBBLE_TEXT_OCR_PROB = 0.45f
    const val HIGH_CONFIDENCE_LONG_FREE_TEXT_PROB = 0.80f
    const val MAX_LOW_CONFIDENCE_FREE_TEXT_CORE_LEN = 45
    const val MIN_HALLUCINATION_ASCII_LETTERS = 10

    private val SPECIAL_TOKEN_REGEX = Regex("^(\\[[A-Z0-9_]+]|<[^>]+>)$")
    private val MULTI_DOT_REGEX = Regex("(\\.{2,}|．{2,}|・{3,})")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val URL_HALLUCINATION_REGEX = Regex("(?i)(https?://|www\\.|[a-z0-9-]+\\.(com|jp|net|org)\\b)")

    data class TokenPrediction(
        val tokenId: Int,
        val probability: Float,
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
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false

        val minProb = if (isFreeText) MIN_FREE_TEXT_OCR_PROB else MIN_BUBBLE_TEXT_OCR_PROB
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
            if (coreLen > MAX_LOW_CONFIDENCE_FREE_TEXT_CORE_LEN && avgTokenProb < HIGH_CONFIDENCE_LONG_FREE_TEXT_PROB) {
                return true
            }
            val boxArea = boxWidth * boxHeight
            if (boxArea in 1f..3_200f && coreLen > 28 && avgTokenProb < 0.85f) {
                return true
            }
        }

        return false
    }
}
