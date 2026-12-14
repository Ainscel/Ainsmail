package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.data.mail.MailLocalStore
import com.ainscel.ainsmail.data.prefs.AiPreferences
import com.ainscel.ainsmail.model.AppliedTagMerge
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagMergeGroup
import com.ainscel.ainsmail.model.TagWord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/** 将 [MailLocalStore] 适配为 [ClassificationStore]，保持单向依赖。 */
fun MailLocalStore.asClassificationStore(): ClassificationStore = object : ClassificationStore {
    override val bodySaved: Flow<Unit> = this@asClassificationStore.bodySaved
    override val headersInserted: Flow<Unit> = this@asClassificationStore.headersInserted

    override suspend fun unclassifiedInboxMails(limit: Int, windowLimit: Int): List<ClassifiableMail> =
        this@asClassificationStore.unclassifiedInboxMails(limit, windowLimit)

    override suspend fun findClassifiableMail(id: String): ClassifiableMail? =
        this@asClassificationStore.findClassifiableMail(id)

    override suspend fun readMarkdown(id: String): String? =
        this@asClassificationStore.readMarkdown(id)

    override suspend fun currentTagCatalog(): TagCatalog =
        this@asClassificationStore.currentTagCatalog()

    override suspend fun commitModelClassification(
        id: String,
        type: MailType,
        tags: List<String>,
        nowMillis: Long,
    ): Boolean = this@asClassificationStore.commitModelClassification(id, type, tags, nowMillis)
}

/** 将 [MailLocalStore] 适配为 [TagPoolAiStore]，保持单向依赖。 */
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

/** 默认装配的分类管道工厂，统一联动 [com.ainscel.ainsmail.security.SecretStore]、[AiPreferences] 与 [TagPoolAiService]。 */
fun createMailClassificationPipeline(
    store: MailLocalStore,
    secrets: com.ainscel.ainsmail.security.SecretStore,
    aiPrefs: AiPreferences,
    classifier: MailClassifier,
    runAutoBootstrap: suspend () -> TagAiActionResult,
    io: CoroutineDispatcher,
): MailClassificationPipeline = MailClassificationPipeline(
    store = store.asClassificationStore(),
    classifier = classifier,
    configProvider = { secrets.readDeepSeekConfig() },
    configChanged = secrets.secretsChanged,
    io = io,
    concurrencyProvider = { aiPrefs.concurrency.value },
    autoClassifyLimitProvider = { aiPrefs.autoClassifyLimit.value },
    collectionConfigProvider = { aiPrefs.tagCollection.value },
    preferencesChanged = merge(
        aiPrefs.concurrency.drop(1).map { Unit },
        aiPrefs.autoClassifyLimit.drop(1).map { Unit },
        aiPrefs.tagCollection.drop(1).map { Unit },
    ),
    runAutoBootstrap = runAutoBootstrap,
    onAfterCommit = { catalog -> aiPrefs.maybeAutoCloseModeA(catalog) },
)

/** 默认装配的标签池 AI 协作服务工厂。 */
fun createTagPoolAiService(
    client: DeepSeekClient,
    classifier: MailClassifier,
    store: MailLocalStore,
    aiPrefs: AiPreferences,
    io: CoroutineDispatcher,
    runExclusiveWithPipeline: suspend (suspend () -> TagAiActionResult) -> TagAiActionResult = { it() },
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
    runExclusiveWithPipeline = runExclusiveWithPipeline,
)
