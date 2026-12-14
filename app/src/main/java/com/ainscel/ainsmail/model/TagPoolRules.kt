package com.ainscel.ainsmail.model

const val TAG_DAY_MS: Long = 24L * 60L * 60L * 1000L
const val TAG_ACTIVE_STALE_MS: Long = 180L * TAG_DAY_MS
const val TAG_PENDING_EXPIRE_MS: Long = 45L * TAG_DAY_MS
const val TAG_PENDING_DEBOUNCE_MS: Long = 1L * TAG_DAY_MS
const val TAG_PENDING_DECAY_EXTRA_MS: Long = 5L * TAG_DAY_MS
const val TAG_PENDING_DECAY_FLOOR_MS: Long = 7L * TAG_DAY_MS
const val TAG_PENDING_PROMOTE_COUNT: Int = 4
const val MAIL_TAG_LIMIT: Int = 3

/** 首次安装时，在重点活跃池放入的起点标签。用户可以在设置里删除。 */
fun starterTagWords(nowMillis: Long): List<TagWord> = listOf(
    TagWord(name = "AI", type = MailType.Important, pool = TagPool.Active, lastUsedAt = nowMillis),
    TagWord(name = "同事", type = MailType.Important, pool = TagPool.Active, lastUsedAt = nowMillis),
    TagWord(name = "公司", type = MailType.Important, pool = TagPool.Active, lastUsedAt = nowMillis),
)

data class TagUsageOutcome(
    val catalog: TagCatalog,
    /** 最终落到邮件上的规范写法（命中已有词时沿用池中原大小写）；输入空白时为空。 */
    val canonicalName: String?,
)

sealed interface ManualTagAddOutcome {
    data class Added(val catalog: TagCatalog, val word: TagWord) : ManualTagAddOutcome
    data object Blank : ManualTagAddOutcome
    data object StaleDisallowed : ManualTagAddOutcome
    data class Duplicate(val existing: TagWord) : ManualTagAddOutcome
}

data class TagTargetInput(
    val id: String,
    val type: MailType?,
    val tagNames: List<String>,
)

sealed interface BatchTagPlan {
    data object Blank : BatchTagPlan
    data object EmptyTargets : BatchTagPlan
    data object NeedsType : BatchTagPlan
    data object AtLimit : BatchTagPlan
    data object MixedTypes : BatchTagPlan
    /** 所有目标邮件均已含该标签，无需写邮件也不刷新词池。 */
    data object AlreadyTagged : BatchTagPlan
    data class Ready(
        val canonicalName: String,
        val catalog: TagCatalog,
        val updatedWord: TagWord?,
        val updatedTagsById: Map<String, List<String>>,
    ) : BatchTagPlan
}

data class TagMergeGroup(
    val keep: String,
    val remove: List<String>,
)

data class AppliedTagMerge(
    val keep: String,
    val removed: List<String>,
)

data class TagPoolMergePlan(
    val appliedMerges: List<AppliedTagMerge>,
    val upsertedWords: List<TagWord>,
    val deletedKeys: List<String>,
    val updatedMailTags: Map<String, List<String>>,
)

/**
 * 方案 B 批量归纳新词规划：过滤掉所有池中已存在（忽略大小写）和批内重复的词，生成新待定词（次数为 1）。
 */
fun planDiscoveredPendingTags(
    catalog: TagCatalog,
    discoveredByType: Map<MailType, List<String>>,
    nowMillis: Long,
): List<TagWord> {
    val seenKeys = HashSet<String>(catalog.words.size * 2 + 16)
    for (word in catalog.words) {
        val key = normalizeTagKey(word.name)
        if (key.isNotEmpty()) seenKeys.add(key)
    }
    val created = ArrayList<TagWord>()
    for (type in MailType.entries) {
        val candidates = discoveredByType[type].orEmpty()
        for (raw in candidates) {
            val cleaned = sanitizeTagName(raw)
            val key = normalizeTagKey(cleaned)
            if (key.isEmpty() || !seenKeys.add(key)) continue
            created.add(
                TagWord(
                    name = cleaned,
                    type = type,
                    pool = TagPool.Pending,
                    lastUsedAt = nowMillis,
                    pendingCount = 1,
                    avgIntervalMs = null,
                ),
            )
        }
    }
    return created
}

