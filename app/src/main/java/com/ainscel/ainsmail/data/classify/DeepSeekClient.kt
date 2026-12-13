package com.ainscel.ainsmail.data.classify

import android.util.Log
import com.ainscel.ainsmail.model.HaltReason
import com.ainscel.ainsmail.model.TokenUsage
import com.ainscel.ainsmail.security.SecretRead
import com.ainscel.ainsmail.security.SecretStore
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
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

/** DeepSeek 单次 JSON 对话调用的底层结果（分类、批量归纳、近义词整理共用）。 */
sealed interface DeepSeekCallResult {
    data class Ok(
        val content: String,
        val usage: TokenUsage?,
    ) : DeepSeekCallResult

    data class Retryable(
        val kind: RetryableKind,
        val reason: String,
        val retryAfterMs: Long? = null,
    ) : DeepSeekCallResult

    data class Halted(
        val reason: HaltReason,
    ) : DeepSeekCallResult
}

/**
 * 共享 DeepSeek OpenAI 兼容 JSON 请求客户端：
 * - 统一显式关闭思考（`thinking: {"type": "disabled"}`）与 JSON 输出格式。
 * - 统一提取 `usage`（总输入、缓存命中、未命中、输出）并回调累计。
 * - 密钥绝不写入日志。
 */
