package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.model.HaltReason
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TokenUsage
import com.ainscel.ainsmail.model.TokenUsageStats
import com.ainscel.ainsmail.security.SecretStore
import java.io.IOException
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekClassifierTest {
    private val sampleInput = ClassificationInput(
        fromName = "云服务",
        fromAddress = "billing@cloud.example",
        toCsv = "me@example.com",
        ccCsv = "",
        subject = "12 月账单已出",
        timeMillis = 1_700_000_000_000L,
        markdown = "本期账单金额 88 元。",
        catalog = TagCatalog(emptyList()),
    )

    @Test
    fun sendsDisabledThinkingJsonModeLowTempAndNeverLogsApiKey() = runBlocking {
        var capturedUrl = ""
        var capturedKey = ""
        var capturedBody = ""
        val logs = ArrayList<String>()
        val secretKey = "sk-very-secret-key-123456"

        val classifier = DeepSeekClassifier(
            configProvider = { DeepSeekConfig(apiKey = secretKey, model = "   ") },
            io = Dispatchers.Unconfined,
            httpPost = { url, apiKey, body ->
                capturedUrl = url
                capturedKey = apiKey
                capturedBody = body
                ClassifierHttpResponse(
                    statusCode = 200,
                    body = """{"choices":[{"message":{"content":"{\"type\":\"通知\",\"tags\":[\"账单\"]}"}}]}""",
                )
            },
            zone = ZoneOffset.UTC,
            logWarn = { logs.add(it) },
        )

        assertFalse(DeepSeekConfig(secretKey, "deepseek-flash").toString().contains(secretKey))

        val result = classifier.classify(sampleInput)
        assertEquals(ClassificationResult.Ok(MailType.Notice, listOf("账单")), result)
        assertEquals(DEEPSEEK_CHAT_ENDPOINT, capturedUrl)
        assertEquals(secretKey, capturedKey)

        val req = Json.parseToJsonElement(capturedBody) as JsonObject
        assertEquals(SecretStore.DEFAULT_MODEL, (req["model"] as JsonPrimitive).content)
        assertTrue((req["temperature"] as JsonPrimitive).double <= 0.2)
        assertEquals("json_object", ((req["response_format"] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("disabled", ((req["thinking"] as JsonObject)["type"] as JsonPrimitive).content)
        assertTrue(logs.none { it.contains(secretKey) })
    }

    @Test
    fun missingApiKeyHaltsWithoutMakingHttpCall() = runBlocking {
        var called = false
        val classifier = DeepSeekClassifier(
            configProvider = { null },
            io = Dispatchers.Unconfined,
            httpPost = { _, _, _ ->
                called = true
                error("should not be called")
            },
            logWarn = {},
        )

        assertEquals(ClassificationResult.Halted(HaltReason.MissingApiKey), classifier.classify(sampleInput))
        assertFalse(called)
    }

    @Test
    fun mapsHttpErrorsAndIoFailuresAccurately() = runBlocking {
        val secretKey = "sk-secret-do-not-log"
        val logs = ArrayList<String>()

        fun classifierWith(block: () -> ClassifierHttpResponse): DeepSeekClassifier = DeepSeekClassifier(
            configProvider = { DeepSeekConfig(secretKey, "deepseek-flash") },
            io = Dispatchers.Unconfined,
            httpPost = { _, _, _ -> block() },
            logWarn = { logs.add(it) },
        )

        assertEquals(
            ClassificationResult.Halted(HaltReason.AuthInvalid),
            classifierWith { ClassifierHttpResponse(401, """{"error":{"message":"invalid api key"}}""") }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Halted(HaltReason.InsufficientBalance),
            classifierWith { ClassifierHttpResponse(402, """{"error":{"message":"insufficient balance"}}""") }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Halted(HaltReason.BadModel),
            classifierWith { ClassifierHttpResponse(400, """{"error":{"message":"Model Not Exist"}}""") }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Retryable(RetryableKind.TransportOrServer, "http_429", retryAfterMs = 12_000L),
            classifierWith { ClassifierHttpResponse(429, "", retryAfterMs = 12_000L) }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Retryable(RetryableKind.TransportOrServer, "http_503"),
            classifierWith { ClassifierHttpResponse(503, "service unavailable") }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Retryable(RetryableKind.InvalidOutput, "invalid_classification_json"),
            classifierWith {
                ClassifierHttpResponse(200, """{"choices":[{"message":{"content":"{\"type\":\"未知\"}"}}]}""")
            }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Retryable(RetryableKind.InvalidOutput, "http_400"),
            classifierWith { ClassifierHttpResponse(400, """{"error":{"message":"unsupported thinking param"}}""") }.classify(sampleInput),
        )
        assertEquals(
            ClassificationResult.Retryable(RetryableKind.TransportOrServer, "IOException"),
            classifierWith { throw IOException("network down $secretKey") }.classify(sampleInput),
        )
        assertEquals(5L * 60L * 1000L, DeepSeekClient.parseRetryAfterMs(Long.MAX_VALUE.toString()))
        assertTrue(logs.none { it.contains(secretKey) })
    }

    @Test
    fun rethrowsCancellationWhenCoroutineCancelledDuringIoError() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val client = DeepSeekClient(
            configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
            io = Dispatchers.Default,
            httpPost = { _, _, _ ->
                started.complete(Unit)
                try {
                    proceed.await()
                } catch (_: CancellationException) {
                    // 模拟底层 socket.disconnect() 在取消瞬间抛出 IOException。
                    throw IOException("Socket closed")
                }
                error("unreachable")
            },
            logWarn = {},
        )
        var gotResult: DeepSeekCallResult? = null
        val job = launch {
            gotResult = client.completeJson("sys", "usr")
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(null, gotResult)
    }

    @Test
    fun recordsDeepSeekCacheHitAndMissTokenUsageAndOpenAiFallback() = runBlocking {
        var stats = TokenUsageStats()
        val firstClassifier = DeepSeekClassifier(
            configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
            io = Dispatchers.Unconfined,
            httpPost = { _, _, _ ->
                ClassifierHttpResponse(
                    statusCode = 200,
                    body = """
                        {
                          "choices":[{"message":{"content":"{\"type\":\"通知\",\"tags\":[\"账单\"]}"}}],
                          "usage":{
                            "prompt_tokens":400,
                            "completion_tokens":25,
                            "prompt_cache_hit_tokens":300,
                            "prompt_cache_miss_tokens":100
                          }
                        }
                    """.trimIndent(),
                )
            },
            onUsage = { stats = stats.plus(it) },
            logWarn = {},
        )
        firstClassifier.classify(sampleInput)
        assertEquals(1L, stats.requestCount)
        assertEquals(400L, stats.promptTokens)
        assertEquals(300L, stats.cacheHitTokens)
        assertEquals(100L, stats.cacheMissTokens)
        assertEquals(25L, stats.completionTokens)
        assertEquals(425L, stats.totalTokens)
        assertEquals(75, stats.cacheHitPercent)

        val fallbackClassifier = DeepSeekClassifier(
            configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
            io = Dispatchers.Unconfined,
            httpPost = { _, _, _ ->
                ClassifierHttpResponse(
                    statusCode = 200,
                    body = """
                        {
                          "choices":[{"message":{"content":"{\"type\":\"重点\",\"tags\":[]}"}}],
                          "usage":{
                            "prompt_tokens":200,
                            "completion_tokens":15,
                            "prompt_tokens_details":{"cached_tokens":120}
                          }
                        }
                    """.trimIndent(),
                )
            },
            onUsage = { stats = stats.plus(it) },
            logWarn = {},
        )
        fallbackClassifier.classify(sampleInput)
        assertEquals(2L, stats.requestCount)
        assertEquals(600L, stats.promptTokens)
        assertEquals(420L, stats.cacheHitTokens)
        assertEquals(180L, stats.cacheMissTokens)
        assertEquals(40L, stats.completionTokens)
        assertEquals(70, stats.cacheHitPercent)
        assertFalse(TokenUsage(promptTokens = 10).isEmpty)
        assertTrue(TokenUsage().isEmpty)
    }
}