/**
 * AI 智能整理标签池的纯函数合并规划：
 * - 严格校验 keep / remove 必须均存在于当前词表，自动剔除自合并与冲突环路。
 * - 池状态按「活跃 > 陈旧 > 待定」收敛：陈旧 + 待定合并视作近期复用并复活为活跃；待定 + 待定次数累加，满 4 次自动晋升活跃。
 * - 级联替换所有邮件上被移除的近义词为保留词原写法，自动去重并遵守单封 3 标签上限。
 */
fun planTagPoolMerge(
    catalog: TagCatalog,
    groups: List<TagMergeGroup>,
    mailTagsById: Map<String, List<String>>,
    nowMillis: Long,
): TagPoolMergePlan {
    if (groups.isEmpty() || catalog.words.isEmpty()) {
        return TagPoolMergePlan(emptyList(), emptyList(), emptyList(), emptyMap())
    }
    val keptKeys = HashSet<String>()
    val removedKeys = HashSet<String>()
    val replacementByKey = HashMap<String, String>()
    val appliedByKeepKey = LinkedHashMap<String, MutableList<String>>()
    val keepNameByKey = HashMap<String, String>()
    val upsertedByKey = LinkedHashMap<String, TagWord>()

    for (group in groups) {
        val keepWord = catalog.find(group.keep) ?: continue
        val keepKey = normalizeTagKey(keepWord.name)
        if (keepKey.isEmpty() || keepKey in removedKeys) continue

        val validRemoved = ArrayList<TagWord>()
        val groupSeenRemove = HashSet<String>()
        for (rawRemove in group.remove) {
            val removedWord = catalog.find(rawRemove) ?: continue
            val removeKey = normalizeTagKey(removedWord.name)
            if (removeKey.isEmpty() ||
                removeKey == keepKey ||
                removeKey in removedKeys ||
                removeKey in keptKeys ||
                !groupSeenRemove.add(removeKey)
            ) {
                continue
            }
            validRemoved.add(removedWord)
        }
        if (validRemoved.isEmpty()) continue

        keptKeys.add(keepKey)
        keepNameByKey[keepKey] = keepWord.name
        var merged = upsertedByKey[keepKey] ?: keepWord
        val removedList = appliedByKeepKey.getOrPut(keepKey) { ArrayList(validRemoved.size) }
        for (other in validRemoved) {
            val otherKey = normalizeTagKey(other.name)
            removedKeys.add(otherKey)
            replacementByKey[otherKey] = keepWord.name
            removedList.add(other.name)
            merged = combineTagWords(merged, other, nowMillis)
        }
        upsertedByKey[keepKey] = merged
    }

    if (appliedByKeepKey.isEmpty()) {
        return TagPoolMergePlan(emptyList(), emptyList(), emptyList(), emptyMap())
    }
    val appliedMerges = appliedByKeepKey.map { (keepKey, removed) ->
        AppliedTagMerge(keep = keepNameByKey.getValue(keepKey), removed = removed)
    }

    val updatedMailTags = LinkedHashMap<String, List<String>>()
    for ((mailId, currentTags) in mailTagsById) {
        if (currentTags.isEmpty()) continue
        var changed = false
        val rewritten = ArrayList<String>(MAIL_TAG_LIMIT)
        val seenKeys = HashSet<String>(MAIL_TAG_LIMIT * 2)
        for (tag in currentTags) {
            val key = normalizeTagKey(tag)
            val replaced = replacementByKey[key]
            val targetName = replaced ?: sanitizeTagName(tag)
            if (replaced != null) changed = true
            val targetKey = normalizeTagKey(targetName)
            if (targetKey.isEmpty() || !seenKeys.add(targetKey)) {
                changed = true
                continue
            }
            if (rewritten.size < MAIL_TAG_LIMIT) {
                rewritten.add(targetName)
            } else {
                changed = true
            }
        }
        if (changed && rewritten != currentTags) {
            updatedMailTags[mailId] = rewritten
        }
    }

    return TagPoolMergePlan(
        appliedMerges = appliedMerges,
        upsertedWords = upsertedByKey.values.toList(),
        deletedKeys = removedKeys.toList(),
        updatedMailTags = updatedMailTags,
    )
}

