package com.ainscel.ainsmail.data.classify

import android.util.Log
import com.ainscel.ainsmail.model.TokenUsage
import com.ainscel.ainsmail.security.SecretStore
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher

/**
 * DeepSeek OpenAI 兼容分类器实现，复用共享 [DeepSeekClient]：
 * - 请求 [DEEPSEEK_CHAT_ENDPOINT]，默认模型 `deepseek-flash`。
 * - 显式关闭思考、启用 JSON 输出与低温度，自动累计 Token 用量。
 */
class DeepSeekClassifier(
    private val client: DeepSeekClient,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : MailClassifier {
    constructor(
        secrets: SecretStore,
        io: CoroutineDispatcher,
        onUsage: (TokenUsage) -> Unit = {},
    ) : this(
        client = DeepSeekClient(secrets = secrets, io = io, onUsage = onUsage),
    )

    constructor(
        configProvider: () -> DeepSeekConfig?,
        io: CoroutineDispatcher,
        endpoint: String = DEEPSEEK_CHAT_ENDPOINT,
        httpPost: suspend (url: String, apiKey: String, requestBody: String) -> ClassifierHttpResponse,
        zone: ZoneId = ZoneId.systemDefault(),
        onUsage: (TokenUsage) -> Unit = {},
        logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
    ) : this(
        client = DeepSeekClient(
            configProvider = configProvider,
            io = io,
            endpoint = endpoint,
            httpPost = httpPost,
            onUsage = onUsage,
            logWarn = logWarn,
        ),
        zone = zone,
    )

    override suspend fun classify(input: ClassificationInput): ClassificationResult {
        val prompts = buildClassificationPrompt(input, zone)
        return when (val call = client.completeJson(prompts.system, prompts.user)) {
            is DeepSeekCallResult.Ok -> {
                parseClassificationContent(call.content)
                    ?: ClassificationResult.Retryable(RetryableKind.InvalidOutput, "invalid_classification_json")
            }
            is DeepSeekCallResult.Retryable -> ClassificationResult.Retryable(
                kind = call.kind,
                reason = call.reason,
                retryAfterMs = call.retryAfterMs,
            )
            is DeepSeekCallResult.Halted -> ClassificationResult.Halted(call.reason)
        }
    }

    private companion object {
        const val TAG = "AinsmailClassify"
    }
}
