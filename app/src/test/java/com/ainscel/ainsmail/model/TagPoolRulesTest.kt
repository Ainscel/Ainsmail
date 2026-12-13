package com.ainscel.ainsmail.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TagPoolRulesTest {
    private fun day(n: Long): Long = 1_700_000_000_000L + n * TAG_DAY_MS

    @Test
    fun activeWordTurnsStaleAfter180DaysAndResurrectsOnReuse() {
        val initial = TagCatalog(starterTagWords(day(0)))

        val at179 = sweepTagCatalog(initial, day(179))
        assertSame(initial, at179)
        assertEquals(TagPool.Active, at179.find("AI")?.pool)

        val at180 = sweepTagCatalog(initial, day(180))
        assertEquals(TagPool.Stale, at180.find("AI")?.pool)
        assertEquals(MailType.Important, at180.find("AI")?.type)

        // 跨类型且小写复用：应沿用原词 "AI" 与原类型 Important，并回到活跃池。
        val reused = recordTagUsage(
            catalog = at180,
            rawName = " ai ",
            mailType = MailType.Promo,
            eventTimeMillis = day(200),
            nowMillis = day(200),
        )
        assertEquals("AI", reused.canonicalName)
        val word = reused.catalog.find("AI")!!
        assertEquals(TagPool.Active, word.pool)
        assertEquals(MailType.Important, word.type)
        assertEquals(day(200), word.lastUsedAt)
        assertNull(reused.catalog.find("AI")?.avgIntervalMs)

        // 重新开始 180 天滚动计时。
        assertEquals(TagPool.Active, sweepTagCatalog(reused.catalog, day(379)).find("AI")?.pool)
        assertEquals(TagPool.Stale, sweepTagCatalog(reused.catalog, day(380)).find("AI")?.pool)
    }

    @Test
    fun pendingCountOneExpiresAfter45Days() {
        val created = recordTagUsage(
            catalog = TagCatalog(emptyList()),
            rawName = "课程",
            mailType = MailType.Important,
            eventTimeMillis = day(0),
            nowMillis = day(0),
        )
        assertEquals("课程", created.canonicalName)
        val word = created.catalog.find("课程")!!
        assertEquals(TagPool.Pending, word.pool)
        assertEquals(1, word.pendingCount)
        assertNull(word.avgIntervalMs)

        assertNotNull(sweepTagCatalog(created.catalog, day(44)).find("课程"))
        assertNull(sweepTagCatalog(created.catalog, day(45)).find("课程"))
    }

    @Test
    fun pendingDecayFollowsPrdExampleAndResets45DayWindowAtCountOne() {
        // 第 0 天第 1 次出现。
        var catalog = recordTagUsage(
            TagCatalog(emptyList()),
            "课程",
            MailType.Important,
            eventTimeMillis = day(0),
            nowMillis = day(0),
        ).catalog
        // 第 10 天第 2 次出现：次数 2，平均间隔 10 天，静默阈值 15 天。
        catalog = recordTagUsage(
            catalog,
            "课程",
            MailType.Important,
            eventTimeMillis = day(10),
            nowMillis = day(10),
        ).catalog
        val afterSecond = catalog.find("课程")!!
        assertEquals(2, afterSecond.pendingCount)
        assertEquals(10L * TAG_DAY_MS, afterSecond.avgIntervalMs)
        assertEquals(15L * TAG_DAY_MS, pendingDecayThresholdMs(afterSecond.avgIntervalMs))

        // 第 24 天（沉默 14 天）仍为 2。
        assertEquals(2, sweepTagCatalog(catalog, day(24)).find("课程")?.pendingCount)

        // 第 25 天（沉默 15 天）衰减回 1，并把上次触发时间重置为第 25 天。
        val decayed = sweepTagCatalog(catalog, day(25))
        val decayedWord = decayed.find("课程")!!
        assertEquals(1, decayedWord.pendingCount)
        assertEquals(day(25), decayedWord.lastUsedAt)
        assertNull(decayedWord.avgIntervalMs)

        // 从第 25 天重新计算 45 天：第 69 天仍在，第 70 天删除。
        assertNotNull(sweepTagCatalog(decayed, day(69)).find("课程"))
        assertNull(sweepTagCatalog(decayed, day(70)).find("课程"))
    }

    @Test
    fun pendingPromotesToActiveOnFourthEffectiveTrigger() {
        var catalog = TagCatalog(emptyList())
        val triggerDays = listOf(0L, 5L, 15L, 20L)
        for ((index, d) in triggerDays.withIndex()) {
            catalog = recordTagUsage(
                catalog = catalog,
                rawName = "账单",
                mailType = MailType.Notice,
                eventTimeMillis = day(d),
                nowMillis = day(d),
            ).catalog
            val word = catalog.find("账单")!!
            if (index < 3) {
                assertEquals(TagPool.Pending, word.pool)
                assertEquals(index + 1, word.pendingCount)
            } else {
                assertEquals(TagPool.Active, word.pool)
                assertEquals(MailType.Notice, word.type)
                assertEquals(0, word.pendingCount)
                assertNull(word.avgIntervalMs)
                assertEquals(day(20), word.lastUsedAt)
            }
        }
    }

    @Test
    fun pendingDebouncesWithin24HoursAndProtectsOutOfOrderHistory() {
        var catalog = recordTagUsage(
            TagCatalog(emptyList()),
            "周报",
            MailType.Promo,
            eventTimeMillis = day(20),
            nowMillis = day(20),
        ).catalog

        // 同一天内 6 小时后再出现：去抖，不加次。
        catalog = recordTagUsage(
            catalog,
            "周报",
            MailType.Promo,
            eventTimeMillis = day(20) + 6L * 3_600_000L,
            nowMillis = day(20) + 6L * 3_600_000L,
        ).catalog
        assertEquals(1, catalog.find("周报")?.pendingCount)

        // 历史邮件乱序到达（10 天前）：计次加 1，但不产生负间隔，lastUsedAt 保留最新时间。
        catalog = recordTagUsage(
            catalog,
            "周报",
            MailType.Promo,
            eventTimeMillis = day(10),
            nowMillis = day(20),
        ).catalog
        val afterOutOfOrder = catalog.find("周报")!!
        assertEquals(2, afterOutOfOrder.pendingCount)
        assertEquals(day(20), afterOutOfOrder.lastUsedAt)
        assertNull(afterOutOfOrder.avgIntervalMs)
        // 即使没有平均间隔，静默阈值也至少 7 天。
        assertEquals(7L * TAG_DAY_MS, pendingDecayThresholdMs(afterOutOfOrder.avgIntervalMs))

        // 1 天后再来一封：平均间隔 1 天，但静默阈值被 7 天下限兜住。
        catalog = recordTagUsage(
            catalog,
            "周报",
            MailType.Promo,
            eventTimeMillis = day(21),
            nowMillis = day(21),
        ).catalog
        val afterShortGap = catalog.find("周报")!!
        assertEquals(3, afterShortGap.pendingCount)
        assertEquals(1L * TAG_DAY_MS, afterShortGap.avgIntervalMs)
        assertEquals(7L * TAG_DAY_MS, pendingDecayThresholdMs(afterShortGap.avgIntervalMs))
        assertEquals(3, sweepTagCatalog(catalog, day(27)).find("周报")?.pendingCount)
        assertEquals(2, sweepTagCatalog(catalog, day(28)).find("周报")?.pendingCount)
    }

    @Test
    fun pendingCountThreeOnlyDropsOneStepPerSilencePeriod() {
        var catalog = TagCatalog(emptyList())
        catalog = recordTagUsage(catalog, "旅行", MailType.Important, day(0), day(0)).catalog
        catalog = recordTagUsage(catalog, "旅行", MailType.Important, day(10), day(10)).catalog
        catalog = recordTagUsage(catalog, "旅行", MailType.Important, day(20), day(20)).catalog
        assertEquals(3, catalog.find("旅行")?.pendingCount)

        // 即使一次跳过 100 天，单次检查也只扣 1 次并把 lastUsedAt 重置到当前时刻，不直接归零。
        val swept = sweepTagCatalog(catalog, day(120))
        val word = swept.find("旅行")!!
        assertEquals(2, word.pendingCount)
        assertEquals(day(120), word.lastUsedAt)
        assertEquals(10L * TAG_DAY_MS, word.avgIntervalMs)
    }

    @Test
    fun manualAddAndRemoveFollowPoolBoundaries() {
        val base = TagCatalog(starterTagWords(day(0)))

        assertEquals(
            ManualTagAddOutcome.Blank,
            addManualTag(base, "   ", MailType.Important, TagPool.Active, day(1)),
        )
        assertEquals(
            ManualTagAddOutcome.StaleDisallowed,
            addManualTag(base, "旧词", MailType.Important, TagPool.Stale, day(1)),
        )

        val dup = addManualTag(base, "ai", MailType.Promo, TagPool.Pending, day(1))
        assertTrue(dup is ManualTagAddOutcome.Duplicate)
        assertEquals("AI", (dup as ManualTagAddOutcome.Duplicate).existing.name)

        val addedPending = addManualTag(base, " 报销 ", MailType.Notice, TagPool.Pending, day(2))
        assertTrue(addedPending is ManualTagAddOutcome.Added)
        val afterAdd = (addedPending as ManualTagAddOutcome.Added).catalog
        val word = afterAdd.find("报销")!!
        assertEquals(TagPool.Pending, word.pool)
        assertEquals(1, word.pendingCount)
        assertEquals(day(2), word.lastUsedAt)
    }

    @Test
    fun batchTagPlanValidatesSanitizesAndSkipsAlreadyTagged() {
        val staleCatalog = TagCatalog(
            listOf(TagWord("AI", MailType.Important, TagPool.Stale, lastUsedAt = day(0))),
        )
        // 所有目标邮件都已有该标签时，不应刷新词池（陈旧词保持陈旧）。
        val alreadyTagged = planBatchTagAddition(
            catalog = staleCatalog,
            targets = listOf(TagTargetInput("m1", MailType.Important, listOf("ai"))),
            rawName = " AI ",
            nowMillis = day(10),
        )
        assertEquals(BatchTagPlan.AlreadyTagged, alreadyTagged)
        assertEquals(TagPool.Stale, staleCatalog.find("AI")?.pool)

        // 控制字符（含数据库分隔符 \u001f）统一清洗为空格并 trim。
        val sanitized = planBatchTagAddition(
            catalog = staleCatalog,
            targets = listOf(TagTargetInput("m1", MailType.Notice, emptyList())),
            rawName = "\u001f项目\u001f进度\n",
            nowMillis = day(10),
        )
        assertTrue(sanitized is BatchTagPlan.Ready)
        val ready = sanitized as BatchTagPlan.Ready
        assertEquals("项目 进度", ready.canonicalName)
        assertEquals(listOf("项目 进度"), ready.updatedTagsById["m1"])
        assertEquals("项目 进度", ready.updatedWord?.name)
        assertEquals(TagPool.Pending, ready.catalog.poolOf("项目 进度"))

        // 混合类型新建词拦截，已有词跨类型允许并复活。
        val mixedNew = planBatchTagAddition(
            catalog = staleCatalog,
            targets = listOf(
                TagTargetInput("m1", MailType.Important, emptyList()),
                TagTargetInput("m2", MailType.Promo, emptyList()),
            ),
            rawName = "新词",
            nowMillis = day(10),
        )
        assertEquals(BatchTagPlan.MixedTypes, mixedNew)

        // 混合类型且均已包含某过期残留标签时，直接判为 AlreadyTagged 而非 MixedTypes。
        val mixedExpiredAlreadyTagged = planBatchTagAddition(
            catalog = staleCatalog,
            targets = listOf(
                TagTargetInput("m1", MailType.Important, listOf("过期词")),
                TagTargetInput("m2", MailType.Promo, listOf("过期词")),
            ),
            rawName = "过期词",
            nowMillis = day(10),
        )
        assertEquals(BatchTagPlan.AlreadyTagged, mixedExpiredAlreadyTagged)

        val mixedExisting = planBatchTagAddition(
            catalog = staleCatalog,
            targets = listOf(
                TagTargetInput("m1", MailType.Important, emptyList()),
                TagTargetInput("m2", MailType.Promo, emptyList()),
            ),
            rawName = "ai",
            nowMillis = day(10),
        )
        assertTrue(mixedExisting is BatchTagPlan.Ready)
        val existingReady = mixedExisting as BatchTagPlan.Ready
        assertEquals("AI", existingReady.canonicalName)
        assertEquals(TagPool.Active, existingReady.updatedWord?.pool)
    }

    @Test
    fun modelClassificationPlanReusesCanonicalCasingResurrectsStaleAndTracksChangedWordsOnly() {
        val catalog = TagCatalog(
            listOf(
                TagWord("AI", MailType.Important, TagPool.Stale, lastUsedAt = day(0)),
                TagWord("同事", MailType.Important, TagPool.Active, lastUsedAt = day(5)),
            ),
        )
        val plan = planModelClassification(
            catalog = catalog,
            existingTags = emptyList(),
            type = MailType.Promo,
            rawTags = listOf(" ai ", "AI", "新品", "特惠", "超出第四个"),
            mailTimeMillis = day(20),
            nowMillis = day(21),
        )
        assertEquals(listOf("AI", "新品", "特惠"), plan.finalTags)
        // AI 跨类型复活并沿用原大小写和原类型 Important；新品与特惠进入 Promo 待定池。
        val ai = plan.catalog.find("AI")!!
        assertEquals(TagPool.Active, ai.pool)
        assertEquals(MailType.Important, ai.type)
        assertEquals(day(21), ai.lastUsedAt)
        assertEquals(TagPool.Pending, plan.catalog.find("新品")?.pool)
        assertEquals(MailType.Promo, plan.catalog.find("新品")?.type)
        assertEquals(day(20), plan.catalog.find("新品")?.lastUsedAt)
        assertNull(plan.catalog.find("超出第四个"))
        // 未改动的「同事」不进入 changedWords。
        assertEquals(setOf("AI", "新品", "特惠"), plan.changedWords.map { it.name }.toSet())
    }

    @Test
    fun discoveredPendingTagsFilterExistingAcrossPoolsAndDeduplicate() {
        val catalog = TagCatalog(
            listOf(
                TagWord("AI", MailType.Important, TagPool.Active, lastUsedAt = day(0)),
                TagWord("账单", MailType.Notice, TagPool.Stale, lastUsedAt = day(0)),
            ),
        )
        val created = planDiscoveredPendingTags(
            catalog = catalog,
            discoveredByType = mapOf(
                MailType.Important to listOf("ai", "项目", "项目"),
                MailType.Notice to listOf("账单", "快递"),
                MailType.Promo to listOf("项目", "Steam"),
            ),
            nowMillis = day(10),
        )
        assertEquals(listOf("项目", "快递", "Steam"), created.map { it.name })
        assertTrue(created.all { it.pool == TagPool.Pending && it.pendingCount == 1 && it.lastUsedAt == day(10) })
    }

    @Test
    fun tagPoolMergeCombinesPoolsPromotesPendingAndRewritesMailTagsSafely() {
        val catalog = TagCatalog(
            listOf(
                TagWord("Google", MailType.Notice, TagPool.Pending, lastUsedAt = day(5), pendingCount = 2),
                TagWord("谷歌", MailType.Notice, TagPool.Pending, lastUsedAt = day(8), pendingCount = 2),
                TagWord("账单", MailType.Notice, TagPool.Stale, lastUsedAt = day(1)),
                TagWord("消费账单", MailType.Notice, TagPool.Pending, lastUsedAt = day(10), pendingCount = 1),
                TagWord("AI", MailType.Important, TagPool.Active, lastUsedAt = day(2)),
                TagWord("人工智能", MailType.Important, TagPool.Pending, lastUsedAt = day(9), pendingCount = 1),
            ),
        )
        val plan = planTagPoolMerge(
            catalog = catalog,
            groups = listOf(
                TagMergeGroup("Google", listOf("谷歌", "不存在的词", "Google")),
                TagMergeGroup("账单", listOf("消费账单")),
                TagMergeGroup("AI", listOf("人工智能")),
                // 试图把已被移除的词当 keep 应被安全忽略。
                TagMergeGroup("谷歌", listOf("AI")),
            ),
            mailTagsById = mapOf(
                "m1" to listOf("Google", "谷歌", "消费账单"),
                "m2" to listOf("人工智能"),
                "m3" to listOf("AI"),
            ),
            nowMillis = day(12),
        )

        assertEquals(3, plan.appliedMerges.size)
        val byName = plan.upsertedWords.associateBy { it.name }
        // Pending(2) + Pending(2) = 4 -> 自动晋升活跃池。
        assertEquals(TagPool.Active, byName.getValue("Google").pool)
        assertEquals(0, byName.getValue("Google").pendingCount)
        // Stale + Pending -> 视为近期复用复活回活跃池。
        assertEquals(TagPool.Active, byName.getValue("账单").pool)
        // Active + Pending -> 保持活跃并更新最近使用时间。
        assertEquals(TagPool.Active, byName.getValue("AI").pool)
        assertEquals(day(9), byName.getValue("AI").lastUsedAt)
        assertEquals(setOf("谷歌", "消费账单", "人工智能"), plan.deletedKeys.toSet())
        // m1 同时有 Google 和 谷歌 -> 去重后合并为 [Google, 账单]；m3 未变不进入更新集合。
        assertEquals(listOf("Google", "账单"), plan.updatedMailTags["m1"])
        assertEquals(listOf("AI"), plan.updatedMailTags["m2"])
        assertNull(plan.updatedMailTags["m3"])
    }

    @Test
    fun mailRetagReplacesOldTagsWithoutDoubleCountingKeptPendingWords() {
        val catalog = TagCatalog(
            listOf(
                TagWord("Steam", MailType.Promo, TagPool.Pending, lastUsedAt = day(1), pendingCount = 1),
                TagWord("AI", MailType.Important, TagPool.Stale, lastUsedAt = day(0)),
            ),
        )
        // 旧标签 ["Steam", "旧杂词"] -> 新标签 ["steam", "AI", "新品"]：
        // "Steam" 已在该信上，沿用原写法但不重复触发 pendingCount 加 1；"AI" 复活为活跃；"新品" 进待定。
        val plan = planMailRetag(
            catalog = catalog,
            existingTags = listOf("Steam", "旧杂词"),
            type = MailType.Promo,
            rawTags = listOf("steam", "ai", "新品"),
            mailTimeMillis = day(20),
            nowMillis = day(21),
        )
        assertEquals(listOf("Steam", "AI", "新品"), plan.finalTags)
        assertEquals(1, plan.catalog.find("Steam")?.pendingCount)
        assertEquals(TagPool.Active, plan.catalog.find("AI")?.pool)
        assertEquals(TagPool.Pending, plan.catalog.find("新品")?.pool)
        assertEquals(setOf("AI", "新品"), plan.changedWords.map { it.name }.toSet())
    }

    @Test
    fun recentTriggerHistoryDebouncesSameDayHistoricalBurstInDescOrder() {
        // 第 10 天先到达 -> count = 1, lastUsedAt = day(10)
        var catalog = recordTagUsage(
            catalog = TagCatalog(emptyList()),
            rawName = "GitHub",
            mailType = MailType.Notice,
            eventTimeMillis = day(10),
            nowMillis = day(10),
        ).catalog

        val seenTriggers = mutableListOf(day(10))
        // 第 7 天第 1 封（10:04）倒序到达 -> 距 day(10) 满 3 天，计为第 2 次。
        val t1 = day(7) + 4 * 60_000L
        catalog = planModelClassification(
            catalog = catalog,
            existingTags = emptyList(),
            type = MailType.Notice,
            rawTags = listOf("GitHub"),
            mailTimeMillis = t1,
            nowMillis = day(10),
            recentTriggersByKey = mapOf("github" to seenTriggers),
        ).catalog
        seenTriggers.add(t1)
        assertEquals(2, catalog.find("GitHub")?.pendingCount)

        // 同日 2 分钟前（10:02）与 4 分钟前（10:00）的连发旧信应命中 24h 去抖，绝不秒升活跃池。
        for (offsetMin in listOf(2L, 0L)) {
            val t = day(7) + offsetMin * 60_000L
            catalog = planModelClassification(
                catalog = catalog,
                existingTags = emptyList(),
                type = MailType.Notice,
                rawTags = listOf("GitHub"),
                mailTimeMillis = t,
                nowMillis = day(10),
                recentTriggersByKey = mapOf("github" to seenTriggers),
            ).catalog
        }
        val word = catalog.find("GitHub")!!
        assertEquals(TagPool.Pending, word.pool)
        assertEquals(2, word.pendingCount)
    }

    @Test
    fun tagPoolMergeCoalescesDuplicateKeepGroupsIntoSingleSummary() {
        val catalog = TagCatalog(
            listOf(
                TagWord("Google", MailType.Notice, TagPool.Active, lastUsedAt = day(5)),
                TagWord("谷歌", MailType.Notice, TagPool.Pending, lastUsedAt = day(6), pendingCount = 1),
                TagWord("G家", MailType.Notice, TagPool.Pending, lastUsedAt = day(7), pendingCount = 1),
            ),
        )
        val plan = planTagPoolMerge(
            catalog = catalog,
            groups = listOf(
                TagMergeGroup("Google", listOf("谷歌")),
                TagMergeGroup("Google", listOf("G家")),
            ),
            mailTagsById = emptyMap(),
            nowMillis = day(10),
        )
        assertEquals(
            listOf(AppliedTagMerge(keep = "Google", removed = listOf("谷歌", "G家"))),
            plan.appliedMerges,
        )
    }
}
