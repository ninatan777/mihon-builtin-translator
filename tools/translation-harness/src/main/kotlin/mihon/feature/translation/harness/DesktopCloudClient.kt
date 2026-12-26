package mihon.feature.translation.harness

import kotlinx.coroutines.delay
import mihon.feature.translation.data.translator.CloudTranslationProtocol
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Desktop Cloud LLM client sharing [CloudTranslationProtocol] 1-to-1 with Android.
 * Never logs, prints, or persists the API key value.
 */
class DesktopCloudClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val model: String = DEFAULT_MODEL,
    private val apiKeyEnvName: String = DEFAULT_API_KEY_ENV,
) {

    data class CloudCallOutcome(
        val batchResult: TranslationBatchResult,
        val endpointUrl: String,
        val thinkingMode: String,
        val elapsedMs: Long,
        val attempts: Int,
    )

    private val json = CloudTranslationProtocol.defaultJson
    private val requestJson = CloudTranslationProtocol.requestJsonFrom(json)
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun translateBlocks(
        blocks: List<TextBlock>,
        context: TranslationContext,
    ): CloudCallOutcome {
        val endpointUrl = CloudTranslationProtocol.buildCompletionsEndpoint(baseUrl)
            ?: return CloudCallOutcome(
                batchResult = TranslationBatchResult.Failure(
                    TranslationFailure.Unknown(
                        message = "Invalid --base-url: $baseUrl",
                        isInvalidBaseUrl = true,
                    ),
                ),
                endpointUrl = baseUrl,
                thinkingMode = "default",
                elapsedMs = 0L,
                attempts = 0,
            )

        val thinkingConfig = CloudTranslationProtocol.resolveThinkingConfig(endpointUrl, model)
        val thinkingLabel = thinkingConfig?.type ?: "default"

        val activeBlocks = blocks.filter { it.originalText.isNotBlank() }
        if (activeBlocks.isEmpty()) {
            return CloudCallOutcome(
                batchResult = TranslationBatchResult.Success(emptyMap(), model),
                endpointUrl = endpointUrl,
                thinkingMode = thinkingLabel,
                elapsedMs = 0L,
                attempts = 0,
            )
        }

        val apiKey = resolveApiKeyFromEnv(apiKeyEnvName)
        if (apiKey.isEmpty()) {
            return CloudCallOutcome(
                batchResult = TranslationBatchResult.Failure(
                    TranslationFailure.AuthError(
                        message = "Environment variable $apiKeyEnvName is not set or blank",
                        isMissingApiKey = true,
                    ),
                ),
                endpointUrl = endpointUrl,
                thinkingMode = thinkingLabel,
                elapsedMs = 0L,
                attempts = 0,
            )
        }

        val payload = CloudTranslationProtocol.ChatCompletionRequest(
            model = model,
            temperature = 0.2,
            messages = listOf(
                CloudTranslationProtocol.ChatMessage(
                    role = "system",
                    content = CloudTranslationProtocol.buildSystemPrompt(context),
                ),
                CloudTranslationProtocol.ChatMessage(
                    role = "user",
                    content = CloudTranslationProtocol.buildUserPayload(activeBlocks, context, json),
                ),
            ),
            thinking = thinkingConfig,
        )
        val encodedBody = requestJson.encodeToString(payload)
        val startMark = TimeSource.Monotonic.markNow()

        var statusCode = 0
        var responseBody = ""
        var attemptsUsed = 0
        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            attemptsUsed = attempt + 1
            val req = Request.Builder()
                .url(endpointUrl)
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .post(encodedBody.toRequestBody(jsonMediaType))
                .build()

            val pair = try {
                client.newCall(req).execute().use { resp ->
                    resp.code to resp.body.string()
                }
            } catch (e: IOException) {
                if (attempt < MAX_TRANSIENT_RETRIES) {
                    delay(TRANSIENT_RETRY_DELAY_MS.milliseconds)
                    continue
                }
                return CloudCallOutcome(
                    batchResult = TranslationBatchResult.Failure(
                        TranslationFailure.NetworkError(
                            message = e.message ?: "Network request failed",
                            cause = e,
                        ),
                    ),
                    endpointUrl = endpointUrl,
                    thinkingMode = thinkingLabel,
                    elapsedMs = startMark.elapsedNow().inWholeMilliseconds,
                    attempts = attemptsUsed,
                )
            }

            statusCode = pair.first
            responseBody = pair.second
            if (statusCode in 200..299) {
                break
            }

            val retryDelay = if (attempt < MAX_TRANSIENT_RETRIES) {
                when (statusCode) {
                    429 -> RATE_LIMIT_RETRY_DELAY_MS
                    502, 503, 504 -> TRANSIENT_RETRY_DELAY_MS
                    else -> null
                }
            } else {
                null
            }
            if (retryDelay != null) {
                delay(retryDelay.milliseconds)
                continue
            }

            val classified = CloudTranslationProtocol.classifyHttpError(statusCode, responseBody, json)
            return CloudCallOutcome(
                batchResult = TranslationBatchResult.Failure(classified),
                endpointUrl = endpointUrl,
                thinkingMode = thinkingLabel,
                elapsedMs = startMark.elapsedNow().inWholeMilliseconds,
                attempts = attemptsUsed,
            )
        }

        val parsed = CloudTranslationProtocol.parseCompletionResponse(
            responseBody = responseBody,
            expectedIds = activeBlocks.mapTo(LinkedHashSet()) { it.id },
            engineLabel = model,
            json = json,
        )
        return CloudCallOutcome(
            batchResult = parsed,
            endpointUrl = endpointUrl,
            thinkingMode = thinkingLabel,
            elapsedMs = startMark.elapsedNow().inWholeMilliseconds,
            attempts = attemptsUsed,
        )
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_MODEL = "deepseek-chat"
        const val DEFAULT_API_KEY_ENV = "DEEPSEEK_API_KEY"
        private const val MAX_TRANSIENT_RETRIES = 1
        private const val TRANSIENT_RETRY_DELAY_MS = 600L
        private const val RATE_LIMIT_RETRY_DELAY_MS = 1_200L

        /**
         * Looks up [targetName] across process environment variables while trimming accidental
         * leading/trailing spaces on variable names (common in Windows System Properties dialogs).
         */
        fun resolveApiKeyFromEnv(targetName: String): String {
            val direct = System.getenv(targetName)?.trim().orEmpty()
            if (direct.isNotEmpty()) return direct
            val entry = System.getenv().entries.firstOrNull { (k, v) ->
                k.trim().equals(targetName.trim(), ignoreCase = true) && v.trim().isNotEmpty()
            }
            return entry?.value?.trim().orEmpty()
        }
    }
}
