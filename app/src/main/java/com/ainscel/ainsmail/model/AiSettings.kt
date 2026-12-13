package com.ainscel.ainsmail.model

const val AI_CONCURRENCY_MIN = 1
const val AI_CONCURRENCY_MAX = 10
const val AI_CONCURRENCY_DEFAULT = 4

/** 自动分类上限选项；0 表示全部未分类收件箱邮件。 */
val AI_AUTO_CLASSIFY_LIMIT_OPTIONS: List<Int> = listOf(20, 30, 50, 100, 0)
const val AI_AUTO_CLASSIFY_LIMIT_DEFAULT = 30

/** 批量工具（方案 B 归纳、补打无标签、最新邮件重整理）单次最多扫描的收件箱封数上限。 */
const val AI_BATCH_TAG_SAMPLE_CAP = 60

/** 根据自动分类上限计算批量标签工具的实际样本数：「全部（0）」与「100」统一收敛到 [AI_BATCH_TAG_SAMPLE_CAP]。 */
fun effectiveBatchTagLimit(autoClassifyLimit: Int): Int =
    if (autoClassifyLimit > 0) autoClassifyLimit.coerceAtMost(AI_BATCH_TAG_SAMPLE_CAP) else AI_BATCH_TAG_SAMPLE_CAP

/** 方案 A 活跃+待定词总量达到此阈值后自动切回关闭态。 */
const val AI_MODE_A_AUTO_CLOSE_THRESHOLD = 15

/** 模型服务不可继续自动运行的终止原因（领域枚举，供数据层与界面层共用）。 */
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

/** 待定标签收集方案（方案 A 与方案 B 互斥）。 */
enum class TagCollectionScheme {
    /** 方案 A：积极收集待定标签（逐封放宽新增限制，活跃+待定词足够时自动关闭开关）。 */
    AggressivePerMail,

    /** 方案 B：批量归纳建池（开启时暂停常规分类，待批量归纳完成后自动关闭开关并恢复常规分类）。 */
    BatchBootstrap,
}

/** 待定标签收集配置：独立开关 [enabled] 与互斥方案 [scheme]。 */
data class TagCollectionConfig(
    val enabled: Boolean = true,
    val scheme: TagCollectionScheme = TagCollectionScheme.AggressivePerMail,
) {
    val isAggressiveActive: Boolean
        get() = enabled && scheme == TagCollectionScheme.AggressivePerMail

    val isBootstrapPaused: Boolean
        get() = enabled && scheme == TagCollectionScheme.BatchBootstrap
}

/** 单次模型调用返回的 Token 用量。 */
data class TokenUsage(
    val promptTokens: Long = 0L,
    val cacheHitTokens: Long = 0L,
    val cacheMissTokens: Long = 0L,
    val completionTokens: Long = 0L,
) {
    val totalTokens: Long
        get() = promptTokens + completionTokens

    val isEmpty: Boolean
        get() = promptTokens <= 0L && completionTokens <= 0L && cacheHitTokens <= 0L && cacheMissTokens <= 0L
}

/** 本地累计的 DeepSeek Token 消耗统计。 */
data class TokenUsageStats(
    val requestCount: Long = 0L,
    val promptTokens: Long = 0L,
    val cacheHitTokens: Long = 0L,
    val cacheMissTokens: Long = 0L,
    val completionTokens: Long = 0L,
) {
    val totalTokens: Long
        get() = promptTokens + completionTokens

    /** 缓存命中率（0..100），尚无输入 Token 时返回 0。 */
    val cacheHitPercent: Int
        get() = if (promptTokens <= 0L) 0 else ((cacheHitTokens * 100L) / promptTokens).toInt().coerceIn(0, 100)

    fun plus(usage: TokenUsage): TokenUsageStats = TokenUsageStats(
        requestCount = requestCount + 1L,
        promptTokens = promptTokens + usage.promptTokens.coerceAtLeast(0L),
        cacheHitTokens = cacheHitTokens + usage.cacheHitTokens.coerceAtLeast(0L),
        cacheMissTokens = cacheMissTokens + usage.cacheMissTokens.coerceAtLeast(0L),
        completionTokens = completionTokens + usage.completionTokens.coerceAtLeast(0L),
    )
}