private fun combineTagWords(keep: TagWord, other: TagWord, nowMillis: Long): TagWord {
    val latestUsed = maxOf(keep.lastUsedAt, other.lastUsedAt).let { if (it > 0L) it else nowMillis }
    return when {
        keep.pool == TagPool.Active || other.pool == TagPool.Active -> keep.copy(
            pool = TagPool.Active,
            lastUsedAt = latestUsed,
            pendingCount = 0,
            avgIntervalMs = null,
        )
        (keep.pool == TagPool.Stale && other.pool == TagPool.Pending) ||
            (keep.pool == TagPool.Pending && other.pool == TagPool.Stale) -> keep.copy(
            pool = TagPool.Active,
            lastUsedAt = maxOf(latestUsed, nowMillis),
            pendingCount = 0,
            avgIntervalMs = null,
        )
        keep.pool == TagPool.Stale && other.pool == TagPool.Stale -> keep.copy(
            pool = TagPool.Stale,
            lastUsedAt = latestUsed,
            pendingCount = 0,
            avgIntervalMs = null,
        )
        else -> {
            val totalCount = keep.pendingCount.coerceAtLeast(1) + other.pendingCount.coerceAtLeast(1)
            if (totalCount >= TAG_PENDING_PROMOTE_COUNT) {
                keep.copy(
                    pool = TagPool.Active,
                    lastUsedAt = maxOf(latestUsed, nowMillis),
                    pendingCount = 0,
                    avgIntervalMs = null,
                )
            } else {
                keep.copy(
                    pool = TagPool.Pending,
                    lastUsedAt = latestUsed,
                    pendingCount = totalCount,
                    avgIntervalMs = keep.avgIntervalMs ?: other.avgIntervalMs,
                )
            }
        }
    }
}

data class ModelClassificationPlan(
    val finalTags: List<String>,
    val catalog: TagCatalog,
    val changedWords: List<TagWord>,
)

/**
 * 将模型返回的类型与 0～3 个标签落到词池与邮件标签列表：
 * - 统一清洗、忽略大小写去重、最多保留 [MAIL_TAG_LIMIT] 个，并沿用词池中原写法。
 * - 按邮件时间 [mailTimeMillis] 依次执行 [recordTagUsage]（含 24 小时去抖、陈旧复活、待定晋升）。
 * - 仅返回新增或发生变化的 [TagWord]，避免整表重写。
 */
fun planModelClassification(
    catalog: TagCatalog,
    existingTags: List<String>,
    type: MailType,
    rawTags: List<String>,
    mailTimeMillis: Long,
    nowMillis: Long,
    recentTriggersByKey: Map<String, Collection<Long>> = emptyMap(),
): ModelClassificationPlan {
    val previousByKey = indexWordsByKey(catalog)

    val finalTags = ArrayList<String>(MAIL_TAG_LIMIT)
    val seenKeys = HashSet<String>(MAIL_TAG_LIMIT * 2)
    for (existing in existingTags) {
        val cleaned = sanitizeTagName(existing)
        val key = normalizeTagKey(cleaned)
        if (key.isEmpty() || !seenKeys.add(key)) continue
        finalTags.add(cleaned)
        if (finalTags.size >= MAIL_TAG_LIMIT) break
    }

    var current = catalog
    for (raw in rawTags) {
        if (finalTags.size >= MAIL_TAG_LIMIT) break
        val cleaned = sanitizeTagName(raw)
        val key = normalizeTagKey(cleaned)
        if (key.isEmpty() || !seenKeys.add(key)) continue
        val usage = recordTagUsage(
            catalog = current,
            rawName = cleaned,
            mailType = type,
            eventTimeMillis = mailTimeMillis,
            nowMillis = nowMillis,
            recentTriggers = recentTriggersByKey[key].orEmpty(),
        )
        val canonical = usage.canonicalName ?: continue
        current = usage.catalog
        finalTags.add(canonical)
    }

    return ModelClassificationPlan(
        finalTags = finalTags,
        catalog = current,
        changedWords = diffChangedWords(previousByKey, current),
    )
}

/**
 * 重新整理单封已分类邮件的标签（替换旧标签，保留原分类）：
 * - 已在该邮件上存在的标签沿用词池规范写法，不再重复触发 [recordTagUsage]（避免待定计数重复累加）。
 * - 本次新打上的标签按邮件时间 [mailTimeMillis] 正常刷新词池。
 */
