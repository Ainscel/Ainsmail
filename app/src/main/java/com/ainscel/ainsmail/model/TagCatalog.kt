package com.ainscel.ainsmail.model

import java.util.Locale

/**
 * 一个词只属于一个类型的一个池。所有账号共用。
 * 规则转移写在 [TagPoolRules.kt] 的纯函数里，不写进邮件记录。
 */
data class TagWord(
    val name: String,
    val type: MailType,
    val pool: TagPool,
    /** 最近一次被邮件使用、手动加入或衰减重置的时刻（epoch millis）。 */
    val lastUsedAt: Long = 0L,
    /** 待定池出现次数（>= 1）；非待定池为 0。 */
    val pendingCount: Int = 0,
    /** 待定池相邻两次有效触发的时间差均值（millis）；次数 < 2 时为空。 */
    val avgIntervalMs: Long? = null,
)

/** 清洗控制字符（含数据库分隔符）与首尾空白，保证词池与邮件标签列同口径。 */
fun sanitizeTagName(raw: String): String {
    var hasControl = false
    for (i in 0 until raw.length) {
        if (raw[i].isISOControl()) {
            hasControl = true
            break
        }
    }
    if (!hasControl) return raw.trim()
    val builder = StringBuilder(raw.length)
    for (i in 0 until raw.length) {
        val ch = raw[i]
        builder.append(if (ch.isISOControl()) ' ' else ch)
    }
    return builder.toString().trim()
}

/** 忽略首尾空白、控制字符与英文字母大小写的唯一键。 */
fun normalizeTagKey(name: String): String = sanitizeTagName(name).lowercase(Locale.ROOT)

data class TagCatalog(
    val words: List<TagWord>,
) {
    private val byKey: Map<String, TagWord> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (words.isEmpty()) {
            emptyMap()
        } else {
            val map = HashMap<String, TagWord>(words.size * 2)
            for (word in words) {
                val key = normalizeTagKey(word.name)
                if (key.isNotEmpty()) map.putIfAbsent(key, word)
            }
            map
        }
    }

    fun find(name: String): TagWord? {
        val key = normalizeTagKey(name)
        if (key.isEmpty()) return null
        return byKey[key]
    }

    /** 命中池中已有词时返回池中原写法（保留大小写），否则返回清洗后的输入词。 */
    fun canonicalName(name: String): String = find(name)?.name ?: sanitizeTagName(name)

    fun poolOf(name: String): TagPool? = find(name)?.pool
}
