package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.security.SecretStore
import java.io.IOException
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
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
            ClassificationResult.Retryable(RetryableKind.TransportOrServer, "IOException"),
            classifierWith { throw IOException("network down $secretKey") }.classify(sampleInput),
        )
        assertTrue(logs.none { it.contains(secretKey) })
    }
}
