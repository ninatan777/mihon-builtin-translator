package mihon.feature.translation.data.translator

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.jsonMime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import mihon.feature.translation.domain.model.TranslationStyle
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

@SingleIn(AppScope::class)
class OpenAiCompatibleTranslator(
    private val client: OkHttpClient,
    private val json: Json,
    private val preferences: TranslationPreferences,
    private val debugLogger: TranslationDebugLogger? = null,
) : TextTranslator {

    private val requestJson = Json(from = json) {
        encodeDefaults = false
        explicitNulls = false
    }

    override suspend fun translatePage(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): TranslationBatchResult {
        val activeBlocks = blocks.filter { it.originalText.isNotBlank() }
        val model = preferences.cloudModel.get().trim().ifEmpty {
            TranslationPreferences.DEFAULT_CLOUD_MODEL
        }
        if (activeBlocks.isEmpty()) {
            return TranslationBatchResult.Success(emptyMap(), model)
        }

        val apiKey = preferences.cloudApiKey.get().trim()
        if (apiKey.isEmpty()) {
            debugLogger?.warn(STAGE) { "Cloud translation aborted: API key not configured" }
            return TranslationBatchResult.Failure(
                TranslationFailure.AuthError(
                    message = "Cloud API key is not configured",
                    isMissingApiKey = true,
                ),
            )
        }

        val endpointUrl = buildCompletionsEndpoint(preferences.cloudBaseUrl.get())
            ?: run {
                debugLogger?.warn(STAGE) { "Cloud translation aborted: invalid Base URL" }
                return TranslationBatchResult.Failure(
                    TranslationFailure.Unknown(
                        message = "Invalid cloud API Base URL",
                        isInvalidBaseUrl = true,
                    ),
                )
            }

        val thinkingConfig = resolveThinkingConfig(endpointUrl = endpointUrl, model = model)
        debugLogger?.info(STAGE) {
            "POST $endpointUrl model=$model blocks=${activeBlocks.size} style=${context.style} " +
                "glossary=${context.glossary.size} priorLines=${context.previousPagesContext.size} " +
                "thinking=${thinkingConfig?.type ?: "default"}"
        }
        val requestStart = TimeSource.Monotonic.markNow()

        val requestPayload = ChatCompletionRequest(
            model = model,
            temperature = 0.2,
            messages = listOf(
                ChatMessage(
                    role = "system",
                    content = buildSystemPrompt(context),
                ),
                ChatMessage(
                    role = "user",
                    content = buildUserPayload(activeBlocks, context),
                ),
            ),
            thinking = thinkingConfig,
        )

        val encodedBody = requestJson.encodeToString(requestPayload)
        val headers = Headers.Builder()
            .add("Authorization", "Bearer $apiKey")
            .add("Accept", "application/json")
            .build()

        var statusCode = 0
        var responseBody = ""
        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            val request = POST(
                url = endpointUrl,
                headers = headers,
                body = encodedBody.toRequestBody(jsonMime),
                cache = CacheControl.FORCE_NETWORK,
            )

            val responsePair = try {
                client.newCall(request).await().use { response ->
                    response.code to response.body.string()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (attempt < MAX_TRANSIENT_RETRIES) {
                    debugLogger?.warn(STAGE) {
                        "Transient network error (${e.javaClass.simpleName}: ${e.message}); " +
                            "retrying once after ${TRANSIENT_NETWORK_RETRY_DELAY_MS}ms"
                    }
                    delay(TRANSIENT_NETWORK_RETRY_DELAY_MS.milliseconds)
                    continue
                }
                val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds
                debugLogger?.error(STAGE) {
                    "Network error after ${elapsedMs}ms: ${e.javaClass.simpleName} ${e.message}"
                }
                return TranslationBatchResult.Failure(
                    TranslationFailure.NetworkError(
                        message = e.message?.takeIf { it.isNotBlank() } ?: "Network request failed",
                        cause = e,
                    ),
                )
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds
                debugLogger?.error(STAGE) { "Unexpected error after ${elapsedMs}ms: ${e.javaClass.simpleName}" }
                return TranslationBatchResult.Failure(
                    TranslationFailure.Unknown(
                        message = e.message?.takeIf { it.isNotBlank() } ?: "Unexpected translation failure",
                        cause = e,
                    ),
                )
            }

            statusCode = responsePair.first
            responseBody = responsePair.second
            if (statusCode in 200..299) {
                break
            }

            val retryDelayMs = if (attempt < MAX_TRANSIENT_RETRIES) {
                when (statusCode) {
                    429 -> RATE_LIMIT_RETRY_DELAY_MS
                    502, 503, 504 -> TRANSIENT_NETWORK_RETRY_DELAY_MS
                    else -> null
                }
            } else {
                null
            }
            if (retryDelayMs != null) {
                debugLogger?.warn(STAGE) {
                    "Transient HTTP $statusCode on attempt ${attempt + 1}; retrying once after ${retryDelayMs}ms"
                }
                delay(retryDelayMs.milliseconds)
                continue
            }

            val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds
            val classified = classifyHttpError(statusCode, responseBody)
            debugLogger?.warn(STAGE) {
                "HTTP $statusCode in ${elapsedMs}ms -> ${classified.javaClass.simpleName}: ${classified.message}"
            }
            return TranslationBatchResult.Failure(classified)
        }

        val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds

        return parseCompletionResponse(
            responseBody = responseBody,
            expectedIds = activeBlocks.mapTo(LinkedHashSet()) { it.id },
            engineLabel = model,
        ).also { parsed ->
            when (parsed) {
                is TranslationBatchResult.Success -> debugLogger?.info(STAGE) {
                    "HTTP $statusCode OK in ${elapsedMs}ms model=${parsed.engineUsed} " +
                        "translated=${parsed.translations.size}/${activeBlocks.size} " +
                        "tokens=${parsed.promptTokens}in/${parsed.completionTokens}out"
                }
                is TranslationBatchResult.Failure -> debugLogger?.warn(STAGE) {
                    "HTTP $statusCode parse/filter failure in ${elapsedMs}ms -> " +
                        "${parsed.error.javaClass.simpleName}: ${parsed.error.message}"
                }
            }
        }
    }

    suspend fun testConnection(): Result<TestConnectionResult> {
        val model = preferences.cloudModel.get().trim().ifEmpty {
            TranslationPreferences.DEFAULT_CLOUD_MODEL
        }
        val sampleBlock = TextBlock(
            id = 1,
            left = 0f,
            top = 0f,
            right = 120f,
            bottom = 48f,
            isVertical = false,
            originalText = SAMPLE_JAPANESE_GREETING,
        )
        val mark = TimeSource.Monotonic.markNow()
        val result = translatePage(
            blocks = listOf(sampleBlock),
            context = preferences.buildContext(mangaTitle = null),
        )
        val latencyMs = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1L)

        return when (result) {
            is TranslationBatchResult.Success -> {
                val sampleOutput = result.translations[sampleBlock.id]?.trim().orEmpty()
                if (sampleOutput.isEmpty()) {
                    Result.failure(TranslationFailure.ParseError("Empty sample translation received"))
                } else {
                    Result.success(
                        TestConnectionResult(
                            latencyMs = latencyMs,
                            translatedSample = sampleOutput,
                            model = result.engineUsed.ifEmpty { model },
                        ),
                    )
                }
            }
            is TranslationBatchResult.Failure -> Result.failure(result.error)
        }
    }

    /**
     * Fetches the available model IDs from `{baseUrl}/models` for the Settings model picker.
     */
    suspend fun fetchAvailableModels(
        baseUrlOverride: String? = null,
        apiKeyOverride: String? = null,
    ): Result<List<String>> {
        val rawBaseUrl = baseUrlOverride ?: preferences.cloudBaseUrl.get()
        val endpointUrl = buildModelsEndpoint(rawBaseUrl)
            ?: return Result.failure(
                TranslationFailure.Unknown(
                    message = "Invalid cloud API Base URL",
                    isInvalidBaseUrl = true,
                ),
            )

        val apiKey = (apiKeyOverride ?: preferences.cloudApiKey.get()).trim()
        val headersBuilder = Headers.Builder()
            .add("Accept", "application/json")
        if (apiKey.isNotEmpty()) {
            headersBuilder.add("Authorization", "Bearer $apiKey")
        }

        val request = GET(
            url = endpointUrl,
            headers = headersBuilder.build(),
            cache = CacheControl.FORCE_NETWORK,
        )
        debugLogger?.info(STAGE) { "GET $endpointUrl (hasKey=${apiKey.isNotEmpty()})" }
        val requestStart = TimeSource.Monotonic.markNow()

        val (statusCode, responseBody) = try {
            client.newCall(request).await().use { response ->
                response.code to response.body.string()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds
            debugLogger?.warn(STAGE) {
                "GET $endpointUrl network error after ${elapsedMs}ms: ${e.message}"
            }
            return Result.failure(
                TranslationFailure.NetworkError(
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Network request failed",
                    cause = e,
                ),
            )
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return Result.failure(
                TranslationFailure.Unknown(
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Failed fetching model list",
                    cause = e,
                ),
            )
        }

        val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds
        if (statusCode !in 200..299) {
            val failure = if ((statusCode == 401 || statusCode == 403) && apiKey.isEmpty()) {
                TranslationFailure.AuthError(
                    message = "Cloud API key is not configured",
                    isMissingApiKey = true,
                )
            } else {
                classifyHttpError(statusCode, responseBody)
            }
            debugLogger?.warn(STAGE) {
                "GET $endpointUrl HTTP $statusCode in ${elapsedMs}ms -> ${failure.message}"
            }
            return Result.failure(failure)
        }

        return parseModelsListResponse(responseBody).onSuccess { models ->
            debugLogger?.info(STAGE) {
                "GET $endpointUrl OK in ${elapsedMs}ms models=${models.size}"
            }
        }.onFailure { err ->
            debugLogger?.warn(STAGE) {
                "GET $endpointUrl parse error in ${elapsedMs}ms: ${err.message}"
            }
        }
    }

    private fun parseModelsListResponse(responseBody: String): Result<List<String>> {
        if (responseBody.isBlank()) {
            return Result.failure(TranslationFailure.ParseError("Empty /models response"))
        }
        val root = try {
            json.parseToJsonElement(responseBody)
        } catch (e: Exception) {
            return Result.failure(TranslationFailure.ParseError("Malformed /models JSON", e))
        }

        val rawList: JsonArray? = when (root) {
            is JsonObject -> (root["data"] ?: root["models"]) as? JsonArray
            is JsonArray -> root
            is JsonPrimitive -> null
        }
        if (rawList == null) {
            return Result.failure(TranslationFailure.ParseError("Missing data array in /models JSON"))
        }

        val models = rawList
            .mapNotNull { item ->
                when (item) {
                    is JsonObject -> (item["id"] ?: item["name"])
                        ?.let { it as? JsonPrimitive }
                        ?.contentOrNull
                        ?.trim()
                    is JsonPrimitive -> item.contentOrNull?.trim()
                    is JsonArray -> null
                }?.takeIf { it.isNotEmpty() }
            }
            .distinct()
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })

        return Result.success(models)
    }

    /**
     * Extracts up to [MAX_EXTRACTED_GLOSSARY_TERMS] character names, honorifics, and recurring terms
     * (`Japanese src -> Simplified Chinese dst`) for a manga from its title, synopsis, and cached dialogue lines.
     */
    suspend fun extractMangaGlossary(
        mangaTitle: String?,
        mangaDescription: String?,
        sampleLines: List<String>,
        existingGlossary: Map<String, String> = emptyMap(),
    ): Result<Map<String, String>> {
        val cleanTitle = mangaTitle?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDescription = mangaDescription
            ?.trim()
            ?.take(MAX_DESCRIPTION_CHARS)
            ?.takeIf { it.isNotEmpty() }
        val cleanSamples = sampleLines
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_GLOSSARY_SAMPLE_LINES)
        if (cleanTitle == null && cleanDescription == null && cleanSamples.isEmpty()) {
            return Result.success(emptyMap())
        }

        val apiKey = preferences.cloudApiKey.get().trim()
        if (apiKey.isEmpty()) {
            return Result.failure(
                TranslationFailure.AuthError(
                    message = "Cloud API key is not configured",
                    isMissingApiKey = true,
                ),
            )
        }

        val endpointUrl = buildCompletionsEndpoint(preferences.cloudBaseUrl.get())
            ?: return Result.failure(
                TranslationFailure.Unknown(
                    message = "Invalid cloud API Base URL",
                    isInvalidBaseUrl = true,
                ),
            )

        val model = preferences.cloudModel.get().trim().ifEmpty {
            TranslationPreferences.DEFAULT_CLOUD_MODEL
        }
        val userPayload = json.encodeToString(
            GlossaryExtractionPayload(
                mangaTitle = cleanTitle,
                mangaDescription = cleanDescription,
                sampleLines = cleanSamples.takeIf { it.isNotEmpty() },
                existingGlossary = existingGlossary.takeIf { it.isNotEmpty() },
            ),
        )
        val thinkingConfig = resolveThinkingConfig(endpointUrl = endpointUrl, model = model)
        val requestPayload = ChatCompletionRequest(
            model = model,
            temperature = 0.1,
            messages = listOf(
                ChatMessage(
                    role = "system",
                    content = buildGlossaryExtractionSystemPrompt(),
                ),
                ChatMessage(
                    role = "user",
                    content = userPayload,
                ),
            ),
            thinking = thinkingConfig,
        )

        debugLogger?.info(STAGE) {
            "POST $endpointUrl glossary-extract model=$model samples=${cleanSamples.size} " +
                "existing=${existingGlossary.size} thinking=${thinkingConfig?.type ?: "default"}"
        }
        val requestStart = TimeSource.Monotonic.markNow()
        val request = POST(
            url = endpointUrl,
            headers = Headers.Builder()
                .add("Authorization", "Bearer $apiKey")
                .add("Accept", "application/json")
                .build(),
            body = requestJson.encodeToString(requestPayload).toRequestBody(jsonMime),
            cache = CacheControl.FORCE_NETWORK,
        )

        val (statusCode, responseBody) = try {
            client.newCall(request).await().use { response ->
                response.code to response.body.string()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            return Result.failure(
                TranslationFailure.NetworkError(
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Network request failed",
                    cause = e,
                ),
            )
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return Result.failure(
                TranslationFailure.Unknown(
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Glossary extraction failed",
                    cause = e,
                ),
            )
        }

        val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds
        if (statusCode !in 200..299) {
            val classified = classifyHttpError(statusCode, responseBody)
            debugLogger?.warn(STAGE) {
                "Glossary extraction HTTP $statusCode in ${elapsedMs}ms -> ${classified.message}"
            }
            return Result.failure(classified)
        }

        return parseGlossaryExtractionResponse(responseBody).onSuccess { extracted ->
            debugLogger?.info(STAGE) {
                "Glossary extraction OK in ${elapsedMs}ms terms=${extracted.size}"
            }
        }.onFailure { err ->
            debugLogger?.warn(STAGE) {
                "Glossary extraction parse failure in ${elapsedMs}ms: ${err.message}"
            }
        }
    }

    private fun buildGlossaryExtractionSystemPrompt(): String {
        return buildString {
            append("You are a manga localization editor building a Japanese-to-Simplified-Chinese glossary. ")
            append("From the provided manga title, synopsis, and sample translated lines, extract up to ")
            append(MAX_EXTRACTED_GLOSSARY_TERMS)
            append(" recurring proper nouns, character names, honorifics, place names, or signature terms. ")
            append("Do not include ordinary everyday words or punctuation. ")
            append("Keep translations consistent with existing_glossary if provided. ")
            append("Respond ONLY with valid JSON in the exact format: ")
            append("""{"glossary":[{"src":"...","dst":"..."}]}""")
            append(" without markdown fences or commentary.")
        }
    }

    private fun parseGlossaryExtractionResponse(responseBody: String): Result<Map<String, String>> {
        if (responseBody.isBlank()) {
            return Result.failure(TranslationFailure.ContentFiltered("Empty response from provider"))
        }
        val envelope = try {
            json.decodeFromString<ChatCompletionResponse>(responseBody)
        } catch (e: Exception) {
            return Result.failure(TranslationFailure.ParseError("Malformed completion JSON", e))
        }

        val promptTokens = envelope.usage?.promptTokens?.coerceAtLeast(0L) ?: 0L
        val completionTokens = envelope.usage?.completionTokens?.coerceAtLeast(0L) ?: 0L
        if (promptTokens > 0L || completionTokens > 0L) {
            preferences.recordApiTokens(promptTokens, completionTokens)
        }

        val firstChoice = envelope.choices.firstOrNull()
            ?: return Result.failure(TranslationFailure.ContentFiltered("Provider returned no completion choices"))

        val finishReason = firstChoice.finishReason?.lowercase().orEmpty()
        if (finishReason in CONTENT_FILTER_FINISH_REASONS) {
            return Result.failure(
                TranslationFailure.ContentFiltered("Completion stopped by content filter ($finishReason)"),
            )
        }
        val message = firstChoice.message
        if (!message?.refusal.isNullOrBlank()) {
            return Result.failure(TranslationFailure.ContentFiltered(message.refusal))
        }
        val rawContent = message?.content?.trim().orEmpty()
        if (rawContent.isEmpty()) {
            return Result.failure(TranslationFailure.ContentFiltered("Provider returned empty message content"))
        }

        val unwrapped = stripMarkdownCodeFences(rawContent)
        val element = try {
            json.parseToJsonElement(unwrapped)
        } catch (e: Exception) {
            if (isRefusalText(rawContent)) {
                return Result.failure(TranslationFailure.ContentFiltered("Provider refused glossary extraction"))
            }
            return Result.failure(TranslationFailure.ParseError("Failed to parse glossary JSON", e))
        }

        val extracted = extractGlossaryEntries(element)
        return Result.success(extracted)
    }

    private fun extractGlossaryEntries(element: JsonElement): Map<String, String> {
        val result = LinkedHashMap<String, String>()

        fun putCleanPair(rawSrc: String?, rawDst: String?) {
            if (result.size >= MAX_EXTRACTED_GLOSSARY_TERMS) return
            val src = rawSrc?.replace('\n', ' ')?.replace('=', ' ')?.trim().orEmpty()
            val dst = rawDst?.replace('\n', ' ')?.trim().orEmpty()
            if (src.isNotEmpty() && dst.isNotEmpty()) {
                result[src] = dst
            }
        }

        when (element) {
            is JsonObject -> {
                val nested = element["glossary"] ?: element["terms"] ?: element["items"]
                if (nested != null) {
                    return extractGlossaryEntries(nested)
                }
                for ((k, v) in element) {
                    val dst = (v as? JsonPrimitive)?.contentOrNull
                    putCleanPair(k, dst)
                }
            }
            is JsonArray -> {
                for (item in element) {
                    if (result.size >= MAX_EXTRACTED_GLOSSARY_TERMS) break
                    val obj = item as? JsonObject ?: continue
                    val src = (obj["src"] ?: obj["source"] ?: obj["ja"] ?: obj["term"])
                        ?.let { it as? JsonPrimitive }
                        ?.contentOrNull
                    val dst = (obj["dst"] ?: obj["target"] ?: obj["zh"] ?: obj["translation"])
                        ?.let { it as? JsonPrimitive }
                        ?.contentOrNull
                    putCleanPair(src, dst)
                }
            }
            is JsonPrimitive -> Unit
        }
        return result
    }

    private fun buildSystemPrompt(context: TranslationContext): String {
        val styleInstruction = when (context.style) {
            TranslationStyle.NATURAL ->
                "Use natural, idiomatic conversational Simplified Chinese matching each character's tone and comic pacing."
            TranslationStyle.MILD_CLEAN ->
                "Use polite, mild, and family-friendly Simplified Chinese phrasing while keeping the story clear and natural."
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

    private fun buildUserPayload(blocks: List<TextBlock>, context: TranslationContext): String {
        val payload = PagePromptPayload(
            mangaTitle = context.mangaTitle?.takeIf { it.isNotBlank() },
            glossary = context.glossary.takeIf { it.isNotEmpty() },
            previousPagesContext = context.previousPagesContext.takeIf { it.isNotEmpty() },
            blocks = blocks.map { PromptBlock(id = it.id, text = it.originalText) },
        )
        return json.encodeToString(payload)
    }

    private fun classifyHttpError(statusCode: Int, body: String): TranslationFailure {
        val detail = extractApiErrorMessage(body)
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

    private fun extractApiErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val parsed = json.decodeFromString<ApiErrorEnvelope>(body)
            parsed.error?.message?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            body.trim().take(160).takeIf { it.isNotEmpty() }
        }
    }

    private fun parseCompletionResponse(
        responseBody: String,
        expectedIds: Set<Int>,
        engineLabel: String,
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

    private fun extractTranslationMap(element: JsonElement): Map<Int, String> {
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

    data class TestConnectionResult(
        val latencyMs: Long,
        val translatedSample: String,
        val model: String,
    )

    data class GlossaryMergeResult(
        val mergedRaw: String,
        val addedCount: Int,
    )

    @Serializable
    private data class GlossaryExtractionPayload(
        @SerialName("manga_title")
        val mangaTitle: String? = null,
        @SerialName("manga_description")
        val mangaDescription: String? = null,
        @SerialName("sample_lines")
        val sampleLines: List<String>? = null,
        @SerialName("existing_glossary")
        val existingGlossary: Map<String, String>? = null,
    )

    @Serializable
    internal data class ThinkingConfig(
        val type: String,
    )

    @Serializable
    private data class ChatCompletionRequest(
        val model: String,
        val messages: List<ChatMessage>,
        val temperature: Double,
        val thinking: ThinkingConfig? = null,
    )

    @Serializable
    private data class ChatMessage(
        val role: String,
        val content: String? = null,
        val refusal: String? = null,
    )

    @Serializable
    private data class PagePromptPayload(
        @SerialName("manga_title")
        val mangaTitle: String? = null,
        val glossary: Map<String, String>? = null,
        @SerialName("previous_pages_context")
        val previousPagesContext: List<String>? = null,
        val blocks: List<PromptBlock>,
    )

    @Serializable
    private data class PromptBlock(
        val id: Int,
        val text: String,
    )

    @Serializable
    private data class ChatCompletionResponse(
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
    private data class ApiErrorEnvelope(
        val error: ApiErrorBody? = null,
    ) {
        @Serializable
        data class ApiErrorBody(
            val message: String? = null,
            val type: String? = null,
            val code: String? = null,
        )
    }

    companion object {
        private const val STAGE = "CLOUD"
        private const val SAMPLE_JAPANESE_GREETING = "こんにちは、世界！"
        const val MAX_EXTRACTED_GLOSSARY_TERMS = 20
        private const val MAX_DESCRIPTION_CHARS = 1_200
        private const val MAX_GLOSSARY_SAMPLE_LINES = 30
        private const val MAX_TRANSIENT_RETRIES = 1
        internal const val TRANSIENT_NETWORK_RETRY_DELAY_MS = 600L
        internal const val RATE_LIMIT_RETRY_DELAY_MS = 1_200L

        fun mergeExtractedGlossaryIntoRaw(
            existingRaw: String,
            extracted: Map<String, String>,
        ): GlossaryMergeResult {
            if (extracted.isEmpty()) {
                return GlossaryMergeResult(mergedRaw = existingRaw, addedCount = 0)
            }
            val existingKeys = HashSet<String>()
            val keptLines = ArrayList<String>()
            for (line in existingRaw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    keptLines.add(trimmed)
                    if (!trimmed.startsWith("#")) {
                        val eqIdx = trimmed.indexOf('=')
                        if (eqIdx > 0) {
                            existingKeys.add(trimmed.substring(0, eqIdx).trim())
                        }
                    }
                }
            }

            var added = 0
            for ((src, dst) in extracted) {
                val cleanSrc = src.trim()
                val cleanDst = dst.trim()
                if (cleanSrc.isEmpty() || cleanDst.isEmpty()) continue
                if (cleanSrc !in existingKeys) {
                    keptLines.add("$cleanSrc=$cleanDst")
                    existingKeys.add(cleanSrc)
                    added++
                }
            }

            return GlossaryMergeResult(
                mergedRaw = keptLines.joinToString("\n"),
                addedCount = added,
            )
        }

        private val CONTENT_FILTER_FINISH_REASONS = setOf(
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

        internal fun buildCompletionsEndpoint(rawBaseUrl: String): String? {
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

        internal fun buildModelsEndpoint(baseUrl: String): String? {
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

        internal fun resolveThinkingConfig(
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

        internal fun stripMarkdownCodeFences(raw: String): String {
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

        private fun isContentFilterIndicator(body: String): Boolean {
            val lower = body.lowercase()
            return CONTENT_FILTER_KEYWORDS.any { it in lower }
        }

        private fun isRefusalText(content: String): Boolean {
            val lower = content.trim().lowercase()
            return REFUSAL_PREFIXES.any { lower.startsWith(it) || it in lower }
        }
    }
}