fun planMailRetag(
    catalog: TagCatalog,
    existingTags: List<String>,
    type: MailType,
    rawTags: List<String>,
    mailTimeMillis: Long,
    nowMillis: Long,
    recentTriggersByKey: Map<String, Collection<Long>> = emptyMap(),
): ModelClassificationPlan {
    val previousByKey = indexWordsByKey(catalog)
    val existingKeys = HashSet<String>(existingTags.size * 2)
    for (tag in existingTags) {
        val key = normalizeTagKey(tag)
        if (key.isNotEmpty()) existingKeys.add(key)
    }

    val finalTags = ArrayList<String>(MAIL_TAG_LIMIT)
    val seenKeys = HashSet<String>(MAIL_TAG_LIMIT * 2)
    var current = catalog
    for (raw in rawTags) {
        if (finalTags.size >= MAIL_TAG_LIMIT) break
        val cleaned = sanitizeTagName(raw)
        val key = normalizeTagKey(cleaned)
        if (key.isEmpty() || !seenKeys.add(key)) continue
        if (key in existingKeys) {
            finalTags.add(current.canonicalName(cleaned))
        } else {
            val usage = recordTagUsage(
                catalog = current,
                rawName = cleaned,
                mailType = type,
                eventTimeMillis = mailTimeMillis,
                nowMillis = nowMillis,
                recentTriggers = recentTriggersByKey[key].orEmpty(),
            )
            val canonical = usage.canonicalName ?: continue
            current = usage.catalog
            finalTags.add(canonical)
        }
    }

    return ModelClassificationPlan(
        finalTags = finalTags,
        catalog = current,
        changedWords = diffChangedWords(previousByKey, current),
    )
}

private fun indexWordsByKey(catalog: TagCatalog): Map<String, TagWord> {
    val map = HashMap<String, TagWord>(catalog.words.size * 2)
    for (word in catalog.words) {
        map[normalizeTagKey(word.name)] = word
    }
    return map
}

private fun diffChangedWords(previousByKey: Map<String, TagWord>, updated: TagCatalog): List<TagWord> {
    val changed = ArrayList<TagWord>()
    for (word in updated.words) {
        val key = normalizeTagKey(word.name)
        if (previousByKey[key] != word) changed.add(word)
    }
    return changed
}

/**
 * 批量给邮件打标签的统一校验与规划（UI 归约与本地持久化共用，避免规则漂移）。
 */
fun planBatchTagAddition(
    catalog: TagCatalog,
    targets: List<TagTargetInput>,
    rawName: String,
    nowMillis: Long,
): BatchTagPlan {
    val cleaned = sanitizeTagName(rawName)
    if (cleaned.isEmpty()) return BatchTagPlan.Blank
    if (targets.isEmpty()) return BatchTagPlan.EmptyTargets
    if (targets.any { it.type == null }) return BatchTagPlan.NeedsType

    val existing = catalog.find(cleaned)
    val canonical = existing?.name ?: cleaned
    val key = normalizeTagKey(canonical)

    val updates = LinkedHashMap<String, List<String>>(targets.size)
    for (target in targets) {
        if (target.tagNames.any { normalizeTagKey(it) == key }) continue
        if (target.tagNames.size >= MAIL_TAG_LIMIT) return BatchTagPlan.AtLimit
        updates[target.id] = target.tagNames + canonical
    }
    if (updates.isEmpty()) return BatchTagPlan.AlreadyTagged

    val poolType = existing?.type
        ?: targets.mapNotNull { it.type }.toSet().singleOrNull()
        ?: return BatchTagPlan.MixedTypes

    val usage = recordTagUsage(
        catalog = catalog,
        rawName = canonical,
        mailType = poolType,
        eventTimeMillis = nowMillis,
        nowMillis = nowMillis,
    )
    return BatchTagPlan.Ready(
        canonicalName = canonical,
        catalog = usage.catalog,
        updatedWord = usage.catalog.find(canonical),
        updatedTagsById = updates,
    )
}

/**
 * 邮件使用一个标签后更新标签池（模型返回与手动打标共用）。
 * - 匹配已有词忽略英文字母大小写，并沿用池中原写法与所属类型。
 * - 活跃词刷新最近使用时间；陈旧词立刻回到活跃池。
 * - 待定词按邮件时间 [eventTimeMillis] 做 24 小时去抖与乱序保护，满 4 次升入活跃池。
 * - 新词进入 [mailType] 的待定池，次数为 1。
 */
