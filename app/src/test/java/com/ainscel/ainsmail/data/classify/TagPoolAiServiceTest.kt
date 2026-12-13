package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.model.AppliedTagMerge
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagMergeGroup
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.model.TokenUsage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TagPoolAiServiceTest {
    @Test
    fun bootstrapBackfillAndOrganizeExecuteCleanlyAndTrackUsage() = runBlocking {
        val usages = CopyOnWriteArrayList<TokenUsage>()
        val completedBootstrap = AtomicBoolean(false)
        val mutatedCatalog = AtomicBoolean(false)
        val aggressiveFlags = CopyOnWriteArrayList<Boolean>()

        var nextResponse = ""
        val client = DeepSeekClient(
            configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
            io = Dispatchers.Unconfined,
            httpPost = { _, _, _ ->
                ClassifierHttpResponse(statusCode = 200, body = nextResponse)
            },
            onUsage = { usages.add(it) },
            logWarn = {},
        )
        val classifier = object : MailClassifier {
            override suspend fun classify(input: ClassificationInput): ClassificationResult {
                aggressiveFlags.add(input.aggressiveTagging)
                return ClassificationResult.Ok(MailType.Promo, listOf("Steam"))
            }
        }
        val store = FakeTagPoolAiStore()
        val service = TagPoolAiService(
            client = client,
            classifier = classifier,
            store = store,
            io = Dispatchers.Unconfined,
            concurrencyProvider = { 4 },
            sampleLimitProvider = { 30 },
            onBootstrapCompleted = { completedBootstrap.set(true) },
            onCatalogMutated = { mutatedCatalog.set(true) },
        )

        // 1. 方案 B 批量归纳
        nextResponse = """
            {
              "choices":[{"message":{"content":"{\"重点\":[\"项目\"],\"推广\":[\"Steam\"]}"}}],
              "usage":{"prompt_tokens":300,"completion_tokens":30,"prompt_cache_hit_tokens":100,"prompt_cache_miss_tokens":200}
            }
        """.trimIndent()
        val boot = service.bootstrapPendingTags()
        assertEquals(TagAiActionResult.Bootstrapped(listOf("项目", "Steam")), boot)
        assertTrue(completedBootstrap.get())

        // 2. 方案 A 补打无标签邮件（应使用 aggressiveTagging = true）
        val backfill = service.backfillUntaggedMails()
        assertEquals(TagAiActionResult.Backfilled(taggedCount = 1, scannedCount = 1), backfill)
        assertEquals(listOf(true), aggressiveFlags)
        assertTrue(mutatedCatalog.get())
        assertEquals(listOf("Steam"), store.backfilled["m1"])

        // 2.5 最新邮件重新整理标签（替换旧标签，保留原分类，按当前开关状态传 aggressiveTagging）
        val retag = service.retagRecentMails()
        assertEquals(TagAiActionResult.Retagged(updatedCount = 1, scannedCount = 1), retag)
        assertEquals(listOf(true, false), aggressiveFlags)
        assertEquals(listOf("Steam"), store.retagged["m2"])

        // 3. AI 智能整理近义词
        nextResponse = """
            {
              "choices":[{"message":{"content":"{\"merges\":[{\"keep\":\"Google\",\"remove\":[\"谷歌\"]}]}"}}],
              "usage":{"prompt_tokens":250,"completion_tokens":20,"prompt_cache_hit_tokens":150,"prompt_cache_miss_tokens":100}
            }
        """.trimIndent()
        val organized = service.organizeTagPool()
        assertEquals(
            TagAiActionResult.Organized(listOf(AppliedTagMerge("Google", listOf("谷歌")))),
            organized,
        )
        assertEquals(2, usages.size)
        assertEquals(550L, usages.sumOf { it.promptTokens })
    }

    private class FakeTagPoolAiStore : TagPoolAiStore {
        val backfilled = HashMap<String, List<String>>()
        val retagged = HashMap<String, List<String>>()

        override suspend fun currentTagCatalog(): TagCatalog = TagCatalog(
            listOf(
                TagWord("Google", MailType.Notice, TagPool.Active),
                TagWord("谷歌", MailType.Notice, TagPool.Pending, pendingCount = 1),
            ),
        )

        override suspend fun recentInboxSamples(limit: Int): List<BootstrapMailSample> =
            listOf(BootstrapMailSample("Steam", "noreply@steam.com", "促销", "打折"))

        override suspend fun untaggedClassifiedInboxMails(windowLimit: Int): List<Pair<ClassifiableMail, MailType>> =
            listOf(
                ClassifiableMail("m1", "a1", "Steam", "a@steam.com", "", "", "特卖", 100L, true) to MailType.Promo,
            )

        override suspend fun classifiedInboxMailsInWindow(windowLimit: Int): List<Pair<ClassifiableMail, MailType>> =
            listOf(
                ClassifiableMail("m2", "a1", "Steam", "a@steam.com", "", "", "老特卖", 90L, true) to MailType.Promo,
            )

        override suspend fun readMarkdown(id: String): String = "特卖内容"

        override suspend fun commitBackfillTags(id: String, rawTags: List<String>, nowMillis: Long): Boolean {
            backfilled[id] = rawTags
            return true
        }

        override suspend fun commitRetagMail(id: String, rawTags: List<String>, nowMillis: Long): Boolean {
            retagged[id] = rawTags
            return true
        }

        override suspend fun addDiscoveredPendingTags(
            discoveredByType: Map<MailType, List<String>>,
            nowMillis: Long,
        ): List<TagWord> = discoveredByType.flatMap { (type, names) ->
            names.map { TagWord(it, type, TagPool.Pending, lastUsedAt = nowMillis, pendingCount = 1) }
        }

        override suspend fun mergeTagPoolSynonyms(
            groups: List<TagMergeGroup>,
            nowMillis: Long,
        ): List<AppliedTagMerge> = groups.map { AppliedTagMerge(it.keep, it.remove) }
    }
}
