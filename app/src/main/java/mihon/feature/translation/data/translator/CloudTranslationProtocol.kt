package mihon.feature.translation.data.translator

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import mihon.feature.translation.domain.model.TranslationStyle
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Shared pure-JVM OpenAI / DeepSeek chat-completions prompt builder, request encoder,
 * and JSON response parser used identically by Android [OpenAiCompatibleTranslator]
 * and the standalone desktop translation harness.
 */
object CloudTranslationProtocol {

    val defaultJson: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Serializable
    data class ThinkingConfig(
        val type: String,
    )

    @Serializable
    data class ChatCompletionRequest(
        val model: String,
        val messages: List<ChatMessage>,
        val temperature: Double,
        val thinking: ThinkingConfig? = null,
    )

    @Serializable
    data class ChatMessage(
        val role: String,
        val content: String? = null,
        val refusal: String? = null,
    )

    @Serializable
    data class PagePromptPayload(
        @SerialName("manga_title")
        val mangaTitle: String? = null,
        val glossary: Map<String, String>? = null,
        @SerialName("previous_pages_context")
        val previousPagesContext: List<String>? = null,
        val blocks: List<PromptBlock>,
    )

    @Serializable
    data class PromptBlock(
        val id: Int,
        val text: String,
    )

    @Serializable
    data class ChatCompletionResponse(
        val model: String? = null,
        val choices: List<Choice> = emptyList(),
        val usage: Usage? = null,
    ) {
        @Serializable
        data class Choice(
            val message: ChatMessage? = null,
            @SerialName("finish_reason")
            val finishReason: String? = null,
        )

        @Serializable
        data class Usage(
            @SerialName("prompt_tokens")
            val promptTokens: Long? = null,
            @SerialName("completion_tokens")
            val completionTokens: Long? = null,
        )
    }

    @Serializable
    data class ApiErrorEnvelope(
        val error: ApiErrorBody? = null,
    ) {
        @Serializable
        data class ApiErrorBody(
            val message: String? = null,
            val type: String? = null,
            val code: String? = null,
        )
    }

    val CONTENT_FILTER_FINISH_REASONS: Set<String> = setOf(
        "content_filter",
        "safety",
        "sensitive",
        "moderation",
    )

    private val CONTENT_FILTER_KEYWORDS = listOf(
        "content_filter",
        "content_policy",
        "content exists risk",
        "data_inspection_failed",
        "inappropriate content",
        "safety",
        "moderation",
        "sensitive",
        "content risk",
    )

    private val REFUSAL_PREFIXES = listOf(
        "i cannot",
        "i can't",
        "i am unable",
        "i'm unable",
        "i'm sorry",
        "i apologize",
        "sorry, i can",
        "as an ai",
        "抱歉",
        "对不起",
        "我无法",
        "不能翻译",
        "无法翻译",
    )

    fun requestJsonFrom(baseJson: Json = defaultJson): Json {
        return Json(from = baseJson) {
            encodeDefaults = false
            explicitNulls = false
        }
    }

    fun buildCompletionsEndpoint(rawBaseUrl: String): String? {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        return if (trimmed.endsWith("/chat/completions")) {
            trimmed
        } else {
            "$trimmed/chat/completions"
        }
    }

