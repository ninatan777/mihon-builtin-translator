package mihon.feature.translation.data.translator

/**
 * Pure JVM ChatML prompt builder and output sanitizer for Sakura-1.5B-Qwen2.5-v1.0.
 */
internal object SakuraPromptBuilder {

    const val SYSTEM_PROMPT =
        "你是一个轻小说翻译模型，可以流畅通顺地以日本轻小说的风格将日文翻译成简体中文，" +
            "并联系上下文正确使用人称代词，不擅自添加原文中没有的代词。"

    private const val USER_PREFIX_NO_GLOSSARY = "将下面的日文文本翻译成中文："
    private const val GLOSSARY_HEADER = "根据以下术语表（可以为空）：\n"

    val STOP_SEQUENCES: List<String> = listOf(
        "<|im_end|>",
        "<|endoftext|>",
        "<|im_start|>",
    )

    private val STRIP_OUTPUT_PREFIXES = listOf(
        "将下面的日文文本翻译成中文：",
        "中文翻译：",
        "译文：",
        "翻译：",
    )

    private val MULTI_NEWLINE_REGEX = Regex("\\n{2,}")

    fun buildPrompt(
        japaneseText: String,
        glossary: Map<String, String> = emptyMap(),
    ): String {
        val cleanSource = japaneseText.trim()
        val matchedGlossaryLines = selectRelevantGlossary(cleanSource, glossary)

        val userContent = buildString {
            if (matchedGlossaryLines.isNotEmpty()) {
                append(GLOSSARY_HEADER)
                for ((src, dst) in matchedGlossaryLines) {
                    append(src)
                    append("->")
                    append(dst)
                    append('\n')
                }
            }
            append(USER_PREFIX_NO_GLOSSARY)
            append(cleanSource)
        }

        return buildString(SYSTEM_PROMPT.length + userContent.length + 96) {
            append("<|im_start|>system\n")
            append(SYSTEM_PROMPT)
            append("<|im_end|>\n")
            append("<|im_start|>user\n")
            append(userContent)
            append("<|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }

    fun cleanOutput(rawOutput: String): String {
        if (rawOutput.isBlank()) return ""

        var text = rawOutput
        for (stopTag in STOP_SEQUENCES) {
            val stopIdx = text.indexOf(stopTag)
            if (stopIdx >= 0) {
                text = text.substring(0, stopIdx)
            }
        }

        text = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()

        for (prefix in STRIP_OUTPUT_PREFIXES) {
            if (text.startsWith(prefix)) {
                text = text.removePrefix(prefix).trim()
            }
        }

        return text
            .replace(MULTI_NEWLINE_REGEX, "\n")
            .trim()
    }

    private fun selectRelevantGlossary(
        japaneseText: String,
        glossary: Map<String, String>,
    ): List<Pair<String, String>> {
        if (glossary.isEmpty() || japaneseText.isEmpty()) return emptyList()
        val matched = ArrayList<Pair<String, String>>()
        for ((rawSrc, rawDst) in glossary) {
            val src = rawSrc.trim()
            val dst = rawDst.trim()
            if (src.isEmpty() || dst.isEmpty()) continue
            if (japaneseText.contains(src)) {
                matched.add(src to dst)
            }
        }
        return matched
    }
}
