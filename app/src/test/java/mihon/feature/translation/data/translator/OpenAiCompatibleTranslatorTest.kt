package mihon.feature.translation.data.translator

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.domain.model.TextBlock
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationFailure
import mihon.feature.translation.domain.model.TranslationStyle
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.net.SocketTimeoutException
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class OpenAiCompatibleTranslatorTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun createPreferences(
        apiKey: String = "sk-test-123456",
        baseUrl: String = "https://api.deepseek.com/v1",
        model: String = "deepseek-chat",
    ): TranslationPreferences {
        return TranslationPreferences(InMemoryPreferenceStore()).apply {
            cloudApiKey.set(apiKey)
            cloudBaseUrl.set(baseUrl)
            cloudModel.set(model)
        }
    }

    private fun translatorWithInterceptor(
        preferences: TranslationPreferences = createPreferences(),
        handler: (Request) -> Response,
    ): OpenAiCompatibleTranslator {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return OpenAiCompatibleTranslator(client, json, preferences)
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun sampleBlocks() = listOf(
        TextBlock(1, 10f, 10f, 90f, 200f, isVertical = true, originalText = "おはよう、先輩！"),
        TextBlock(2, 120f, 30f, 200f, 210f, isVertical = true, originalText = "今日もいい天気だね。"),
    )

    @Test
    fun `batches blocks with title glossary and prior context and strips markdown fences`() = runTest {
        var capturedUrl = ""
        var capturedAuth = ""
        var capturedBody = ""

        val translator = translatorWithInterceptor { request ->
            capturedUrl = request.url.toString()
            capturedAuth = request.header("Authorization").orEmpty()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            capturedBody = buffer.readUtf8()

            val body = """
                {
                  "model": "deepseek-chat",
                  "choices": [
                    {
                      "finish_reason": "stop",
                      "message": {
                        "role": "assistant",
                        "content": "```json\n{\"translations\":[{\"id\":1,\"text\":\"早上好，学长！\"},{\"id\":2,\"text\":\"今天天气真好呢。\"}]}\n```"
                      }
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 142,
                    "completion_tokens": 38
                  }
                }
            """.trimIndent()
            jsonResponse(request, 200, body)
        }

        val context = TranslationContext(
            mangaTitle = "青春漫画",
            style = TranslationStyle.NATURAL,
            glossary = mapOf("先輩" to "学长"),
            previousPagesContext = listOf("昨日遅かったね => 昨天很晚呢"),
        )

        val result = translator.translatePage(sampleBlocks(), context)

        capturedUrl shouldBe "https://api.deepseek.com/v1/chat/completions"
        capturedAuth shouldBe "Bearer sk-test-123456"
        capturedBody shouldContain "青春漫画"
        capturedBody shouldContain "先輩"
        capturedBody shouldContain "previous_pages_context"

        val success = result.shouldBeInstanceOf<TranslationBatchResult.Success>()
        success.translations[1] shouldBe "早上好，学长！"
        success.translations[2] shouldBe "今天天气真好呢。"
        success.engineUsed shouldBe "deepseek-chat"
        success.isLocalFallback shouldBe false
        success.promptTokens shouldBe 142L
        success.completionTokens shouldBe 38L
    }

    @Test
    fun `returns AuthError when API key is blank or provider returns 401 or 403`() = runTest {
        val noKeyTranslator = translatorWithInterceptor(createPreferences(apiKey = "  ")) { request ->
            jsonResponse(request, 200, "{}")
        }
        val missingKeyError = noKeyTranslator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.AuthError>()
        missingKeyError.isMissingApiKey shouldBe true

        val badUrlTranslator = translatorWithInterceptor(createPreferences(baseUrl = "not-a-url")) { request ->
            jsonResponse(request, 200, "{}")
        }
        val badUrlError = badUrlTranslator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.Unknown>()
        badUrlError.isInvalidBaseUrl shouldBe true

        for (status in listOf(401, 403)) {
            val translator = translatorWithInterceptor { request ->
                jsonResponse(request, status, """{"error":{"message":"Invalid API key"}}""")
            }
            val failure = translator.translatePage(sampleBlocks(), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            failure.error.shouldBeInstanceOf<TranslationFailure.AuthError>()
        }
    }

    @Test
    fun `classifies 429 as RateLimited`() = runTest {
        val translator = translatorWithInterceptor { request ->
            jsonResponse(request, 429, """{"error":{"message":"Too many requests"}}""")
        }

        val failure = translator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
        failure.error.shouldBeInstanceOf<TranslationFailure.RateLimited>()
    }

    @Test
    fun `classifies 400 content risk finish_reason content_filter and refusal as ContentFiltered`() = runTest {
        val http400Risk = translatorWithInterceptor { request ->
            jsonResponse(request, 400, """{"error":{"message":"Content Exists Risk"}}""")
        }
        http400Risk.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.ContentFiltered>()

        val finishFiltered = translatorWithInterceptor { request ->
            jsonResponse(
                request,
                200,
                """{"choices":[{"finish_reason":"content_filter","message":{"role":"assistant","content":""}}]}""",
            )
        }
        finishFiltered.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.ContentFiltered>()

        val refusalTranslator = translatorWithInterceptor { request ->
            jsonResponse(
                request,
                200,
                """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"I'm sorry, I cannot translate this passage."}}]}""",
            )
        }
        refusalTranslator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.ContentFiltered>()
    }

    @Test
    fun `classifies malformed non-refusal JSON as ParseError and timeout as NetworkError`() = runTest {
        val badJsonTranslator = translatorWithInterceptor { request ->
            jsonResponse(
                request,
                200,
                """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{not_valid_json"}}]}""",
            )
        }
        badJsonTranslator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.ParseError>()

        val timeoutTranslator = translatorWithInterceptor {
            throw SocketTimeoutException("Read timed out")
        }
        timeoutTranslator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.NetworkError>()
    }

    @Test
    fun `testConnection returns latency and sample output`() = runTest {
        val translator = translatorWithInterceptor { request ->
            jsonResponse(
                request,
                200,
                """{"model":"deepseek-chat","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"你好，世界！\"}]}"}}]}""",
            )
        }

        val outcome = translator.testConnection()
        outcome.isSuccess shouldBe true
        val res = outcome.getOrThrow()
        res.translatedSample shouldBe "你好，世界！"
        res.model shouldBe "deepseek-chat"
        (res.latencyMs >= 1L) shouldBe true
        listOf(res.model) shouldContain "deepseek-chat"
    }

    @Test
    fun `extractMangaGlossary parses proper-noun JSON records token stats and merges without duplicates`() = runTest {
        val prefs = createPreferences()
        var capturedPayload = ""
        val translator = translatorWithInterceptor(prefs) { request ->
            val buf = Buffer()
            request.body?.writeTo(buf)
            capturedPayload = buf.readUtf8()
            val body = """
                {
                  "model": "deepseek-chat",
                  "choices": [
                    {
                      "finish_reason": "stop",
                      "message": {
                        "role": "assistant",
                        "content": "```json\n{\"glossary\":[{\"src\":\"天草先輩\",\"dst\":\"天草学长\"},{\"src\":\"桜ヶ丘高校\",\"dst\":\"樱丘高中\"}]}\n```"
                      }
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 210,
                    "completion_tokens": 45
                  }
                }
            """.trimIndent()
            jsonResponse(request, 200, body)
        }

        val extractedResult = translator.extractMangaGlossary(
            mangaTitle = "放課後の天草先輩",
            mangaDescription = "桜ヶ丘高校の部室で繰り広げられる青春コメディ。",
            sampleLines = listOf("天草先輩、今日も遅いですね => 天草学长，今天也很晚呢"),
            existingGlossary = mapOf("先生" to "老师"),
        )

        extractedResult.isSuccess shouldBe true
        val extracted = extractedResult.getOrThrow()
        extracted shouldBe mapOf(
            "天草先輩" to "天草学长",
            "桜ヶ丘高校" to "樱丘高中",
        )
        capturedPayload shouldContain "放課後の天草先輩"
        capturedPayload shouldContain "sample_lines"

        // Token stats recorded without inflating pagesTranslated
        val stats = prefs.getStats()
        stats.pagesTranslated shouldBe 0L
        stats.promptTokens shouldBe 210L
        stats.completionTokens shouldBe 45L

        val merged = OpenAiCompatibleTranslator.mergeExtractedGlossaryIntoRaw(
            existingRaw = "# Existing terms\n天草先輩=天草前辈",
            extracted = extracted,
        )
        merged.addedCount shouldBe 1
        merged.mergedRaw shouldBe "# Existing terms\n天草先輩=天草前辈\n桜ヶ丘高校=樱丘高中"
    }

    @Test
    fun `buildModelsEndpoint resolves v1 trailing slash chat-completions bare host and rejects invalid URLs`() {
        OpenAiCompatibleTranslator.buildModelsEndpoint("https://api.deepseek.com/v1") shouldBe
            "https://api.deepseek.com/v1/models"
        OpenAiCompatibleTranslator.buildModelsEndpoint("https://api.deepseek.com/v1/") shouldBe
            "https://api.deepseek.com/v1/models"
        OpenAiCompatibleTranslator.buildModelsEndpoint("https://api.deepseek.com/v1/chat/completions") shouldBe
            "https://api.deepseek.com/v1/models"
        OpenAiCompatibleTranslator.buildModelsEndpoint("https://api.deepseek.com/chat/completions/") shouldBe
            "https://api.deepseek.com/models"
        OpenAiCompatibleTranslator.buildModelsEndpoint("https://api.deepseek.com") shouldBe
            "https://api.deepseek.com/models"
        OpenAiCompatibleTranslator.buildModelsEndpoint("https://openrouter.ai/api/v1/models") shouldBe
            "https://openrouter.ai/api/v1/models"

        OpenAiCompatibleTranslator.buildModelsEndpoint("") shouldBe null
        OpenAiCompatibleTranslator.buildModelsEndpoint("not-a-url") shouldBe null
        OpenAiCompatibleTranslator.buildModelsEndpoint("ftp://example.com/v1") shouldBe null
    }

    @Test
    fun `fetchAvailableModels parses deduplicates and sorts upstream models and handles auth or 404 errors`() =
        runTest {
            var capturedMethod = ""
            var capturedUrl = ""
            var capturedAuth: String? = null

            val okTranslator = translatorWithInterceptor { request ->
                capturedMethod = request.method
                capturedUrl = request.url.toString()
                capturedAuth = request.header("Authorization")
                val body = """
                    {
                      "object": "list",
                      "data": [
                        {"id": "gpt-4o-mini", "object": "model"},
                        {"id": "deepseek-reasoner", "object": "model"},
                        {"id": "deepseek-chat", "object": "model"},
                        {"id": "deepseek-chat", "object": "model"},
                        {"id": "   ", "object": "model"}
                      ]
                    }
                """.trimIndent()
                jsonResponse(request, 200, body)
            }

            val modelsResult = okTranslator.fetchAvailableModels()
            modelsResult.isSuccess shouldBe true
            modelsResult.getOrThrow() shouldBe listOf("deepseek-chat", "deepseek-reasoner", "gpt-4o-mini")
            capturedMethod shouldBe "GET"
            capturedUrl shouldBe "https://api.deepseek.com/v1/models"
            capturedAuth shouldBe "Bearer sk-test-123456"

            // Blank API key receiving 401 marks isMissingApiKey = true
            val missingKeyTranslator = translatorWithInterceptor(createPreferences(apiKey = "")) { request ->
                jsonResponse(request, 401, """{"error":{"message":"Unauthorized"}}""")
            }
            val missingKeyErr = missingKeyTranslator.fetchAvailableModels()
                .exceptionOrNull()
                .shouldBeInstanceOf<TranslationFailure.AuthError>()
            missingKeyErr.isMissingApiKey shouldBe true

            // Configured API key receiving 403 marks isMissingApiKey = false
            val badKeyTranslator = translatorWithInterceptor { request ->
                jsonResponse(request, 403, """{"error":{"message":"Forbidden"}}""")
            }
            val badKeyErr = badKeyTranslator.fetchAvailableModels()
                .exceptionOrNull()
                .shouldBeInstanceOf<TranslationFailure.AuthError>()
            badKeyErr.isMissingApiKey shouldBe false

            // 404 unsupported /models endpoint returns Unknown(statusCode = 404)
            val notFoundTranslator = translatorWithInterceptor { request ->
                jsonResponse(request, 404, """{"error":{"message":"Not Found"}}""")
            }
            val notFoundErr = notFoundTranslator.fetchAvailableModels()
                .exceptionOrNull()
                .shouldBeInstanceOf<TranslationFailure.Unknown>()
            notFoundErr.statusCode shouldBe 404
        }

    @Test
    fun `disables thinking chain on DeepSeek non-reasoner models and omits field elsewhere`() =
        runTest {
            suspend fun captureRequestAndLog(baseUrl: String, model: String): Pair<String, String> {
                var bodyText = ""
                val prefs = createPreferences(baseUrl = baseUrl, model = model).apply {
                    debugLogEnabled.set(true)
                }
                val logger = TranslationDebugLogger(
                    preferences = prefs,
                    parentScope = backgroundScope,
                    isDebugBuild = true,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    appendLineToFile = { _, _ -> },
                    locationInfoProvider = {
                        TranslationDebugLogger.LogLocationInfo(isCustom = false, path = "mem")
                    },
                    nowEpochMs = { 1_700_000_000_000L },
                    zoneId = ZoneOffset.UTC,
                )
                val client = OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            val buf = Buffer()
                            req.body?.writeTo(buf)
                            bodyText = buf.readUtf8()
                            jsonResponse(
                                req,
                                200,
                                """{"model":"$model","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"你好\"}]}"}}]}""",
                            )
                        },
                    )
                    .build()
                val translator = OpenAiCompatibleTranslator(client, json, prefs, logger)
                val _ = translator.translatePage(sampleBlocks().take(1), TranslationContext())
                return bodyText to logger.formatAllEntries()
            }

            // 1) api.deepseek.com + deepseek-flash -> includes "thinking":{"type":"disabled"} & logs thinking=disabled
            val (flashBody, flashLogs) = captureRequestAndLog("https://api.deepseek.com/v1", "deepseek-flash")
            flashBody shouldContain """"thinking":{"type":"disabled"}"""
            flashLogs shouldContain "thinking=disabled"

            // 2) api.deepseek.com + deepseek-reasoner -> omits "thinking" & logs thinking=default
            val (reasonerBody, reasonerLogs) = captureRequestAndLog("https://api.deepseek.com/v1", "deepseek-reasoner")
            reasonerBody shouldNotContain """"thinking""""
            reasonerLogs shouldContain "thinking=default"

            // 3) Non-DeepSeek OpenAI-compatible gateway -> omits "thinking" & logs thinking=default
            val (otherGatewayBody, otherLogs) = captureRequestAndLog(
                "https://openrouter.ai/api/v1",
                "deepseek-flash",
            )
            otherGatewayBody shouldNotContain """"thinking""""
            otherLogs shouldContain "thinking=default"
        }

    @Test
    fun `preserves explicit empty string translations for already-Chinese blocks without throwing ParseError`() =
        runTest {
            var capturedPromptBody = ""
            val translator = translatorWithInterceptor { req ->
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedPromptBody = buf.readUtf8()
                jsonResponse(
                    req,
                    200,
                    """{"model":"deepseek-chat","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"\"},{\"id\":2,\"text\":\"今天天气真好呢。\"}]}"}}]}""",
                )
            }

            val mixedResult = translator.translatePage(sampleBlocks(), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()
            capturedPromptBody shouldContain "Simplified or Traditional Chinese"
            mixedResult.translations shouldBe mapOf(1 to "", 2 to "今天天气真好呢。")

            val allBlankResult = translatorWithInterceptor { req ->
                jsonResponse(
                    req,
                    200,
                    """{"model":"deepseek-chat","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"\"}]}"}}]}""",
                )
            }.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()
            allBlankResult.translations shouldBe mapOf(1 to "")
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"1":"你好"}""",
            """{"1":""}""",
            """{"1":"对不起","2":null}""",
            """{"1":"你好","99":"其他"}""",
            """[{"id":1,"text":"甲"},{"id":"1","text":"乙"}]""",
            """[{"id":1,"text":"甲"},{"id":[2],"text":"乙"}]""",
            """[{"id":{"value":1},"text":"甲"},{"id":2,"text":"乙"}]""",
            """{"1":"甲"} [{"id":2,"text":"乙"}]""",
        ],
    )
    fun `an incomplete cloud response is a parse failure without a retry`(content: String) = runTest {
        var requests = 0
        val translator = translatorWithInterceptor { req ->
            requests++
            jsonResponse(req, 200, completionBody(content))
        }

        translator.translatePage(sampleBlocks(), TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            .error.shouldBeInstanceOf<TranslationFailure.ParseError>()
        requests shouldBe 1
    }

    @Test
    fun `uses the first complete candidate and keeps explicit blanks for active blocks only`() = runTest {
        val content = """{"1":"示例"} [{"id":99,"text":"其他"},{"id":"2","text":"乙"},{"id":1,"text":""}]"""
        val translator = translatorWithInterceptor { req -> jsonResponse(req, 200, completionBody(content)) }
        val blocks = sampleBlocks() + sampleBlocks().first().copy(id = 3, originalText = " ")

        translator.translatePage(blocks, TranslationContext())
            .shouldBeInstanceOf<TranslationBatchResult.Success>()
            .translations shouldBe mapOf(2 to "乙", 1 to "")
    }

    private fun completionBody(content: String): String {
        return """{"choices":[{"message":{"role":"assistant","content":${json.encodeToString(content)}}}]}"""
    }

    @Test
    fun `auto-retries once on transient 429 503 or IOException and never retries 400 401 402 403 404`() =
        runTest {
            val okBody =
                """{"model":"deepseek-chat","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"重试成功\"}]}"}}]}"""

            // 1) Transient 429 -> retries once after 1200ms and succeeds
            var calls429 = 0
            val start429 = testScheduler.currentTime
            val res429 = translatorWithInterceptor { req ->
                calls429++
                if (calls429 == 1) {
                    jsonResponse(req, 429, """{"error":{"message":"Rate limit"}}""")
                } else {
                    jsonResponse(req, 200, okBody)
                }
            }.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()
            calls429 shouldBe 2
            res429.translations[1] shouldBe "重试成功"
            (testScheduler.currentTime - start429) shouldBe 1_200L

            // 2) Transient 503 -> retries once after 600ms and succeeds
            var calls503 = 0
            val start503 = testScheduler.currentTime
            val res503 = translatorWithInterceptor { req ->
                calls503++
                if (calls503 == 1) {
                    jsonResponse(req, 503, """{"error":{"message":"Bad gateway"}}""")
                } else {
                    jsonResponse(req, 200, okBody)
                }
            }.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()
            calls503 shouldBe 2
            res503.translations[1] shouldBe "重试成功"
            (testScheduler.currentTime - start503) shouldBe 600L

            // 3) Transient IOException -> retries once after 600ms and succeeds
            var callsIo = 0
            val startIo = testScheduler.currentTime
            val resIo = translatorWithInterceptor { req ->
                callsIo++
                if (callsIo == 1) {
                    throw SocketTimeoutException("Read timed out")
                }
                jsonResponse(req, 200, okBody)
            }.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()
            callsIo shouldBe 2
            resIo.translations[1] shouldBe "重试成功"
            (testScheduler.currentTime - startIo) shouldBe 600L

            // 4) Persistent 502 -> stops after 1 retry (2 total calls) and returns NetworkError(502)
            var callsPersistent502 = 0
            val fail502 = translatorWithInterceptor { req ->
                callsPersistent502++
                jsonResponse(req, 502, """{"error":{"message":"Upstream down"}}""")
            }.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            callsPersistent502 shouldBe 2
            fail502.error.shouldBeInstanceOf<TranslationFailure.NetworkError>().statusCode shouldBe 502

            // 5) Non-retryable 401, 402, 403, 404, and 400 content-filter -> exactly 1 attempt each
            for (nonRetryCode in listOf(401, 402, 403, 404)) {
                var attempts = 0
                val failure = translatorWithInterceptor { req ->
                    attempts++
                    jsonResponse(req, nonRetryCode, """{"error":{"message":"err-$nonRetryCode"}}""")
                }.translatePage(sampleBlocks().take(1), TranslationContext())
                    .shouldBeInstanceOf<TranslationBatchResult.Failure>()
                attempts shouldBe 1
                when (nonRetryCode) {
                    401, 403 -> failure.error.shouldBeInstanceOf<TranslationFailure.AuthError>()
                    402 -> failure.error.shouldBeInstanceOf<TranslationFailure.Unknown>().statusCode shouldBe 402
                    404 -> failure.error.shouldBeInstanceOf<TranslationFailure.Unknown>().statusCode shouldBe 404
                }
            }

            var filterAttempts = 0
            val filterFail = translatorWithInterceptor { req ->
                filterAttempts++
                jsonResponse(req, 400, """{"error":{"message":"Blocked by content_filter policy"}}""")
            }.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Failure>()
            filterAttempts shouldBe 1
            filterFail.error.shouldBeInstanceOf<TranslationFailure.ContentFiltered>()
        }

    @Test
    fun `includes OCR-aware prompt guidance extracts balanced JSON past stray bracket prose and logs raw snippet`() =
        runTest {
            var capturedRequestBody = ""
            val wrappedTranslator = translatorWithInterceptor { req ->
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedRequestBody = buf.readUtf8()
                // Stray prose containing [brackets] before and after the JSON object
                val messyContent =
                    "Note [OCR corrected]: {\"translations\":[{\"id\":1,\"text\":\"早安，学长！\"}]} (fixed [1] typo)"
                val escapedContent = messyContent.replace("\"", "\\\"")
                jsonResponse(
                    req,
                    200,
                    """{"model":"deepseek-chat","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"$escapedContent"}}]}""",
                )
            }

            val ok = wrappedTranslator.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Success>()
            ok.translations[1] shouldBe "早安，学长！"
            capturedRequestBody shouldContain "automated manga OCR"
            capturedRequestBody shouldContain "never emit placeholder"

            // Unescaped ASCII quotes inside Chinese translation values (e.g. "零NG" or ""玛·洛布"") auto-repair cleanly
            val unescapedQuotesRaw =
                """{"translations":[{"id":1,"text":"成为"零NG"的妻子"},{"id":2,"text":""玛·洛布""}]}"""
            val parsedUnescaped = CloudTranslationProtocol.parseCompletionResponse(
                responseBody = Json.encodeToString(
                    CloudTranslationProtocol.ChatCompletionResponse(
                        model = "deepseek-chat",
                        choices = listOf(
                            CloudTranslationProtocol.ChatCompletionResponse.Choice(
                                message = CloudTranslationProtocol.ChatMessage(
                                    role = "assistant",
                                    content = unescapedQuotesRaw,
                                ),
                                finishReason = "stop",
                            ),
                        ),
                    ),
                ),
                expectedIds = setOf(1, 2),
                engineLabel = "deepseek-chat",
            ).shouldBeInstanceOf<TranslationBatchResult.Success>()
            parsedUnescaped.translations[1] shouldBe """成为"零NG"的妻子"""
            parsedUnescaped.translations[2] shouldBe """"玛·洛布""""

            // Malformed non-JSON includes short raw snippet in ParseError message for instant diagnosis
            val brokenBody =
                """{"model":"deepseek-chat","choices":[{"finish_reason":"stop",""" +
                    """"message":{"role":"assistant","content":"BROKEN_NON_JSON_OUTPUT_MARKER"}}]}"""
            val brokenTranslator = translatorWithInterceptor { req ->
                jsonResponse(req, 200, brokenBody)
            }
            val parseFailure = brokenTranslator.translatePage(sampleBlocks().take(1), TranslationContext())
                .shouldBeInstanceOf<TranslationBatchResult.Failure>()
                .error.shouldBeInstanceOf<TranslationFailure.ParseError>()
            parseFailure.message shouldContain "BROKEN_NON_JSON_OUTPUT_MARKER"
        }

    @Test
    fun `repairs stray trailing quote after numeric id without breaking valid stringified ids or digits in text`() {
        // Real field glitch from deepseek-flash on 12-block page: {"id":12","text":"3/35"}
        val strayIdQuoteRaw =
            """{"translations":[{"id":1,"text":"比分是3:12"},{"id":12","text":"3/35"}]}"""
        val repairedResult = CloudTranslationProtocol.parseCompletionResponse(
            responseBody = completionBody(strayIdQuoteRaw),
            expectedIds = setOf(1, 12),
            engineLabel = "deepseek-chat",
        ).shouldBeInstanceOf<TranslationBatchResult.Success>()
        repairedResult.translations shouldBe mapOf(1 to "比分是3:12", 12 to "3/35")

        // Valid quoted string IDs ("id":"12") must continue parsing cleanly untouched
        val validQuotedIdsRaw =
            """{"translations":[{"id":"1","text":"芽衣"},{"id":"12","text":"3/35"}]}"""
        val validQuotedResult = CloudTranslationProtocol.parseCompletionResponse(
            responseBody = completionBody(validQuotedIdsRaw),
            expectedIds = setOf(1, 12),
            engineLabel = "deepseek-chat",
        ).shouldBeInstanceOf<TranslationBatchResult.Success>()
        validQuotedResult.translations shouldBe mapOf(1 to "芽衣", 12 to "3/35")
    }
}