fun recordTagUsage(
    catalog: TagCatalog,
    rawName: String,
    mailType: MailType,
    eventTimeMillis: Long,
    nowMillis: Long,
    recentTriggers: Collection<Long> = emptyList(),
): TagUsageOutcome {
    val trimmed = sanitizeTagName(rawName)
    if (trimmed.isEmpty()) return TagUsageOutcome(catalog, null)
    val triggerAt = if (eventTimeMillis > 0L) eventTimeMillis else nowMillis
    val key = normalizeTagKey(trimmed)
    val index = catalog.words.indexOfFirst { normalizeTagKey(it.name) == key }
    if (index < 0) {
        val created = TagWord(
            name = trimmed,
            type = mailType,
            pool = TagPool.Pending,
            lastUsedAt = triggerAt,
            pendingCount = 1,
            avgIntervalMs = null,
        )
        return TagUsageOutcome(
            catalog = catalog.copy(words = catalog.words + created),
            canonicalName = created.name,
        )
    }
    val existing = catalog.words[index]
    val updated = when (existing.pool) {
        TagPool.Active -> existing.copy(
            lastUsedAt = maxOf(existing.lastUsedAt, nowMillis),
            pendingCount = 0,
            avgIntervalMs = null,
        )
        TagPool.Stale -> existing.copy(
            pool = TagPool.Active,
            lastUsedAt = maxOf(existing.lastUsedAt, nowMillis),
            pendingCount = 0,
            avgIntervalMs = null,
        )
        TagPool.Pending -> advancePending(existing, triggerAt, nowMillis, recentTriggers)
    }
    if (updated == existing) {
        return TagUsageOutcome(catalog = catalog, canonicalName = existing.name)
    }
    val nextWords = catalog.words.toMutableList()
    nextWords[index] = updated
    return TagUsageOutcome(
        catalog = catalog.copy(words = nextWords),
        canonicalName = existing.name,
    )
}

/**
 * 衰减与过期检查：
 * - 活跃词 180 天未使用 -> 同类型陈旧池。
 * - 待定词次数 == 1 且 45 天未出现 -> 删除。
 * - 待定词次数 >= 2 且距上次触发达到 max(平均间隔 + 5 天, 7 天) -> 次数减 1，上次触发时间重置为 [nowMillis]。
 *   若无任何词发生变化，返回原 [catalog] 实例。
 */
fun sweepTagCatalog(catalog: TagCatalog, nowMillis: Long): TagCatalog {
    if (catalog.words.isEmpty()) return catalog
    var changed = false
    val nextWords = ArrayList<TagWord>(catalog.words.size)
    for (word in catalog.words) {
        when (word.pool) {
            TagPool.Active -> {
                if (word.lastUsedAt > 0L && nowMillis - word.lastUsedAt >= TAG_ACTIVE_STALE_MS) {
                    nextWords.add(word.copy(pool = TagPool.Stale, pendingCount = 0, avgIntervalMs = null))
                    changed = true
                } else {
                    nextWords.add(word)
                }
            }
            TagPool.Stale -> nextWords.add(word)
            TagPool.Pending -> {
                val count = word.pendingCount.coerceAtLeast(1)
                if (count == 1) {
                    if (word.lastUsedAt > 0L && nowMillis - word.lastUsedAt >= TAG_PENDING_EXPIRE_MS) {
                        changed = true
                    } else {
                        val normalized = if (word.pendingCount == 1 && word.avgIntervalMs == null) {
                            word
                        } else {
                            changed = true
                            word.copy(pendingCount = 1, avgIntervalMs = null)
                        }
                        nextWords.add(normalized)
                    }
                } else {
                    val threshold = pendingDecayThresholdMs(word.avgIntervalMs)
                    if (word.lastUsedAt > 0L && nowMillis - word.lastUsedAt >= threshold) {
                        val nextCount = count - 1
                        nextWords.add(
                            word.copy(
                                pendingCount = nextCount,
                                lastUsedAt = nowMillis,
                                avgIntervalMs = if (nextCount <= 1) null else word.avgIntervalMs,
                            ),
                        )
                        changed = true
                    } else {
                        nextWords.add(word)
                    }
                }
            }
        }
    }
    return if (changed) catalog.copy(words = nextWords) else catalog
}