    fun buildModelsEndpoint(baseUrl: String): String? {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null

        val withoutCompletions = if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
            trimmed.dropLast("/chat/completions".length).trimEnd('/')
        } else {
            trimmed
        }
        return if (withoutCompletions.endsWith("/models", ignoreCase = true)) {
            withoutCompletions
        } else {
            "$withoutCompletions/models"
        }
    }

    fun resolveThinkingConfig(
        endpointUrl: String,
        model: String,
    ): ThinkingConfig? {
        val host = endpointUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return null
        val isDeepSeekHost = host == "api.deepseek.com" || host.endsWith(".deepseek.com")
        return if (isDeepSeekHost && !model.contains("reasoner", ignoreCase = true)) {
            ThinkingConfig(type = "disabled")
        } else {
            null
        }
    }

    fun buildSystemPrompt(context: TranslationContext): String {
        val styleInstruction = when (context.style) {
            TranslationStyle.NATURAL ->
                "Use natural, idiomatic conversational Simplified Chinese matching each character's " +
                    "tone and comic pacing."
            TranslationStyle.MILD_CLEAN ->
                "Use polite, mild, and family-friendly Simplified Chinese phrasing while keeping " +
                    "the story clear and natural."
        }
        return buildString {
            append("You are a professional manga translator translating from ")
            append(context.sourceLang)
            append(" to ")
            append(context.targetLang)
            append(". ")
            append(styleInstruction)
            append(
                " Input blocks come from automated manga OCR and may contain occasional visually similar " +
                    "Kanji/kana misreads (e.g. タ/夕, 味/妹, 例/姉) or missing line-break punctuation; " +
                    "cross-reference all blocks on the page and any glossary/context to infer the intended " +
                    "Japanese meaning and keep character and family names consistent across every block.",
            )
            append(
                " Translate the complete meaning directly—never emit placeholder '……' for uncertain words " +
                    "unless the Japanese source actually contains an ellipsis, and omit inline Japanese " +
                    "furigana/pronunciation parentheses attached to Kanji names instead of copying raw kana.",
            )
            if (context.previousPagesContext.isNotEmpty()) {
                append(" If previous_pages_context is present, use it only as read-only reference ")
                append("to keep pronouns, terminology, and speaker tone consistent; do not include it in output.")
            }
            append(
                " Translate every input block in blocks accurately and concisely so it fits inside its speech bubble. ",
            )
            append(
                "If an input block is already in Simplified or Traditional Chinese (not Japanese), " +
                    "return \"\" for its \"text\" so original artwork stays untouched. ",
            )
            append("Respond ONLY with valid JSON in the exact format: ")
            append("""{"translations":[{"id":0,"text":"..."}]}""")
            append(" without markdown fences or extra commentary.")
        }
    }

    fun buildUserPayload(
        blocks: List<TextBlock>,
        context: TranslationContext,
        json: Json = defaultJson,
    ): String {
        val payload = PagePromptPayload(
            mangaTitle = context.mangaTitle?.takeIf { it.isNotBlank() },
            glossary = context.glossary.takeIf { it.isNotEmpty() },
            previousPagesContext = context.previousPagesContext.takeIf { it.isNotEmpty() },
            blocks = blocks.map { PromptBlock(id = it.id, text = it.originalText) },
        )
        return json.encodeToString(payload)
    }

    fun classifyHttpError(
        statusCode: Int,
        body: String,
        json: Json = defaultJson,
    ): TranslationFailure {
        val detail = extractApiErrorMessage(body, json)
        return when {
            statusCode == 401 || statusCode == 403 ->
                TranslationFailure.AuthError(
                    message = detail ?: "Invalid or unauthorized API key (HTTP $statusCode)",
                )
            statusCode == 402 ->
                TranslationFailure.Unknown(
                    message = detail ?: "Insufficient API account balance (HTTP 402)",
                    statusCode = 402,
                )
            statusCode == 404 ->
                TranslationFailure.Unknown(
                    message = detail ?: "Model or API endpoint not found (HTTP 404)",
                    statusCode = 404,
                )
            statusCode == 429 ->
                TranslationFailure.RateLimited(
                    message = detail ?: "API rate limit exceeded, please retry shortly (HTTP 429)",
                )
            (statusCode == 400 || statusCode == 422 || statusCode == 451) && isContentFilterIndicator(body) ->
                TranslationFailure.ContentFiltered(detail ?: "Request blocked by provider content filter")
            statusCode in 500..599 ->
                TranslationFailure.NetworkError(
                    message = detail ?: "Provider server error (HTTP $statusCode)",
                    statusCode = statusCode,
                )
            else ->
                TranslationFailure.Unknown(
                    message = detail ?: "HTTP $statusCode",
                    statusCode = statusCode,
                )
        }
    }

    fun extractApiErrorMessage(
        body: String,
        json: Json = defaultJson,
    ): String? {
        if (body.isBlank()) return null
        return try {
            val parsed = json.decodeFromString<ApiErrorEnvelope>(body)
            parsed.error?.message?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            body.trim().take(160).takeIf { it.isNotEmpty() }
        }
    }

    fun parseCompletionResponse(
        responseBody: String,
        expectedIds: Set<Int>,
        engineLabel: String,
        json: Json = defaultJson,
    ): TranslationBatchResult {
        if (responseBody.isBlank()) {
            return TranslationBatchResult.Failure(
                TranslationFailure.ContentFiltered("Empty response from provider"),
            )
        }

        val envelope = try {
            json.decodeFromString<ChatCompletionResponse>(responseBody)
        } catch (e: Exception) {
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError("Malformed completion JSON", e),
            )
        }

        val firstChoice = envelope.choices.firstOrNull()
            ?: return TranslationBatchResult.Failure(
                TranslationFailure.ContentFiltered("Provider returned no completion choices"),
            )

        val finishReason = firstChoice.finishReason?.lowercase().orEmpty()
        if (finishReason in CONTENT_FILTER_FINISH_REASONS) {
            return TranslationBatchResult.Failure(
                TranslationFailure.ContentFiltered("Completion stopped by content filter ($finishReason)"),
            )
        }

        val message = firstChoice.message
        if (!message?.refusal.isNullOrBlank()) {
            return TranslationBatchResult.Failure(
                TranslationFailure.ContentFiltered(message.refusal),
            )
        }

        val rawContent = message?.content?.trim().orEmpty()
        if (rawContent.isEmpty()) {
            return TranslationBatchResult.Failure(
                TranslationFailure.ContentFiltered("Provider returned empty message content"),
            )
        }

        val candidates = extractCandidateJsonPayloads(rawContent)
        var parsedAnyJson = false
        var lastParseError: Exception? = null
        var filtered: Map<Int, String>? = null

        for (candidate in candidates) {
            val element = try {
                json.parseToJsonElement(candidate)
            } catch (e: Exception) {
                lastParseError = e
                continue
            }
            parsedAnyJson = true
            val extracted = extractTranslationMap(element)
            if (extracted.isEmpty()) continue

            // A partial example can precede the answer. Never combine IDs from separate candidates.
            filtered = extracted.filterKeys { it in expectedIds }
            if (filtered.size == expectedIds.size) break
        }

        if (!parsedAnyJson) {
            if (isRefusalText(rawContent)) {
                return TranslationBatchResult.Failure(
                    TranslationFailure.ContentFiltered("Provider refused to translate content"),
                )
            }
            val snippet = summarizeRawSnippet(rawContent)
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError(
                    message = "Failed to parse model translation JSON (raw: $snippet)",
                    cause = lastParseError,
                ),
            )
        }

        if (filtered == null) {
            if (isRefusalText(rawContent)) {
                return TranslationBatchResult.Failure(
                    TranslationFailure.ContentFiltered("Provider refused to translate content"),
                )
            }
            val snippet = summarizeRawSnippet(rawContent)
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError(
                    "Translation JSON did not contain valid id mappings (raw: $snippet)",
                ),
            )
        }

        if (filtered.isEmpty() || filtered.size != expectedIds.size) {
            val snippet = summarizeRawSnippet(rawContent)
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError(
                    "Translated block IDs did not match requested blocks (raw: $snippet)",
                ),
            )
        }

        return TranslationBatchResult.Success(
            translations = filtered,
            engineUsed = envelope.model?.takeIf { it.isNotBlank() } ?: engineLabel,
            isLocalFallback = false,
            promptTokens = envelope.usage?.promptTokens?.coerceAtLeast(0L) ?: 0L,
            completionTokens = envelope.usage?.completionTokens?.coerceAtLeast(0L) ?: 0L,
        )
    }

    fun extractTranslationMap(element: JsonElement): Map<Int, String> {
        val result = LinkedHashMap<Int, String>()
        when (element) {
            is JsonObject -> {
                val translationsEntry = element["translations"] ?: element["blocks"] ?: element["items"]
                if (translationsEntry != null) {
                    result.putAll(extractTranslationMap(translationsEntry))
                } else {
                    for ((key, value) in element) {
                        val id = key.toIntOrNull() ?: continue
                        val text = (value as? JsonPrimitive)
                            ?.takeIf { it !is JsonNull }
                            ?.contentOrNull
                            ?.trim()
                        if (text != null) {
                            result[id] = text
                        }
                    }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    val obj = item as? JsonObject ?: continue
                    val idValue = obj["id"] as? JsonPrimitive ?: continue
                    val id = idValue.intOrNull ?: idValue.contentOrNull?.toIntOrNull() ?: continue
                    val text = (
                        obj["text"]
                            ?: obj["translation"]
                            ?: obj["translated_text"]
                            ?: obj["translatedText"]
                        )
                        ?.let { it as? JsonPrimitive }
                        ?.takeIf { it !is JsonNull }
                        ?.contentOrNull
                        ?.trim()
                    if (text != null) {
                        result[id] = text
                    }
                }
            }
            is JsonPrimitive -> Unit
        }
        return result
    }

    fun stripMarkdownCodeFences(raw: String): String {
        val trimmed = raw.trim()
        val fenceRegex = Regex("```(?:json|JSON)?\\s*([\\s\\S]*?)\\s*```")
        val match = fenceRegex.find(trimmed)
        if (match != null) {
            val fenced = match.groupValues[1].trim()
            if (fenced.isNotEmpty()) return fenced
        }
        findOutermostBalancedJsonObject(trimmed)?.let { return it }
        findOutermostBalancedJsonArray(trimmed)?.let { return it }
        return trimmed
    }

    internal fun extractCandidateJsonPayloads(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val candidates = LinkedHashSet<String>(6)
        val stripped = stripMarkdownCodeFences(trimmed)
        candidates.add(stripped)
        candidates.add(repairUnescapedInnerQuotes(stripped))
        findOutermostBalancedJsonObject(trimmed)?.let { outer ->
            candidates.add(outer)
            candidates.add(repairUnescapedInnerQuotes(outer))
        }
        val repairedFull = repairUnescapedInnerQuotes(trimmed)
        findOutermostBalancedJsonObject(repairedFull)?.let(candidates::add)
        findOutermostBalancedJsonArray(trimmed)?.let { arr ->
            candidates.add(arr)
            candidates.add(repairUnescapedInnerQuotes(arr))
        }
        candidates.add(trimmed)
        return candidates.toList()
    }

    /**
     * Repairs unescaped ASCII double quotes, literal newlines inside JSON string values, and stray
     * trailing quotes emitted right after unquoted numeric literals (e.g. `{"id":12","text":"3/35"}`),
     * while leaving valid JSON (including quoted string IDs `"id":"12"` and empty strings `""`) untouched.
     */
    internal fun repairUnescapedInnerQuotes(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length + 16)
        var inString = false
        var escaped = false

        for (i in input.indices) {
            val ch = input[i]
            if (!inString) {
                if (ch == '"') {
                    if (isStrayQuoteAfterUnquotedNumber(input, i)) {
                        continue
                    }
                    sb.append(ch)
                    inString = true
                } else {
                    sb.append(ch)
                }
                continue
            }

            if (escaped) {
                sb.append(ch)
                escaped = false
                continue
            }

            when (ch) {
                '\\' -> {
                    sb.append(ch)
                    escaped = true
                }
                '\r' -> Unit
                '\n' -> sb.append("\\n")
                '"' -> {
                    if (isLikelyJsonStringClosingQuote(input, i)) {
                        sb.append('"')
                        inString = false
                    } else {
                        sb.append("\\\"")
                    }
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun isStrayQuoteAfterUnquotedNumber(text: String, quoteIndex: Int): Boolean {
        var prev = quoteIndex - 1
        while (prev >= 0 && text[prev].isWhitespace()) {
            prev--
        }
        if (prev < 0 || text[prev] !in '0'..'9') return false

        var numStart = prev
        while (
            numStart > 0 &&
            (text[numStart - 1] in '0'..'9' || text[numStart - 1] == '.' || text[numStart - 1] == '-')
        ) {
            numStart--
        }
        var beforeNum = numStart - 1
        while (beforeNum >= 0 && text[beforeNum].isWhitespace()) {
            beforeNum--
        }
        if (beforeNum < 0 || (text[beforeNum] != ':' && text[beforeNum] != '[' && text[beforeNum] != ',')) {
            return false
        }

        var next = quoteIndex + 1
        while (next < text.length && text[next].isWhitespace()) {
            next++
        }
        if (next >= text.length) return true
        val nextCh = text[next]
        return nextCh == ',' || nextCh == '}' || nextCh == ']'
    }

    private fun isLikelyJsonStringClosingQuote(text: String, quoteIndex: Int): Boolean {
        var j = quoteIndex + 1
        while (j < text.length && text[j].isWhitespace()) {
            j++
        }
        if (j >= text.length) return true
        return when (text[j]) {
            ':', '}', ']' -> true
            ',' -> {
                var k = j + 1
                while (k < text.length && text[k].isWhitespace()) {
                    k++
                }
                if (k >= text.length) {
                    true
                } else {
                    val afterComma = text[k]
                    afterComma == '"' || afterComma == '{' || afterComma == '[' ||
                        afterComma == '}' || afterComma == ']' ||
                        afterComma in '0'..'9' || afterComma == '-'
                }
            }
            else -> false
        }
    }

    private fun findOutermostBalancedJsonObject(text: String): String? {
        val firstObj = text.indexOf('{')
        if (firstObj < 0) return null
        val lastObj = text.lastIndexOf('}')
        if (lastObj <= firstObj) return null
        val outerSlice = text.substring(firstObj, lastObj + 1)
        return findFirstBalancedBlock(outerSlice, '{', '}') ?: outerSlice
    }

    private fun findOutermostBalancedJsonArray(text: String): String? {
        val firstArr = text.indexOf('[')
        if (firstArr < 0) return null
        val lastArr = text.lastIndexOf(']')
        if (lastArr <= firstArr) return null
        return findFirstBalancedBlock(text.substring(firstArr, lastArr + 1), '[', ']')
    }

    private fun findFirstBalancedBlock(
        slice: String,
        openChar: Char,
        closeChar: Char,
    ): String? {
        var depth = 0
        var startIdx = -1
        var inString = false
        var escaped = false

        for (i in slice.indices) {
            val ch = slice[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inString) {
                when (ch) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                openChar -> {
                    if (depth == 0) startIdx = i
                    depth++
                }
                closeChar -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && startIdx >= 0) {
                            return slice.substring(startIdx, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    internal fun summarizeRawSnippet(raw: String, maxChars: Int = 180): String {
        val singleLine = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (singleLine.length <= maxChars) {
            singleLine
        } else {
            "${singleLine.take(maxChars)}…"
        }
    }

    fun isContentFilterIndicator(body: String): Boolean {
        val lower = body.lowercase()
        return CONTENT_FILTER_KEYWORDS.any { it in lower }
    }

    fun isRefusalText(content: String): Boolean {
        val lower = content.trim().lowercase()
        return REFUSAL_PREFIXES.any { lower.startsWith(it) || it in lower }
    }
}