class DeepSeekClient(
    private val configProvider: () -> DeepSeekConfig?,
    private val io: CoroutineDispatcher,
    private val endpoint: String = DEEPSEEK_CHAT_ENDPOINT,
    private val httpPost: suspend (url: String, apiKey: String, requestBody: String) -> ClassifierHttpResponse = ::defaultHttpPost,
    private val onUsage: (TokenUsage) -> Unit = {},
    private val logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    constructor(
        secrets: SecretStore,
        io: CoroutineDispatcher,
        onUsage: (TokenUsage) -> Unit = {},
    ) : this(
        configProvider = { secrets.readDeepSeekConfig() },
        io = io,
        onUsage = onUsage,
    )

    suspend fun completeJson(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        temperature: Double = DEFAULT_TEMPERATURE,
    ): DeepSeekCallResult = withContext(io) {
        val config = configProvider()
            ?: return@withContext DeepSeekCallResult.Halted(HaltReason.MissingApiKey)
        if (config.apiKey.isBlank()) {
            return@withContext DeepSeekCallResult.Halted(HaltReason.MissingApiKey)
        }
        val model = config.model.trim().ifBlank { SecretStore.DEFAULT_MODEL }
        val payload = buildRequestJson(
            model = model,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            maxTokens = maxTokens,
            temperature = temperature,
        )
        val response = try {
            httpPost(endpoint, config.apiKey, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            logWarn("http_io ${error.javaClass.simpleName}")
            return@withContext DeepSeekCallResult.Retryable(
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
        val parsed = parseEnvelope(response.body)
        if (parsed is DeepSeekCallResult.Ok && parsed.usage != null) {
            onUsage(parsed.usage)
        }
        parsed
    }

    companion object {
        private const val TAG = "AinsmailClassify"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private const val MAX_RETRY_AFTER_MS = 5L * 60L * 1000L
        const val DEFAULT_MAX_TOKENS = 256
        const val DEFAULT_TEMPERATURE = 0.1

        internal fun buildRequestJson(
            model: String,
            systemPrompt: String,
            userPrompt: String,
            maxTokens: Int = DEFAULT_MAX_TOKENS,
            temperature: Double = DEFAULT_TEMPERATURE,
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
            put("temperature", temperature)
            put("max_tokens", maxTokens)
            putJsonObject("response_format") {
                put("type", "json_object")
            }
            putJsonObject("thinking") {
                put("type", "disabled")
            }
        }.toString()

        internal fun parseEnvelope(rawBody: String): DeepSeekCallResult {
            val root = runCatching { envelopeJson.parseToJsonElement(rawBody) }.getOrNull() as? JsonObject
                ?: return DeepSeekCallResult.Retryable(RetryableKind.InvalidOutput, "invalid_envelope")
            val usage = parseTokenUsage(root)
            val choices = root["choices"] as? JsonArray
                ?: return DeepSeekCallResult.Retryable(RetryableKind.InvalidOutput, "missing_choices")
            val firstChoice = choices.firstOrNull() as? JsonObject
                ?: return DeepSeekCallResult.Retryable(RetryableKind.InvalidOutput, "empty_choices")
            val message = firstChoice["message"] as? JsonObject
                ?: return DeepSeekCallResult.Retryable(RetryableKind.InvalidOutput, "missing_message")
            val contentPrimitive = message["content"] as? JsonPrimitive
                ?: return DeepSeekCallResult.Retryable(RetryableKind.InvalidOutput, "missing_content")
            if (!contentPrimitive.isString) {
                return DeepSeekCallResult.Retryable(RetryableKind.InvalidOutput, "non_string_content")
            }
            return DeepSeekCallResult.Ok(content = contentPrimitive.content, usage = usage)
        }

        internal fun parseTokenUsage(root: JsonObject): TokenUsage? {
            val usage = root["usage"] as? JsonObject ?: return null
            val prompt = usage.longField("prompt_tokens") ?: 0L
            val completion = usage.longField("completion_tokens") ?: 0L
            val detailsCached = (usage["prompt_tokens_details"] as? JsonObject)?.longField("cached_tokens")
            val cacheHit = usage.longField("prompt_cache_hit_tokens") ?: detailsCached ?: 0L
            val cacheMiss = usage.longField("prompt_cache_miss_tokens") ?: (prompt - cacheHit).coerceAtLeast(0L)
            val tokenUsage = TokenUsage(
                promptTokens = prompt.coerceAtLeast(0L),
                cacheHitTokens = cacheHit.coerceAtLeast(0L),
                cacheMissTokens = cacheMiss.coerceAtLeast(0L),
                completionTokens = completion.coerceAtLeast(0L),
            )
            return if (tokenUsage.isEmpty) null else tokenUsage
        }

        internal fun classifyHttpError(
            statusCode: Int,
            errorBody: String?,
            retryAfterMs: Long?,
        ): DeepSeekCallResult = when (statusCode) {
            401, 403 -> DeepSeekCallResult.Halted(HaltReason.AuthInvalid)
            402 -> DeepSeekCallResult.Halted(HaltReason.InsufficientBalance)
            404 -> DeepSeekCallResult.Halted(HaltReason.BadModel)
            400 -> classifyBadRequest(errorBody)
            429 -> DeepSeekCallResult.Retryable(
                kind = RetryableKind.TransportOrServer,
                reason = "http_429",
                retryAfterMs = retryAfterMs?.coerceIn(0L, MAX_RETRY_AFTER_MS),
            )
            else -> DeepSeekCallResult.Retryable(
                kind = RetryableKind.TransportOrServer,
                reason = "http_$statusCode",
            )
        }

        private fun classifyBadRequest(errorBody: String?): DeepSeekCallResult {
            val detail = extractErrorSummary(errorBody).lowercase()
            return when {
                "invalid_api_key" in detail || "authentication" in detail ->
                    DeepSeekCallResult.Halted(HaltReason.AuthInvalid)
                "insufficient" in detail || "balance" in detail ->
                    DeepSeekCallResult.Halted(HaltReason.InsufficientBalance)
                "model" in detail &&
                    ("not exist" in detail || "not_found" in detail || "does not exist" in detail || "invalid" in detail) ->
                    DeepSeekCallResult.Halted(HaltReason.BadModel)
                else -> DeepSeekCallResult.Retryable(
                    kind = RetryableKind.InvalidOutput,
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

        private fun JsonObject.longField(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private suspend fun defaultHttpPost(
            url: String,
            apiKey: String,
            requestBody: String,
        ): ClassifierHttpResponse {
            val connection = URL(url).openConnection() as HttpURLConnection
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { connection.disconnect() }
            }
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
                cancelHandle?.dispose()
                connection.disconnect()
            }
        }

        internal fun parseRetryAfterMs(header: String?): Long? {
            val seconds = header?.trim()?.toLongOrNull() ?: return null
            if (seconds < 0L) return null
            return seconds.coerceAtMost(MAX_RETRY_AFTER_MS / 1_000L) * 1_000L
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
