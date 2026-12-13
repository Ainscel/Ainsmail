package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.data.mail.MailLocalStore
import com.ainscel.ainsmail.data.prefs.AiPreferences
import com.ainscel.ainsmail.model.AI_CONCURRENCY_DEFAULT
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MAX
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MIN
import com.ainscel.ainsmail.model.AppliedTagMerge
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagMergeGroup
import com.ainscel.ainsmail.model.TagWord
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** 标签 AI 工具（方案 A 补打标、最新邮件重打标、方案 B 批量归纳、AI 智能整理近义词）执行结果。 */
sealed interface TagAiActionResult {
    data class Bootstrapped(val addedNames: List<String>) : TagAiActionResult
    data class Backfilled(val taggedCount: Int, val scannedCount: Int) : TagAiActionResult
    data class Retagged(val updatedCount: Int, val scannedCount: Int) : TagAiActionResult
    data class Organized(val merges: List<AppliedTagMerge>) : TagAiActionResult
    data object NothingToProcess : TagAiActionResult
    data class Failed(val haltReason: HaltReason? = null, val reason: String = "") : TagAiActionResult
}

/** [TagPoolAiService] 对本地库的窄端口，隔离 Room 实现便于纯 JVM 单测。 */
interface TagPoolAiStore {
    suspend fun currentTagCatalog(): TagCatalog
    suspend fun recentInboxSamples(limit: Int): List<BootstrapMailSample>
    suspend fun untaggedClassifiedInboxMails(windowLimit: Int): List<Pair<ClassifiableMail, MailType>>
    suspend fun classifiedInboxMailsInWindow(windowLimit: Int): List<Pair<ClassifiableMail, MailType>>
    suspend fun readMarkdown(id: String): String?
    suspend fun commitBackfillTags(id: String, rawTags: List<String>, nowMillis: Long): Boolean
    suspend fun commitRetagMail(id: String, rawTags: List<String>, nowMillis: Long): Boolean
    suspend fun addDiscoveredPendingTags(discoveredByType: Map<MailType, List<String>>, nowMillis: Long): List<TagWord>
    suspend fun mergeTagPoolSynonyms(groups: List<TagMergeGroup>, nowMillis: Long): List<AppliedTagMerge>
}

/**
 * 标签池 AI 协作服务：
 * - 方案 B 批量归纳（[bootstrapPendingTags]）：1 次请求通览最近 N 封信头归纳候选待定词，成功后自动关闭收集开关并恢复常规分类；同步发出进度与结果供设置页实时展示。
 * - 方案 A 补打无标签邮件（[backfillUntaggedMails]）：对最近 N 封已分类但尚无标签的收件箱信按当前并发补打标（保留原分类）。
 * - 最新邮件重新整理标签（[retagRecentMails]）：按当前最新词池对最近 N 封已分类邮件重新打标并替换旧标签（保留原分类）。
 * - AI 智能整理标签池（[organizeTagPool]）：识别近义词/中英文同义词并原子合并 `tag_words` 与级联重写 `mail_headers`。
 */
