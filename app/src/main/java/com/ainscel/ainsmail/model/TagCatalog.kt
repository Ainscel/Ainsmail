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

/** 忽略首尾空白与英文字母大小写的唯一键。 */
fun normalizeTagKey(name: String): String = name.trim().lowercase(Locale.ROOT)

data class TagCatalog(
    val words: List<TagWord>,
) {
    fun find(name: String): TagWord? {
        val key = normalizeTagKey(name)
        if (key.isEmpty()) return null
        return words.find { normalizeTagKey(it.name) == key }
    }

    /** 命中池中已有词时返回池中原写法（保留大小写），否则返回去空白后的输入词。 */
    fun canonicalName(name: String): String = find(name)?.name ?: name.trim()

    fun poolOf(name: String): TagPool? = find(name)?.pool

    /** 词已经在目录里时不动。新词进指定类型的待定池。 */
    fun withPending(name: String, type: MailType, nowMillis: Long = 0L): TagCatalog {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || find(trimmed) != null) return this
        return copy(
            words = words + TagWord(
                name = trimmed,
                type = type,
                pool = TagPool.Pending,
                lastUsedAt = nowMillis,
                pendingCount = 1,
                avgIntervalMs = null,
            ),
        )
    }
}
