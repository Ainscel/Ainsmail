package com.ainscel.ainsmail.data.prefs

import android.content.Context
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_DEFAULT
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_OPTIONS
import com.ainscel.ainsmail.model.AI_CONCURRENCY_DEFAULT
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MAX
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MIN
import com.ainscel.ainsmail.model.AI_MODE_A_AUTO_CLOSE_THRESHOLD
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagCollectionConfig
import com.ainscel.ainsmail.model.TagCollectionScheme
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TokenUsage
import com.ainscel.ainsmail.model.TokenUsageStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AI 分类调度偏好与 Token 用量统计（非密钥，不进加密文件）。
 */
class AiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val collectionLock = Any()
    private val usageLock = Any()

    private val concurrencyFlow = MutableStateFlow(loadConcurrency())
    private val limitFlow = MutableStateFlow(loadAutoClassifyLimit())
    private val collectionFlow = MutableStateFlow(loadCollectionConfig())
    private val usageFlow = MutableStateFlow(loadTokenUsage())

    @Volatile
    private var autoCloseModeAArmed: Boolean = prefs.getBoolean(KEY_AUTO_CLOSE_MODE_A, true)

    val concurrency: StateFlow<Int> = concurrencyFlow.asStateFlow()
    val autoClassifyLimit: StateFlow<Int> = limitFlow.asStateFlow()
    val tagCollection: StateFlow<TagCollectionConfig> = collectionFlow.asStateFlow()
    val tokenUsage: StateFlow<TokenUsageStats> = usageFlow.asStateFlow()

    fun setConcurrency(value: Int) {
        val clamped = value.coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)
        if (concurrencyFlow.value == clamped) return
        prefs.edit().putInt(KEY_CONCURRENCY, clamped).apply()
        concurrencyFlow.value = clamped
    }

    fun setAutoClassifyLimit(limit: Int) {
        val normalized = if (limit in AI_AUTO_CLASSIFY_LIMIT_OPTIONS) limit else AI_AUTO_CLASSIFY_LIMIT_DEFAULT
        if (limitFlow.value == normalized) return
        prefs.edit().putInt(KEY_AUTO_CLASSIFY_LIMIT, normalized).apply()
        limitFlow.value = normalized
    }

    /** 切换待定标签收集的独立开关，保留当前选中的方案 A 或方案 B。 */
    fun setTagCollectionEnabled(enabled: Boolean, currentActiveAndPendingCount: Int? = null) {
        synchronized(collectionLock) {
            val current = collectionFlow.value
            val next = current.copy(enabled = enabled)
            val armAutoClose = enabled &&
                next.scheme == TagCollectionScheme.AggressivePerMail &&
                (currentActiveAndPendingCount == null || currentActiveAndPendingCount < AI_MODE_A_AUTO_CLOSE_THRESHOLD)
            persistCollectionUnlocked(next, armAutoClose)
        }
    }

    /** 切换方案 A / 方案 B（仅二者互斥，不改变当前开关状态）。 */
    fun setTagCollectionScheme(scheme: TagCollectionScheme, currentActiveAndPendingCount: Int? = null) {
        synchronized(collectionLock) {
            val current = collectionFlow.value
            if (current.scheme == scheme) return
            val next = current.copy(scheme = scheme)
            val armAutoClose = next.enabled &&
                scheme == TagCollectionScheme.AggressivePerMail &&
                (currentActiveAndPendingCount == null || currentActiveAndPendingCount < AI_MODE_A_AUTO_CLOSE_THRESHOLD)
            persistCollectionUnlocked(next, armAutoClose)
        }
    }

    /** 方案 A 开启且处于自动托管态，当活跃+待定词数达到阈值时自动关闭开关（保留方案 A 选中态）。 */
    fun maybeAutoCloseModeA(catalog: TagCatalog): Boolean = synchronized(collectionLock) {
        val current = collectionFlow.value
        if (!current.isAggressiveActive || !autoCloseModeAArmed) return false
        if (activeAndPendingTagCount(catalog) < AI_MODE_A_AUTO_CLOSE_THRESHOLD) return false
        persistCollectionUnlocked(current.copy(enabled = false), armAutoClose = false)
        true
    }

    /** 方案 B 批量归纳完成后自动关闭收集开关并解除常规分类暂停（保留方案 B 选中态）。 */
    fun completeBatchBootstrap() {
        synchronized(collectionLock) {
            val current = collectionFlow.value
            if (!current.isBootstrapPaused) return
            persistCollectionUnlocked(current.copy(enabled = false), armAutoClose = false)
        }
    }

    fun recordTokenUsage(usage: TokenUsage) {
        if (usage.isEmpty) return
        synchronized(usageLock) {
            val next = usageFlow.value.plus(usage)
            prefs.edit()
                .putLong(KEY_USAGE_REQUESTS, next.requestCount)
                .putLong(KEY_USAGE_PROMPT, next.promptTokens)
                .putLong(KEY_USAGE_CACHE_HIT, next.cacheHitTokens)
                .putLong(KEY_USAGE_CACHE_MISS, next.cacheMissTokens)
                .putLong(KEY_USAGE_COMPLETION, next.completionTokens)
                .apply()
            usageFlow.value = next
        }
    }

    fun resetTokenUsage() {
        synchronized(usageLock) {
            val zero = TokenUsageStats()
            prefs.edit()
                .putLong(KEY_USAGE_REQUESTS, 0L)
                .putLong(KEY_USAGE_PROMPT, 0L)
                .putLong(KEY_USAGE_CACHE_HIT, 0L)
                .putLong(KEY_USAGE_CACHE_MISS, 0L)
                .putLong(KEY_USAGE_COMPLETION, 0L)
                .apply()
            usageFlow.value = zero
        }
    }

    private fun persistCollectionUnlocked(config: TagCollectionConfig, armAutoClose: Boolean) {
        autoCloseModeAArmed = armAutoClose
        prefs.edit()
            .putBoolean(KEY_COLLECTION_ENABLED, config.enabled)
            .putString(KEY_COLLECTION_SCHEME, config.scheme.name)
            .putBoolean(KEY_AUTO_CLOSE_MODE_A, armAutoClose)
            .apply()
        if (collectionFlow.value != config) {
            collectionFlow.value = config
        }
    }

    private fun loadConcurrency(): Int =
        prefs.getInt(KEY_CONCURRENCY, AI_CONCURRENCY_DEFAULT).coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)

    private fun loadAutoClassifyLimit(): Int {
        val saved = prefs.getInt(KEY_AUTO_CLASSIFY_LIMIT, AI_AUTO_CLASSIFY_LIMIT_DEFAULT)
        return if (saved in AI_AUTO_CLASSIFY_LIMIT_OPTIONS) saved else AI_AUTO_CLASSIFY_LIMIT_DEFAULT
    }

    private fun loadCollectionConfig(): TagCollectionConfig {
        if (prefs.contains(KEY_COLLECTION_ENABLED) || prefs.contains(KEY_COLLECTION_SCHEME)) {
            val enabled = prefs.getBoolean(KEY_COLLECTION_ENABLED, true)
            val schemeName = prefs.getString(KEY_COLLECTION_SCHEME, null)
            val scheme = TagCollectionScheme.entries.firstOrNull { it.name == schemeName }
                ?: TagCollectionScheme.AggressivePerMail
            return TagCollectionConfig(enabled = enabled, scheme = scheme)
        }
        // 兼容旧版单键存储（Off / AggressivePerMail / BatchBootstrap）。
        return when (prefs.getString(LEGACY_KEY_COLLECTION_MODE, null)) {
            "Off" -> TagCollectionConfig(enabled = false, scheme = TagCollectionScheme.AggressivePerMail)
            "BatchBootstrap" -> TagCollectionConfig(enabled = true, scheme = TagCollectionScheme.BatchBootstrap)
            else -> TagCollectionConfig(enabled = true, scheme = TagCollectionScheme.AggressivePerMail)
        }
    }

    private fun loadTokenUsage(): TokenUsageStats = TokenUsageStats(
        requestCount = prefs.getLong(KEY_USAGE_REQUESTS, 0L).coerceAtLeast(0L),
        promptTokens = prefs.getLong(KEY_USAGE_PROMPT, 0L).coerceAtLeast(0L),
        cacheHitTokens = prefs.getLong(KEY_USAGE_CACHE_HIT, 0L).coerceAtLeast(0L),
        cacheMissTokens = prefs.getLong(KEY_USAGE_CACHE_MISS, 0L).coerceAtLeast(0L),
        completionTokens = prefs.getLong(KEY_USAGE_COMPLETION, 0L).coerceAtLeast(0L),
    )

    companion object {
        private const val FILE = "ainsmail-ai"
        private const val KEY_CONCURRENCY = "concurrency"
        private const val KEY_AUTO_CLASSIFY_LIMIT = "auto_classify_limit"
        private const val KEY_COLLECTION_ENABLED = "tag_collection_enabled"
        private const val KEY_COLLECTION_SCHEME = "tag_collection_scheme"
        private const val LEGACY_KEY_COLLECTION_MODE = "tag_collection_mode"
        private const val KEY_AUTO_CLOSE_MODE_A = "auto_close_mode_a"
        private const val KEY_USAGE_REQUESTS = "usage_requests"
        private const val KEY_USAGE_PROMPT = "usage_prompt"
        private const val KEY_USAGE_CACHE_HIT = "usage_cache_hit"
        private const val KEY_USAGE_CACHE_MISS = "usage_cache_miss"
        private const val KEY_USAGE_COMPLETION = "usage_completion"

        @Volatile
        private var sharedInstance: AiPreferences? = null

        fun shared(context: Context): AiPreferences =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: AiPreferences(context.applicationContext).also { sharedInstance = it }
            }
    }
}

fun activeAndPendingTagCount(catalog: TagCatalog): Int =
    catalog.words.count { it.pool == TagPool.Active || it.pool == TagPool.Pending }