class TagPoolAiService(
    private val client: DeepSeekClient,
    private val classifier: MailClassifier,
    private val store: TagPoolAiStore,
    private val io: CoroutineDispatcher,
    private val concurrencyProvider: () -> Int = { AI_CONCURRENCY_DEFAULT },
    private val sampleLimitProvider: () -> Int = { DEFAULT_SAMPLE_LIMIT },
    private val aggressiveTaggingProvider: () -> Boolean = { false },
    private val onBootstrapCompleted: () -> Unit = {},
    private val onCatalogMutated: (TagCatalog) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val bootstrapMutex = Mutex()
    private val backfillMutex = Mutex()
    private val retagMutex = Mutex()
    private val organizeMutex = Mutex()

    private val bootstrapRunningFlow = MutableStateFlow(false)
    val bootstrapRunning: StateFlow<Boolean> = bootstrapRunningFlow.asStateFlow()

    private val bootstrapResultsFlow = MutableSharedFlow<TagAiActionResult>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val bootstrapResults: SharedFlow<TagAiActionResult> = bootstrapResultsFlow.asSharedFlow()

    suspend fun bootstrapPendingTags(emitEvent: Boolean = true): TagAiActionResult = bootstrapMutex.withLock {
        bootstrapRunningFlow.value = true
        try {
            val result = withContext(io) {
                val limit = effectiveSampleLimit()
                val samples = store.recentInboxSamples(limit)
                if (samples.isEmpty()) return@withContext TagAiActionResult.NothingToProcess
                val catalog = store.currentTagCatalog()
                val prompts = buildBatchBootstrapPrompt(catalog, samples)
                when (val call = client.completeJson(prompts.system, prompts.user, maxTokens = TOOL_MAX_TOKENS)) {
                    is DeepSeekCallResult.Halted -> TagAiActionResult.Failed(haltReason = call.reason)
                    is DeepSeekCallResult.Retryable -> TagAiActionResult.Failed(reason = call.reason)
                    is DeepSeekCallResult.Ok -> {
                        val discovered = parseBatchBootstrapContent(call.content)
                            ?: return@withContext TagAiActionResult.Failed(reason = "invalid_bootstrap_json")
                        val added = store.addDiscoveredPendingTags(discovered, nowMillis())
                        onBootstrapCompleted()
                        TagAiActionResult.Bootstrapped(addedNames = added.map { it.name })
                    }
                }
            }
            if (emitEvent && result != TagAiActionResult.NothingToProcess) {
                bootstrapResultsFlow.tryEmit(result)
            }
            result
        } finally {
            bootstrapRunningFlow.value = false
        }
    }

    suspend fun backfillUntaggedMails(): TagAiActionResult = backfillMutex.withLock {
        runBatchTagPass(
            targets = store.untaggedClassifiedInboxMails(effectiveSampleLimit()),
            aggressiveTagging = true,
            commit = { id, tags -> tags.isNotEmpty() && store.commitBackfillTags(id, tags, nowMillis()) },
            buildSuccess = { count, scanned -> TagAiActionResult.Backfilled(count, scanned) },
        )
    }

    suspend fun retagRecentMails(): TagAiActionResult = retagMutex.withLock {
        runBatchTagPass(
            targets = store.classifiedInboxMailsInWindow(effectiveSampleLimit()),
            aggressiveTagging = aggressiveTaggingProvider(),
            commit = { id, tags -> store.commitRetagMail(id, tags, nowMillis()) },
            buildSuccess = { count, scanned -> TagAiActionResult.Retagged(count, scanned) },
        )
    }

    private suspend fun runBatchTagPass(
        targets: List<Pair<ClassifiableMail, MailType>>,
        aggressiveTagging: Boolean,
        commit: suspend (id: String, tags: List<String>) -> Boolean,
        buildSuccess: (updatedCount: Int, scannedCount: Int) -> TagAiActionResult,
    ): TagAiActionResult = withContext(io) {
        if (targets.isEmpty()) return@withContext TagAiActionResult.NothingToProcess
        val permits = Semaphore(concurrencyProvider().coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX))
        val updatedCount = AtomicInteger(0)
        val halted = AtomicReference<HaltReason?>(null)
        val firstError = AtomicReference<String?>(null)

        coroutineScope {
            targets.map { (mail, _) ->
                async {
                    permits.withPermit {
                        if (halted.get() != null) return@withPermit
                        val markdown = store.readMarkdown(mail.id) ?: return@withPermit
                        val catalog = store.currentTagCatalog()
                        val result = try {
                            classifier.classify(
                                ClassificationInput(
                                    fromName = mail.fromName,
                                    fromAddress = mail.fromAddress,
                                    toCsv = mail.toCsv,
                                    ccCsv = mail.ccCsv,
                                    subject = mail.subject,
                                    timeMillis = mail.timeMillis,
                                    markdown = markdown,
                                    catalog = catalog,
                                    aggressiveTagging = aggressiveTagging,
                                ),
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            firstError.compareAndSet(null, error.javaClass.simpleName)
                            return@withPermit
                        }
                        when (result) {
                            is ClassificationResult.Ok -> {
                                if (commit(mail.id, result.tags)) {
                                    updatedCount.incrementAndGet()
                                }
                            }
                            is ClassificationResult.Halted -> {
                                halted.compareAndSet(null, result.reason)
                            }
                            is ClassificationResult.Retryable -> {
                                firstError.compareAndSet(null, result.reason)
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        onCatalogMutated(store.currentTagCatalog())
        val haltReason = halted.get()
        val count = updatedCount.get()
        when {
            haltReason != null && count == 0 -> TagAiActionResult.Failed(haltReason = haltReason)
            count == 0 && firstError.get() != null -> TagAiActionResult.Failed(reason = firstError.get().orEmpty())
            else -> buildSuccess(count, targets.size)
        }
    }

    suspend fun organizeTagPool(): TagAiActionResult = organizeMutex.withLock {
        withContext(io) {
            val catalog = store.currentTagCatalog()
            if (catalog.words.size < 2) return@withContext TagAiActionResult.NothingToProcess
            val prompts = buildTagPoolOrganizePrompt(catalog)
            when (val call = client.completeJson(prompts.system, prompts.user, maxTokens = TOOL_MAX_TOKENS)) {
                is DeepSeekCallResult.Halted -> TagAiActionResult.Failed(haltReason = call.reason)
                is DeepSeekCallResult.Retryable -> TagAiActionResult.Failed(reason = call.reason)
                is DeepSeekCallResult.Ok -> {
                    val groups = parseTagPoolMergeContent(call.content)
                        ?: return@withContext TagAiActionResult.Failed(reason = "invalid_merge_json")
                    if (groups.isEmpty()) return@withContext TagAiActionResult.Organized(emptyList())
                    val applied = store.mergeTagPoolSynonyms(groups, nowMillis())
                    TagAiActionResult.Organized(applied)
                }
            }
        }
    }

    private fun effectiveSampleLimit(): Int {
        val configured = sampleLimitProvider()
        return if (configured > 0) configured.coerceAtMost(MAX_BATCH_SAMPLES) else DEFAULT_SAMPLE_LIMIT
    }

    private companion object {
        const val TOOL_MAX_TOKENS = 512
        const val DEFAULT_SAMPLE_LIMIT = 50
        const val MAX_BATCH_SAMPLES = 60
    }
}

fun MailLocalStore.asTagPoolAiStore(): TagPoolAiStore = object : TagPoolAiStore {
    override suspend fun currentTagCatalog(): TagCatalog = this@asTagPoolAiStore.currentTagCatalog()

    override suspend fun recentInboxSamples(limit: Int): List<BootstrapMailSample> =
        this@asTagPoolAiStore.recentInboxSamples(limit)

    override suspend fun untaggedClassifiedInboxMails(windowLimit: Int): List<Pair<ClassifiableMail, MailType>> =
        this@asTagPoolAiStore.untaggedClassifiedInboxMails(windowLimit)

    override suspend fun classifiedInboxMailsInWindow(windowLimit: Int): List<Pair<ClassifiableMail, MailType>> =
        this@asTagPoolAiStore.classifiedInboxMailsInWindow(windowLimit)

    override suspend fun readMarkdown(id: String): String? = this@asTagPoolAiStore.readMarkdown(id)

    override suspend fun commitBackfillTags(id: String, rawTags: List<String>, nowMillis: Long): Boolean =
        this@asTagPoolAiStore.commitBackfillTags(id, rawTags, nowMillis)

    override suspend fun commitRetagMail(id: String, rawTags: List<String>, nowMillis: Long): Boolean =
        this@asTagPoolAiStore.commitRetagMail(id, rawTags, nowMillis)

    override suspend fun addDiscoveredPendingTags(
        discoveredByType: Map<MailType, List<String>>,
        nowMillis: Long,
    ): List<TagWord> = this@asTagPoolAiStore.addDiscoveredPendingTags(discoveredByType, nowMillis)

    override suspend fun mergeTagPoolSynonyms(
        groups: List<TagMergeGroup>,
        nowMillis: Long,
    ): List<AppliedTagMerge> = this@asTagPoolAiStore.mergeTagPoolSynonyms(groups, nowMillis)
}

fun createTagPoolAiService(
    client: DeepSeekClient,
    classifier: MailClassifier,
    store: MailLocalStore,
    aiPrefs: AiPreferences,
    io: CoroutineDispatcher,
): TagPoolAiService = TagPoolAiService(
    client = client,
    classifier = classifier,
    store = store.asTagPoolAiStore(),
    io = io,
    concurrencyProvider = { aiPrefs.concurrency.value },
    sampleLimitProvider = { aiPrefs.autoClassifyLimit.value },
    aggressiveTaggingProvider = { aiPrefs.tagCollection.value.isAggressiveActive },
    onBootstrapCompleted = aiPrefs::completeBatchBootstrap,
    onCatalogMutated = { catalog -> aiPrefs.maybeAutoCloseModeA(catalog) },
)
