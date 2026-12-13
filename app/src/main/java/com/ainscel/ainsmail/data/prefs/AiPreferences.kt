package com.ainscel.ainsmail.data.prefs

import android.content.Context
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_DEFAULT
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_OPTIONS
import com.ainscel.ainsmail.model.AI_CONCURRENCY_DEFAULT
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MAX
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MIN
import com.ainscel.ainsmail.model.AI_MODE_A_AUTO_CLOSE_THRESHOLD
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagCollectionMode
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
    private val usageLock = Any()

    private val concurrencyFlow = MutableStateFlow(loadConcurrency())
    private val limitFlow = MutableStateFlow(loadAutoClassifyLimit())
    private val modeFlow = MutableStateFlow(loadCollectionMode())
    private val usageFlow = MutableStateFlow(loadTokenUsage())

    @Volatile
    private var autoCloseModeAArmed: Boolean = prefs.getBoolean(KEY_AUTO_CLOSE_MODE_A, true)

    val concurrency: StateFlow<Int> = concurrencyFlow.asStateFlow()
    val autoClassifyLimit: StateFlow<Int> = limitFlow.asStateFlow()
    val tagCollectionMode: StateFlow<TagCollectionMode> = modeFlow.asStateFlow()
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

    /**
     * 切换待定标签收集模式。
     * 用户手动选回方案 A 时，若当时词量已经足够则不再立刻强关；若词量不足则重新启用达量自动关闭。
     */
    fun setTagCollectionMode(mode: TagCollectionMode, currentActiveAndPendingCount: Int? = null) {
        val armAutoClose = when (mode) {
            TagCollectionMode.AggressivePerMail ->
                currentActiveAndPendingCount == null || currentActiveAndPendingCount < AI_MODE_A_AUTO_CLOSE_THRESHOLD
            TagCollectionMode.Off,
            TagCollectionMode.BatchBootstrap,
            -> false
        }
        autoCloseModeAArmed = armAutoClose
        prefs.edit()
            .putString(KEY_COLLECTION_MODE, mode.name)
            .putBoolean(KEY_AUTO_CLOSE_MODE_A, armAutoClose)
            .apply()
        if (modeFlow.value != mode) {
            modeFlow.value = mode
        }
    }

    /** 方案 A 处于自动托管态且活跃+待定词数达到阈值时，自动关闭收集模式。 */
    fun maybeAutoCloseModeA(catalog: TagCatalog): Boolean {
        if (modeFlow.value != TagCollectionMode.AggressivePerMail || !autoCloseModeAArmed) return false
        val count = activeAndPendingTagCount(catalog)
        if (count < AI_MODE_A_AUTO_CLOSE_THRESHOLD) return false
        autoCloseModeAArmed = false
        prefs.edit()
            .putString(KEY_COLLECTION_MODE, TagCollectionMode.Off.name)
            .putBoolean(KEY_AUTO_CLOSE_MODE_A, false)
            .apply()
        modeFlow.value = TagCollectionMode.Off
        return true
    }

    /** 方案 B 批量归纳完成后自动切回关闭态，解除常规分类暂停。 */
    fun completeBatchBootstrap() {
        if (modeFlow.value != TagCollectionMode.BatchBootstrap) return
        autoCloseModeAArmed = false
        prefs.edit()
            .putString(KEY_COLLECTION_MODE, TagCollectionMode.Off.name)
            .putBoolean(KEY_AUTO_CLOSE_MODE_A, false)
            .apply()
        modeFlow.value = TagCollectionMode.Off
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

    private fun loadConcurrency(): Int =
        prefs.getInt(KEY_CONCURRENCY, AI_CONCURRENCY_DEFAULT).coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)

    private fun loadAutoClassifyLimit(): Int {
        val saved = prefs.getInt(KEY_AUTO_CLASSIFY_LIMIT, AI_AUTO_CLASSIFY_LIMIT_DEFAULT)
        return if (saved in AI_AUTO_CLASSIFY_LIMIT_OPTIONS) saved else AI_AUTO_CLASSIFY_LIMIT_DEFAULT
    }

    private fun loadCollectionMode(): TagCollectionMode {
        val saved = prefs.getString(KEY_COLLECTION_MODE, null)
            ?: return TagCollectionMode.AggressivePerMail
        return TagCollectionMode.entries.firstOrNull { it.name == saved }
            ?: TagCollectionMode.AggressivePerMail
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
        private const val KEY_COLLECTION_MODE = "tag_collection_mode"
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
