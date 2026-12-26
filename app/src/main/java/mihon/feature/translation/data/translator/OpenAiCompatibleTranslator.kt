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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.translator.CloudTranslationProtocol.ChatCompletionRequest
import mihon.feature.translation.data.translator.CloudTranslationProtocol.ChatCompletionResponse
import mihon.feature.translation.data.translator.CloudTranslationProtocol.ChatMessage
import mihon.feature.translation.data.translator.CloudTranslationProtocol.ThinkingConfig
import mihon.feature.translation.domain.engine.TextTranslator
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import okhttp3.CacheControl
import okhttp3.Headers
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

    private val requestJson = CloudTranslationProtocol.requestJsonFrom(json)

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
                    content = CloudTranslationProtocol.buildSystemPrompt(context),
                ),
                ChatMessage(
                    role = "user",
                    content = CloudTranslationProtocol.buildUserPayload(activeBlocks, context, json),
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
            val classified = CloudTranslationProtocol.classifyHttpError(statusCode, responseBody, json)
            debugLogger?.warn(STAGE) {
                "HTTP $statusCode in ${elapsedMs}ms -> ${classified.javaClass.simpleName}: ${classified.message}"
            }
            return TranslationBatchResult.Failure(classified)
        }

        val elapsedMs = requestStart.elapsedNow().inWholeMilliseconds

        return CloudTranslationProtocol.parseCompletionResponse(
            responseBody = responseBody,
            expectedIds = activeBlocks.mapTo(LinkedHashSet()) { it.id },
            engineLabel = model,
            json = json,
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
                CloudTranslationProtocol.classifyHttpError(statusCode, responseBody, json)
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
            val classified = CloudTranslationProtocol.classifyHttpError(statusCode, responseBody, json)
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
        if (finishReason in CloudTranslationProtocol.CONTENT_FILTER_FINISH_REASONS) {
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

        val unwrapped = CloudTranslationProtocol.stripMarkdownCodeFences(rawContent)
        val element = try {
            json.parseToJsonElement(unwrapped)
        } catch (e: Exception) {
            if (CloudTranslationProtocol.isRefusalText(rawContent)) {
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

        internal fun buildCompletionsEndpoint(rawBaseUrl: String): String? =
            CloudTranslationProtocol.buildCompletionsEndpoint(rawBaseUrl)

        internal fun buildModelsEndpoint(baseUrl: String): String? =
            CloudTranslationProtocol.buildModelsEndpoint(baseUrl)

        internal fun resolveThinkingConfig(
            endpointUrl: String,
            model: String,
        ): ThinkingConfig? = CloudTranslationProtocol.resolveThinkingConfig(endpointUrl, model)

        internal fun stripMarkdownCodeFences(raw: String): String =
            CloudTranslationProtocol.stripMarkdownCodeFences(raw)
    }
}
