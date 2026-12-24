package mihon.feature.translation.data.vision

/**
 * Pure JVM vocabulary parser, repetition loop stopper, and Japanese text normalizer for [OnnxMangaOcrEngine].
 */
internal object MangaOcrPostProcessor {

    const val BOS_TOKEN_ID = 2
    const val EOS_TOKEN_ID = 3
    const val LAST_SPECIAL_TOKEN_ID = 4
    const val MAX_DECODE_TOKENS = 128
    const val MAX_IDENTICAL_REPEAT = 6

    private val SPECIAL_TOKEN_REGEX = Regex("^(\\[[A-Z0-9_]+]|<[^>]+>)$")
    private val MULTI_DOT_REGEX = Regex("(\\.{2,}|．{2,}|・{3,})")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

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
}