/** 待定词次数 >= 2 时的静默衰减阈值：至少 7 天，避免短时间连发把阈值压得过低。 */
fun pendingDecayThresholdMs(avgIntervalMs: Long?): Long =
    maxOf((avgIntervalMs ?: 0L) + TAG_PENDING_DECAY_EXTRA_MS, TAG_PENDING_DECAY_FLOOR_MS)

/** 设置里手动往活跃池或待定池新增标签。陈旧池不允许手动新增；同名（忽略大小写）不允许重复创建。 */
fun addManualTag(
    catalog: TagCatalog,
    rawName: String,
    type: MailType,
    targetPool: TagPool,
    nowMillis: Long,
): ManualTagAddOutcome {
    if (targetPool == TagPool.Stale) return ManualTagAddOutcome.StaleDisallowed
    val trimmed = sanitizeTagName(rawName)
    if (trimmed.isEmpty()) return ManualTagAddOutcome.Blank
    catalog.find(trimmed)?.let { return ManualTagAddOutcome.Duplicate(it) }
    val word = when (targetPool) {
        TagPool.Active -> TagWord(
            name = trimmed,
            type = type,
            pool = TagPool.Active,
            lastUsedAt = nowMillis,
            pendingCount = 0,
            avgIntervalMs = null,
        )
        TagPool.Pending -> TagWord(
            name = trimmed,
            type = type,
            pool = TagPool.Pending,
            lastUsedAt = nowMillis,
            pendingCount = 1,
            avgIntervalMs = null,
        )
        TagPool.Stale -> return ManualTagAddOutcome.StaleDisallowed
    }
    return ManualTagAddOutcome.Added(
        catalog = catalog.copy(words = catalog.words + word),
        word = word,
    )
}

private fun advancePending(
    existing: TagWord,
    triggerAt: Long,
    nowMillis: Long,
    recentTriggers: Collection<Long> = emptyList(),
): TagWord {
    if (recentTriggers.isNotEmpty()) {
        for (seenAt in recentTriggers) {
            if (seenAt > 0L && kotlin.math.abs(triggerAt - seenAt) < TAG_PENDING_DEBOUNCE_MS) {
                return existing
            }
        }
    }
    val count = existing.pendingCount.coerceAtLeast(1)
    if (existing.lastUsedAt <= 0L) {
        val nextCount = count + 1
        return if (nextCount >= TAG_PENDING_PROMOTE_COUNT) {
            existing.copy(
                pool = TagPool.Active,
                lastUsedAt = maxOf(triggerAt, nowMillis),
                pendingCount = 0,
                avgIntervalMs = null,
            )
        } else {
            existing.copy(lastUsedAt = triggerAt, pendingCount = nextCount)
        }
    }
    val diff = triggerAt - existing.lastUsedAt
    if (diff < 0L) {
        // 历史邮件乱序到达：仅与最近一次触发做 24h 去抖，不产生负间隔也不拉低已有平均间隔。
        // 批量分类历史邮件时应按 timeMillis 升序喂入，避免同一天多封旧信绕过去抖连续计次。
        if (-diff < TAG_PENDING_DEBOUNCE_MS) return existing
        val nextCount = count + 1
        return if (nextCount >= TAG_PENDING_PROMOTE_COUNT) {
            existing.copy(
                pool = TagPool.Active,
                lastUsedAt = maxOf(existing.lastUsedAt, nowMillis),
                pendingCount = 0,
                avgIntervalMs = null,
            )
        } else {
            existing.copy(pendingCount = nextCount)
        }
    }
    if (diff < TAG_PENDING_DEBOUNCE_MS) return existing
    val nextCount = count + 1
    if (nextCount >= TAG_PENDING_PROMOTE_COUNT) {
        return existing.copy(
            pool = TagPool.Active,
            lastUsedAt = maxOf(triggerAt, nowMillis),
            pendingCount = 0,
            avgIntervalMs = null,
        )
    }
    val prevIntervals = (count - 1).coerceAtLeast(0)
    val nextAvg = if (prevIntervals == 0 || existing.avgIntervalMs == null) {
        diff
    } else {
        (existing.avgIntervalMs * prevIntervals + diff) / (prevIntervals + 1)
    }
    return existing.copy(
        lastUsedAt = triggerAt,
        pendingCount = nextCount,
        avgIntervalMs = nextAvg,
    )
}
