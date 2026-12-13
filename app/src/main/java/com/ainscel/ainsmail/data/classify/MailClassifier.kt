package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog

/** 分类器配置。重写 [toString] 绝不暴露密钥原文。 */
data class DeepSeekConfig(
    val apiKey: String,
    val model: String,
) {
    override fun toString(): String = "DeepSeekConfig(model=$model)"
}

/** 管道待分类邮件的轻量投影，不将 Room 实体泄漏进分类层。 */
data class ClassifiableMail(
    val id: String,
    val accountId: String,
    val fromName: String,
    val fromAddress: String,
    val toCsv: String,
    val ccCsv: String,
    val subject: String,
    val timeMillis: Long,
    val bodyReady: Boolean,
)

/** 发给模型的一次完整输入。只包含轻量 Markdown、信头元信息与全局标签词表。 */
data class ClassificationInput(
    val fromName: String,
    val fromAddress: String,
    val toCsv: String,
    val ccCsv: String,
    val subject: String,
    val timeMillis: Long,
    val markdown: String,
    val catalog: TagCatalog,
    /** 为真时启用方案 A「积极收集待定标签」提示词，鼓励对非垃圾邮件主动提炼新短词。 */
    val aggressiveTagging: Boolean = false,
)

enum class HaltReason {
    /** 未填写密钥。不弹错误提示，列表静默不显示「分类中」。 */
    MissingApiKey,

    /** 401/403 密钥无效或无权限。 */
    AuthInvalid,

    /** 402 余额不足。 */
    InsufficientBalance,

    /** 模型名不存在或不可用。 */
    BadModel,
}

enum class RetryableKind {
    /** 网络错误、超时、429 限流或 5xx 服务端异常，触发全局退避。 */
    TransportOrServer,

    /** 模型返回格式不合法或类型越界，仅对该封信退避，不拖累其他邮件。 */
    InvalidOutput,
}

/** 单封邮件分类结果。 */
sealed interface ClassificationResult {
    data class Ok(
        val type: MailType,
        val tags: List<String>,
    ) : ClassificationResult

    data class Retryable(
        val kind: RetryableKind,
        val reason: String,
        val retryAfterMs: Long? = null,
    ) : ClassificationResult

    data class Halted(
        val reason: HaltReason,
    ) : ClassificationResult
}

/** 可替换的邮件分类器接口。本期由 [DeepSeekClassifier] 实现。 */
interface MailClassifier {
    suspend fun classify(input: ClassificationInput): ClassificationResult
}
