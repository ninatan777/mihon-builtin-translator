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
import kotlinx.serialization.json.jsonPrimitive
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

        val unwrapped = stripMarkdownCodeFences(rawContent)
        val element = try {
            json.parseToJsonElement(unwrapped)
        } catch (e: Exception) {
            if (isRefusalText(rawContent)) {
                return TranslationBatchResult.Failure(
                    TranslationFailure.ContentFiltered("Provider refused to translate content"),
                )
            }
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError("Failed to parse model translation JSON", e),
            )
        }

        val mapped = extractTranslationMap(element)
        if (mapped.isEmpty()) {
            if (isRefusalText(rawContent)) {
                return TranslationBatchResult.Failure(
                    TranslationFailure.ContentFiltered("Provider refused to translate content"),
                )
            }
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError("Translation JSON did not contain valid id mappings"),
            )
        }

        val filtered = mapped.filterKeys { it in expectedIds }
        if (filtered.isEmpty()) {
            return TranslationBatchResult.Failure(
                TranslationFailure.ParseError("Translated block IDs did not match requested blocks"),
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
                    val id = obj["id"]?.jsonPrimitive?.intOrNull
                        ?: obj["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: continue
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
            return match.groupValues[1].trim()
        }
        val firstBrace = trimmed.indexOfFirst { it == '{' || it == '[' }
        val lastBrace = trimmed.indexOfLast { it == '}' || it == ']' }
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1)
        }
        return trimmed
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
