package com.ainscel.ainsmail.data.classify

import android.util.Log
import com.ainscel.ainsmail.security.SecretRead
import com.ainscel.ainsmail.security.SecretStore
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

const val DEEPSEEK_CHAT_ENDPOINT = "https://api.deepseek.com/chat/completions"

private val envelopeJson = Json { ignoreUnknownKeys = true }

/** 轻量 HTTP 响应抽象，便于单测注入桩而不碰真实网络。 */
data class ClassifierHttpResponse(
    val statusCode: Int,
    val body: String,
    val retryAfterMs: Long? = null,
)

/**
 * DeepSeek OpenAI 兼容分类器实现：
 * - 请求 [DEEPSEEK_CHAT_ENDPOINT]，默认模型 [SecretStore.DEFAULT_MODEL] (`deepseek-flash`)。
 * - 请求体显式关闭思考（`thinking: {"type": "disabled"}`）、启用 JSON 输出与低温度。
 * - 密钥与模型名按次读自配置源，绝不写入日志。
 */
class DeepSeekClassifier(
    private val configProvider: () -> DeepSeekConfig?,
    private val io: CoroutineDispatcher,
    private val endpoint: String = DEEPSEEK_CHAT_ENDPOINT,
    private val httpPost: (url: String, apiKey: String, requestBody: String) -> ClassifierHttpResponse = ::defaultHttpPost,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
) : MailClassifier {
    constructor(
        secrets: SecretStore,
        io: CoroutineDispatcher,
    ) : this(
        configProvider = { secrets.readDeepSeekConfig() },
        io = io,
    )

    override suspend fun classify(input: ClassificationInput): ClassificationResult = withContext(io) {
        val config = configProvider()
            ?: return@withContext ClassificationResult.Halted(HaltReason.MissingApiKey)
        if (config.apiKey.isBlank()) {
            return@withContext ClassificationResult.Halted(HaltReason.MissingApiKey)
        }
        val model = config.model.trim().ifBlank { SecretStore.DEFAULT_MODEL }
        val prompts = buildClassificationPrompt(input, zone)
        val payload = buildDeepSeekRequestJson(
            model = model,
            systemPrompt = prompts.system,
            userPrompt = prompts.user,
        )
        val response = try {
            httpPost(endpoint, config.apiKey, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logWarn("http_io ${error.javaClass.simpleName}")
            return@withContext ClassificationResult.Retryable(
                kind = RetryableKind.TransportOrServer,
                reason = error.javaClass.simpleName,
            )
        }
        if (response.statusCode !in 200..299) {
            logWarn("http_error status=${response.statusCode}")
            return@withContext classifyHttpError(
                statusCode = response.statusCode,
                errorBody = response.body,
                retryAfterMs = response.retryAfterMs,
            )
        }
        parseDeepSeekEnvelope(response.body)
    }

    companion object {
        private const val TAG = "AinsmailClassify"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private const val MAX_RETRY_AFTER_MS = 5L * 60L * 1000L

        internal fun buildDeepSeekRequestJson(
            model: String,
            systemPrompt: String,
            userPrompt: String,
        ): String = buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                }
            }
            put("temperature", 0.1)
            put("max_tokens", 256)
            putJsonObject("response_format") {
                put("type", "json_object")
            }
            putJsonObject("thinking") {
                put("type", "disabled")
            }
        }.toString()

        internal fun parseDeepSeekEnvelope(rawBody: String): ClassificationResult {
            val root = runCatching { envelopeJson.parseToJsonElement(rawBody) }.getOrNull() as? JsonObject
                ?: return ClassificationResult.Retryable(RetryableKind.InvalidOutput, "invalid_envelope")
            val choices = root["choices"] as? JsonArray
                ?: return ClassificationResult.Retryable(RetryableKind.InvalidOutput, "missing_choices")
            val firstChoice = choices.firstOrNull() as? JsonObject
                ?: return ClassificationResult.Retryable(RetryableKind.InvalidOutput, "empty_choices")
            val message = firstChoice["message"] as? JsonObject
                ?: return ClassificationResult.Retryable(RetryableKind.InvalidOutput, "missing_message")
            val contentPrimitive = message["content"] as? JsonPrimitive
                ?: return ClassificationResult.Retryable(RetryableKind.InvalidOutput, "missing_content")
            if (!contentPrimitive.isString) {
                return ClassificationResult.Retryable(RetryableKind.InvalidOutput, "non_string_content")
            }
            return parseClassificationContent(contentPrimitive.content)
                ?: ClassificationResult.Retryable(RetryableKind.InvalidOutput, "invalid_classification_json")
        }

        internal fun classifyHttpError(
            statusCode: Int,
            errorBody: String?,
            retryAfterMs: Long?,
        ): ClassificationResult = when (statusCode) {
            401, 403 -> ClassificationResult.Halted(HaltReason.AuthInvalid)
            402 -> ClassificationResult.Halted(HaltReason.InsufficientBalance)
            404 -> ClassificationResult.Halted(HaltReason.BadModel)
            400 -> classifyBadRequest(errorBody)
            429 -> ClassificationResult.Retryable(
                kind = RetryableKind.TransportOrServer,
                reason = "http_429",
                retryAfterMs = retryAfterMs?.coerceIn(0L, MAX_RETRY_AFTER_MS),
            )
            in 500..599 -> ClassificationResult.Retryable(
                kind = RetryableKind.TransportOrServer,
                reason = "http_$statusCode",
            )
            else -> ClassificationResult.Retryable(
                kind = RetryableKind.TransportOrServer,
                reason = "http_$statusCode",
            )
        }

        private fun classifyBadRequest(errorBody: String?): ClassificationResult {
            val detail = extractErrorSummary(errorBody).lowercase()
            return when {
                "invalid_api_key" in detail || "authentication" in detail ->
                    ClassificationResult.Halted(HaltReason.AuthInvalid)
                "insufficient" in detail || "balance" in detail ->
                    ClassificationResult.Halted(HaltReason.InsufficientBalance)
                "model" in detail &&
                    ("not exist" in detail || "not_found" in detail || "does not exist" in detail || "invalid" in detail) ->
                    ClassificationResult.Halted(HaltReason.BadModel)
                else -> ClassificationResult.Retryable(
                    kind = RetryableKind.TransportOrServer,
                    reason = "http_400",
                )
            }
        }

        private fun extractErrorSummary(errorBody: String?): String {
            if (errorBody.isNullOrBlank()) return ""
            val root = runCatching { envelopeJson.parseToJsonElement(errorBody) }.getOrNull() as? JsonObject
                ?: return errorBody.take(256)
            val err = root["error"] as? JsonObject ?: return ""
            val code = (err["code"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val type = (err["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val message = (err["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            return "$code $type $message"
        }

        private fun defaultHttpPost(
            url: String,
            apiKey: String,
            requestBody: String,
        ): ClassifierHttpResponse {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer $apiKey")
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Accept", "application/json")
                val payloadBytes = requestBody.toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(payloadBytes.size)
                connection.outputStream.use { out ->
                    out.write(payloadBytes)
                    out.flush()
                }
                val code = connection.responseCode
                val retryAfter = parseRetryAfterMs(connection.getHeaderField("Retry-After"))
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readLimitedUtf8(it, MAX_RESPONSE_BYTES) }.orEmpty()
                return ClassifierHttpResponse(
                    statusCode = code,
                    body = body,
                    retryAfterMs = retryAfter,
                )
            } finally {
                connection.disconnect()
            }
        }

        private fun parseRetryAfterMs(header: String?): Long? {
            val seconds = header?.trim()?.toLongOrNull() ?: return null
            if (seconds < 0L) return null
            return (seconds * 1_000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        }

        private fun readLimitedUtf8(input: InputStream, maxBytes: Int): String {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                val allowed = minOf(read, maxBytes - total)
                if (allowed > 0) {
                    out.write(buffer, 0, allowed)
                    total += allowed
                }
                if (total >= maxBytes) break
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}

/** 从加密配置读取 DeepSeek 密钥与模型名；未填写密钥或读盘失败时返回 null。 */
fun SecretStore.readDeepSeekConfig(): DeepSeekConfig? {
    val ok = read() as? SecretRead.Ok ?: return null
    val key = ok.secrets.deepSeekApiKey.trim()
    if (key.isEmpty()) return null
    val model = ok.secrets.deepSeekModel.trim().ifBlank { SecretStore.DEFAULT_MODEL }
    return DeepSeekConfig(apiKey = key, model = model)
}
