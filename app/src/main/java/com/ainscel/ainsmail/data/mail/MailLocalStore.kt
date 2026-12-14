package com.ainscel.ainsmail.data.mail

import android.content.Context
import android.util.Log
import com.ainscel.ainsmail.data.classify.BootstrapMailSample
import com.ainscel.ainsmail.data.classify.ClassifiableMail
import com.ainscel.ainsmail.model.AppliedTagMerge
import com.ainscel.ainsmail.model.BatchTagPlan
import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.ManualTagAddOutcome
import com.ainscel.ainsmail.model.RemoteFolder
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagMergeGroup
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagTargetInput
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.model.addManualTag
import com.ainscel.ainsmail.model.normalizeTagKey
import com.ainscel.ainsmail.model.planBatchTagAddition
import com.ainscel.ainsmail.model.planDiscoveredPendingTags
import com.ainscel.ainsmail.model.planMailRetag
import com.ainscel.ainsmail.model.planModelClassification
import com.ainscel.ainsmail.model.planTagPoolMerge
import com.ainscel.ainsmail.model.sanitizeTagName
import com.ainscel.ainsmail.model.starterTagWords
import com.ainscel.ainsmail.model.sweepTagCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 单封准备落盘的已清洗正文。 */
data class SavedBodyEntry(
    val id: String,
    val html: String,
    val markdown: String,
    val preview: String,
    val processedAt: Long,
)

/**
 * 邮件头本地 SSOT。外部数据先入库，上层只订这个 Flow。
 * 不做空 Repository 接口；同步层直接依赖本类与 [MailDao]。
 * 写锁和提前标记放在伴生对象里，界面和后台 Worker 各建一个实例时仍共用。
 */
class MailLocalStore(
    context: Context,
    private val io: CoroutineDispatcher,
    private val db: MailDatabase = MailDatabase.get(context),
    private val bodies: BodyFiles = BodyFiles(context.applicationContext.filesDir),
) {
    private val dao = db.mailDao()

    /** 新信头入库或正文缓存失效时发出，零延迟唤醒后台正文洗涤管道。 */
    val headersInserted: SharedFlow<Unit> = headersSignal.asSharedFlow()

    /** 正文 Markdown 落盘完成后发出，供下游分类管道零延迟衔接。 */
    val bodySaved: SharedFlow<Unit> = bodySavedSignal.asSharedFlow()

    fun observeMails(): Flow<List<Mail>> =
        dao.observeAll()
            .map { rows ->
                val mails = ArrayList<Mail>(rows.size)
                for (row in rows) {
                    val mail = row.toMail()
                    if (mail == null) {
                        Log.w(TAG, "skip_header id=${row.id} folder=${row.remoteFolder}")
                    } else {
                        mails.add(mail)
                    }
                }
                mails
            }
            .flowOn(io)

    fun observeTagCatalog(): Flow<TagCatalog> =
        dao.observeTagWords()
            .map { rows -> TagCatalog(rows.mapNotNull { it.toTagWord() }) }
            .flowOn(io)

    /** 首次安装预置重点活跃池起点词（只写一次，用户删光后不会复活），并执行一次衰减检查。 */
    suspend fun ensureTagCatalogSeededAndSweep(nowMillis: Long = System.currentTimeMillis()) =
        writes.withLock {
            withContext(io) {
                ensureSeededUnlocked(nowMillis)
                sweepUnlocked(nowMillis)
                lastSweptAt = nowMillis
            }
        }

    /** 检查活跃转陈旧、待定过期与衰减。没有任何词变化时不写库；非强制调用在短时间窗内节流跳过。 */
    suspend fun sweepTagCatalog(
        nowMillis: Long = System.currentTimeMillis(),
        force: Boolean = false,
    ) = writes.withLock {
        if (!force && lastSweptAt > 0L && nowMillis - lastSweptAt in 0L until SWEEP_THROTTLE_MS) {
            return@withLock
        }
        withContext(io) {
            sweepUnlocked(nowMillis)
            lastSweptAt = nowMillis
        }
    }

    /** 手动更改邮件分类并记为手动定类，后续不再请求 DeepSeek。 */
    suspend fun setMailTypes(mailIds: List<String>, type: MailType) {
        if (mailIds.isEmpty()) return
        writes.withLock {
            withContext(io) {
                dao.updateMailTypes(mailIds, type.name, CLASSIFICATION_MANUAL)
            }
        }
    }

    /**
     * 手动给一批邮件打标签：复用 [planBatchTagAddition] 校验并按 10.4 规则刷新词池，
     * 再原子写回邮件标签列。返回 false 表示数据库状态不再满足写入条件。
     */
    suspend fun applyManualTag(
        mailIds: List<String>,
        rawName: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val cleaned = sanitizeTagName(rawName)
        if (mailIds.isEmpty() || cleaned.isEmpty()) return false
        return writes.withLock {
            withContext(io) {
                val rows = dao.findHeaders(mailIds)
                if (rows.isEmpty()) return@withContext false
                val targets = rows.map { row ->
                    TagTargetInput(
                        id = row.id,
                        type = row.parsedMailType(),
                        tagNames = decodeTagNames(row.tagNamesCsv),
                    )
                }
                val catalog = loadCatalogUnlocked()
                when (val plan = planBatchTagAddition(catalog, targets, cleaned, nowMillis)) {
                    BatchTagPlan.AlreadyTagged -> true
                    is BatchTagPlan.Ready -> {
                        val updates = plan.updatedTagsById.map { (id, tags) -> id to encodeTagNames(tags) }
                        dao.commitManualTagUsage(plan.updatedWord?.toEntity(), updates)
                        true
                    }
                    BatchTagPlan.Blank,
                    BatchTagPlan.EmptyTargets,
                    BatchTagPlan.NeedsType,
                    BatchTagPlan.AtLimit,
                    BatchTagPlan.MixedTypes,
                    -> false
                }
            }
        }
    }

    /** 设置里手动向活跃池或待定池新增词。 */
    suspend fun addManualTagWord(
        rawName: String,
        type: MailType,
        pool: TagPool,
        nowMillis: Long = System.currentTimeMillis(),
    ): ManualTagAddOutcome = writes.withLock {
        withContext(io) {
            ensureSeededUnlocked(nowMillis)
            val catalog = loadCatalogUnlocked()
            val outcome = addManualTag(catalog, rawName, type, pool, nowMillis)
            if (outcome is ManualTagAddOutcome.Added) {
                dao.upsertTagWord(outcome.word.toEntity())
            }
            outcome
        }
    }

    /** 设置里手动删除词（活跃/待定/陈旧均可），并级联从所有邮件上移除该标签。 */
    suspend fun deleteManualTagWord(name: String): Boolean {
        val key = normalizeTagKey(name)
        if (key.isEmpty()) return false
        return writes.withLock {
            withContext(io) {
                val updates = ArrayList<Pair<String, String>>()
                for (row in dao.taggedHeaders()) {
                    val current = decodeTagNames(row.tagNamesCsv)
                    val filtered = current.filterNot { normalizeTagKey(it) == key }
                    if (filtered.size != current.size) {
                        updates.add(row.id to encodeTagNames(filtered))
                    }
                }
                dao.deleteTagAndStripFromMails(key, updates)
                recentTagTriggers.remove(key)
                true
            }
        }
    }

    private suspend fun ensureSeededUnlocked(nowMillis: Long) {
        dao.seedStarterTagsIfNeeded(META_TAGS_SEEDED, starterTagWords(nowMillis).map { it.toEntity() })
    }

    private fun recordRecentTriggersUnlocked(tags: List<String>, triggerAt: Long) {
        if (triggerAt <= 0L) return
        for (tag in tags) {
            val key = normalizeTagKey(tag)
            if (key.isEmpty()) continue
            val deque = recentTagTriggers.getOrPut(key) { ArrayDeque() }
            if (triggerAt !in deque) {
                deque.addLast(triggerAt)
                while (deque.size > MAX_RECENT_TRIGGERS_PER_TAG) {
                    deque.removeFirst()
                }
            }
        }
    }

    private suspend fun loadCatalogUnlocked(): TagCatalog =
        TagCatalog(dao.allTagWords().mapNotNull { it.toTagWord() })

    private suspend fun sweepUnlocked(nowMillis: Long) {
        val rows = dao.allTagWords()
        if (rows.isEmpty()) return
        val currentWords = ArrayList<TagWord>(rows.size)
        for (row in rows) row.toTagWord()?.let { currentWords.add(it) }
        val current = TagCatalog(currentWords)
        val swept = sweepTagCatalog(current, nowMillis)
        if (swept === current) return
        val previousByKey = HashMap<String, TagWord>(current.words.size)
        for (word in current.words) previousByKey[normalizeTagKey(word.name)] = word
        val nextByKey = HashMap<String, TagWord>(swept.words.size)
        for (word in swept.words) nextByKey[normalizeTagKey(word.name)] = word

        val deletes = ArrayList<String>()
        for (key in previousByKey.keys) {
            if (key !in nextByKey) deletes.add(key)
        }
        val upserts = ArrayList<TagWordEntity>()
        for ((key, word) in nextByKey) {
            if (previousByKey[key] != word) upserts.add(word.toEntity())
        }
        if (deletes.isNotEmpty() || upserts.isNotEmpty()) {
            dao.applyTagCatalogDiff(upserts, deletes)
        }
    }

    suspend fun countAll(): Int = withContext(io) { dao.countAll() }

    suspend fun needsInitialSync(accountId: String): Boolean = withContext(io) {
        accountNeedsInitialSync(dao.cursorsFor(accountId))
    }

    suspend fun upsertHeaders(rows: List<MailHeaderEntity>) = writes.withLock {
        withContext(io) {
            dao.upsertHeadersPreservingLocal(rows.map { applyEarly(it) })
            if (rows.isNotEmpty()) headersSignal.tryEmit(Unit)
        }
    }

    suspend fun replaceFolder(accountId: String, remoteFolder: String, rows: List<MailHeaderEntity>) =
        writes.withLock {
            withContext(io) {
                bodies.deleteFolder(accountId, remoteFolder)
                dao.replaceFolderHeaders(accountId, remoteFolder, rows.map { applyEarly(it) })
                if (rows.isNotEmpty()) headersSignal.tryEmit(Unit)
            }
        }

    suspend fun headersInFolder(accountId: String, remoteFolder: String): List<MailHeaderEntity> =
        withContext(io) { dao.headersInFolder(accountId, remoteFolder) }

    suspend fun cursor(accountId: String, remoteFolder: String): FolderSyncCursorEntity? =
        withContext(io) { dao.cursor(accountId, remoteFolder) }

    suspend fun upsertCursor(cursor: FolderSyncCursorEntity) = writes.withLock {
        withContext(io) { dao.upsertCursor(cursor) }
    }

    suspend fun markHistoryDone(accountIds: List<String>) {
        if (accountIds.isEmpty()) return
        writes.withLock {
            withContext(io) { dao.markHistoryDone(accountIds) }
        }
    }

    suspend fun pendingSeen(accountId: String): List<MailHeaderEntity> =
        withContext(io) { dao.pendingSeen(accountId) }

    suspend fun clearSeenPending(ids: List<String>) {
        if (ids.isEmpty()) return
        writes.withLock {
            withContext(io) { dao.clearSeenPending(ids) }
        }
    }

    /**
     * 删掉已下载的正文，并清掉处理标记和预览。
     * 信头、已读和归档标记留着，之后按未处理重新获取。
     */
    suspend fun clearMailCache() = writes.withLock {
        withContext(io) {
            bodies.deleteAll()
            dao.clearAllBodies()
            headersSignal.tryEmit(Unit)
        }
    }

    /** 删掉该账号的信头、游标和正文文件。调用方不要传空列表。 */
    suspend fun deleteAccounts(accountIds: List<String>) {
        if (accountIds.isEmpty()) return
        writes.withLock {
            withContext(io) {
                for (accountId in accountIds) bodies.deleteAccount(accountId)
                dao.deleteAccounts(accountIds)
            }
        }
    }

    suspend fun unprocessedRefs(limit: Int = 60): List<UnprocessedMailRef> = withContext(io) {
        dao.unprocessedRefs(limit)
    }

    suspend fun findHeader(id: String): MailHeaderEntity? = withContext(io) { dao.findHeader(id) }

    /** 查询已洗好 Markdown 且待自动分类的收件箱（含已归档原收件箱）邮件；[windowLimit] > 0 时仅限最新前 N 封。 */
    suspend fun unclassifiedInboxMails(
        limit: Int = 40,
        windowLimit: Int = 0,
    ): List<ClassifiableMail> = withContext(io) {
        val rows = if (windowLimit > 0) {
            dao.unclassifiedInboxHeadersInWindow(
                inboxFolder = RemoteFolder.Inbox.name,
                unclassifiedState = CLASSIFICATION_NONE,
                windowLimit = windowLimit,
            )
        } else {
            dao.unclassifiedInboxHeaders(
                inboxFolder = RemoteFolder.Inbox.name,
                unclassifiedState = CLASSIFICATION_NONE,
                limit = limit,
            )
        }
        rows.map { it.toClassifiableMail() }
    }

    /** 方案 B 批量归纳所需的最近 N 封收件箱摘要。 */
    suspend fun recentInboxSamples(limit: Int): List<BootstrapMailSample> = withContext(io) {
        dao.recentInboxHeaders(RemoteFolder.Inbox.name, limit.coerceAtLeast(1)).map { row ->
            BootstrapMailSample(
                fromName = row.fromName,
                fromAddress = row.fromAddress,
                subject = row.subject,
                preview = row.preview,
            )
        }
    }

    /** 方案 A 补打标：查询最近 N 封收件箱中已分类但尚无任何标签且正文已洗好的邮件（按时间正序推进去抖）。 */
    suspend fun untaggedClassifiedInboxMails(windowLimit: Int): List<Pair<ClassifiableMail, MailType>> = withContext(io) {
        dao.untaggedClassifiedInboxHeaders(
            inboxFolder = RemoteFolder.Inbox.name,
            windowLimit = windowLimit.coerceAtLeast(1),
        ).mapNotNull { row ->
            val type = row.parsedMailType() ?: return@mapNotNull null
            row.toClassifiableMail() to type
        }
    }

    /** 方案 A 补打标落库：保持原分类不变，仅在当前仍无标签时原子写入标签与词池。 */
    suspend fun commitBackfillTags(
        id: String,
        rawTags: List<String>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (rawTags.isEmpty()) return false
        return writes.withLock {
            withContext(io) {
                val row = dao.findHeader(id) ?: return@withContext false
                if (row.locallyDeleted || row.remoteFolder != RemoteFolder.Inbox.name || row.tagNamesCsv.isNotBlank()) {
                    return@withContext false
                }
                val type = row.parsedMailType() ?: return@withContext false
                ensureSeededUnlocked(nowMillis)
                val catalog = loadCatalogUnlocked()
                val plan = planModelClassification(
                    catalog = catalog,
                    existingTags = emptyList(),
                    type = type,
                    rawTags = rawTags,
                    mailTimeMillis = row.timeMillis,
                    nowMillis = nowMillis,
                    recentTriggersByKey = recentTagTriggers,
                )
                if (plan.finalTags.isEmpty()) return@withContext false
                val committed = dao.commitBackfillTags(
                    id = id,
                    tagNamesCsv = encodeTagNames(plan.finalTags),
                    tagWords = plan.changedWords.map { it.toEntity() },
                )
                if (committed) {
                    recordRecentTriggersUnlocked(plan.finalTags, if (row.timeMillis > 0L) row.timeMillis else nowMillis)
                }
                committed
            }
        }
    }

    /** 最新邮件重新整理标签：查询最近 N 封收件箱中已分类且正文已洗好的邮件（按时间正序推进去抖）。 */
    suspend fun classifiedInboxMailsInWindow(windowLimit: Int): List<Pair<ClassifiableMail, MailType>> = withContext(io) {
        dao.classifiedInboxHeadersInWindow(
            inboxFolder = RemoteFolder.Inbox.name,
            windowLimit = windowLimit.coerceAtLeast(1),
        ).mapNotNull { row ->
            val type = row.parsedMailType() ?: return@mapNotNull null
            row.toClassifiableMail() to type
        }
    }

    /** 最新邮件重新整理标签落库：保留原分类不变，按最新词池替换标签列；无任何变更时跳过写库并返回 false。 */
    suspend fun commitRetagMail(
        id: String,
        rawTags: List<String>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = writes.withLock {
        withContext(io) {
            val row = dao.findHeader(id) ?: return@withContext false
            if (row.locallyDeleted || row.remoteFolder != RemoteFolder.Inbox.name) {
                return@withContext false
            }
            val type = row.parsedMailType() ?: return@withContext false
            ensureSeededUnlocked(nowMillis)
            val catalog = loadCatalogUnlocked()
            val existingTags = decodeTagNames(row.tagNamesCsv)
            val plan = planMailRetag(
                catalog = catalog,
                existingTags = existingTags,
                type = type,
                rawTags = rawTags,
                mailTimeMillis = row.timeMillis,
                nowMillis = nowMillis,
                recentTriggersByKey = recentTagTriggers,
            )
            val nextCsv = encodeTagNames(plan.finalTags)
            if (nextCsv == row.tagNamesCsv && plan.changedWords.isEmpty()) {
                return@withContext false
            }
            val committed = dao.commitRetagMail(
                id = id,
                tagNamesCsv = nextCsv,
                tagWords = plan.changedWords.map { it.toEntity() },
            )
            if (committed) {
                val existingKeys = existingTags.mapTo(HashSet()) { normalizeTagKey(it) }
                val newlyApplied = plan.finalTags.filter { normalizeTagKey(it) !in existingKeys }
                recordRecentTriggersUnlocked(newlyApplied, if (row.timeMillis > 0L) row.timeMillis else nowMillis)
            }
            committed
        }
    }

    /** 方案 B 批量归纳新发现的词写入对应类型待定池（跳过所有池已存在的词）。 */
    suspend fun addDiscoveredPendingTags(
        discoveredByType: Map<MailType, List<String>>,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<TagWord> = writes.withLock {
        withContext(io) {
            ensureSeededUnlocked(nowMillis)
            val catalog = loadCatalogUnlocked()
            val created = planDiscoveredPendingTags(catalog, discoveredByType, nowMillis)
            if (created.isNotEmpty()) {
                dao.insertTagWordsIgnore(created.map { it.toEntity() })
            }
            created
        }
    }

    /** AI 智能整理标签池：按规划原子合并近义词并级联更新所有相关邮件的标签列。 */
    suspend fun mergeTagPoolSynonyms(
        groups: List<TagMergeGroup>,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<AppliedTagMerge> = writes.withLock {
        withContext(io) {
            val catalog = loadCatalogUnlocked()
            val taggedRows = dao.taggedHeaders()
            val mailTagsById = HashMap<String, List<String>>(taggedRows.size * 2)
            for (row in taggedRows) {
                mailTagsById[row.id] = decodeTagNames(row.tagNamesCsv)
            }
            val plan = planTagPoolMerge(catalog, groups, mailTagsById, nowMillis)
            if (plan.appliedMerges.isEmpty()) return@withContext emptyList()
            val mailUpdates = plan.updatedMailTags.map { (id, tags) -> id to encodeTagNames(tags) }
            dao.commitTagPoolMerge(
                upserts = plan.upsertedWords.map { it.toEntity() },
                deletes = plan.deletedKeys,
                mailTagUpdates = mailUpdates,
            )
            for (deletedKey in plan.deletedKeys) {
                recentTagTriggers.remove(deletedKey)
            }
            plan.appliedMerges
        }
    }

    /** 按 id 查单封是否仍属于待分类收件箱邮件（供优先插队判断）；不符合范围或已定类时返回 null。 */
    suspend fun findClassifiableMail(id: String): ClassifiableMail? = withContext(io) {
        val row = dao.findHeader(id) ?: return@withContext null
        if (!row.isEligibleForAutoClassification()) return@withContext null
        row.toClassifiableMail()
    }

    suspend fun currentTagCatalog(): TagCatalog = withContext(io) {
        loadCatalogUnlocked()
    }

    /**
     * 原子写回模型分类结果与标签池更新：
     * 锁内二次校验未分类状态、收件箱范围与未删除，防止并发覆盖用户手动定类或已删除邮件。
     */
    suspend fun commitModelClassification(
        id: String,
        type: MailType,
        rawTags: List<String>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = writes.withLock {
        withContext(io) {
            val row = dao.findHeader(id) ?: return@withContext false
            if (!row.isEligibleForAutoClassification() || MailSyncGate.isDropped(row.accountId)) {
                return@withContext false
            }
            ensureSeededUnlocked(nowMillis)
            val catalog = loadCatalogUnlocked()
            val plan = planModelClassification(
                catalog = catalog,
                existingTags = decodeTagNames(row.tagNamesCsv),
                type = type,
                rawTags = rawTags,
                mailTimeMillis = row.timeMillis,
                nowMillis = nowMillis,
                recentTriggersByKey = recentTagTriggers,
            )
            val committed = dao.commitModelClassification(
                id = id,
                typeName = type.name,
                tagNamesCsv = encodeTagNames(plan.finalTags),
                classificationState = CLASSIFICATION_MODEL,
                expectedState = CLASSIFICATION_NONE,
                tagWords = plan.changedWords.map { it.toEntity() },
            )
            if (committed) {
                recordRecentTriggersUnlocked(plan.finalTags, if (row.timeMillis > 0L) row.timeMillis else nowMillis)
            }
            committed
        }
    }

    suspend fun readMarkdown(id: String): String? = withContext(io) {
        val path = dao.findHeader(id)?.bodyRelativePath.orEmpty()
        if (path.isBlank()) null else bodies.readMarkdown(path)
    }

    suspend fun readHtml(id: String): StoredHtml? = withContext(io) {
        val path = dao.findHeader(id)?.bodyRelativePath.orEmpty()
        if (path.isBlank()) null else bodies.readHtml(path)
    }

    /**
     * 文件丢了或读不出来时清掉处理标记，让管道重新拉这一封。
     * 删目录失败只记日志，标记仍然清掉。
     */
    suspend fun invalidateBody(id: String) {
        writes.withLock {
            withContext(io) {
                val row = dao.findHeader(id) ?: return@withContext
                val path = row.bodyRelativePath
                if (path.isNotBlank()) {
                    try {
                        bodies.deleteDir(path)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "drop body id=$id ${error.javaClass.simpleName}")
                    }
                }
                dao.clearBody(id)
                headersSignal.tryEmit(Unit)
            }
        }
    }

    /**
     * 文件和库行一起写。行已经没了，或账号正在删除，就不落文件。
     * 返回 false 时调用方稍后重试，已有文件保持原样。
     */
    suspend fun saveBody(
        id: String,
        html: String,
        markdown: String,
        preview: String,
        processedAt: Long,
    ): Boolean = saveBodies(listOf(SavedBodyEntry(id, html, markdown, preview, processedAt))).contains(id)

    /**
     * 批量写正文文件并在单次 Room 事务内更新处理状态与列表预览，
     * 避免每封单写引发多次全表 Flow 重算，视觉上整批预览同步刷出。
     */
    suspend fun saveBodies(entries: List<SavedBodyEntry>): Set<String> {
        if (entries.isEmpty()) return emptySet()
        return writes.withLock {
            withContext(io) {
                val headersById = HashMap<String, MailHeaderEntity>(entries.size)
                for (row in dao.findHeaders(entries.map { it.id })) {
                    headersById[row.id] = row
                }
                val updates = ArrayList<BodyProcessedUpdate>(entries.size)
                val savedIds = HashSet<String>(entries.size)
                for (entry in entries) {
                    val row = headersById[entry.id] ?: continue
                    if (MailSyncGate.isDropped(row.accountId)) continue
                    val relative = bodyRelativeDir(row.accountId, row.remoteFolder, row.id)
                    bodies.write(relative, entry.html, entry.markdown)
                    updates.add(
                        BodyProcessedUpdate(
                            id = row.id,
                            relativePath = relative,
                            processedAt = entry.processedAt,
                            preview = entry.preview,
                        ),
                    )
                    savedIds.add(row.id)
                }
                if (updates.isNotEmpty()) {
                    dao.markBodiesProcessed(updates)
                    bodySavedSignal.tryEmit(Unit)
                }
                savedIds
            }
        }
    }

    /**
     * 本机已读、归档、删除写回库，不碰服务器，也不写类型和标签。
     * 未读从有到无时记下 [MailHeaderEntity.seenPending]。行还没插入时先留在锁里，插入时带上。
     */
    suspend fun persistLocalMails(mails: List<Mail>) = writes.withLock {
        withContext(io) {
            val writes = ArrayList<LocalMailWrite>(mails.size)
            for (mail in mails) {
                val existing = dao.findHeader(mail.id)
                val pending = seenPendingFor(existing, mail)
                if (existing == null) {
                    early[mail.id] = EarlyLocal(
                        unread = mail.unread,
                        archived = mail.archived,
                        locallyDeleted = mail.locallyDeleted,
                        seenPending = pending,
                    )
                } else {
                    early.remove(mail.id)
                    writes.add(
                        LocalMailWrite(
                            id = mail.id,
                            unread = mail.unread,
                            archived = mail.archived,
                            locallyDeleted = mail.locallyDeleted,
                            seenPending = pending,
                        ),
                    )
                }
            }
            if (writes.isNotEmpty()) dao.updateLocalFlags(writes)
        }
    }

    private fun applyEarly(row: MailHeaderEntity): MailHeaderEntity {
        val held = early.remove(row.id) ?: return row
        return row.copy(
            unread = held.unread,
            archived = held.archived,
            locallyDeleted = held.locallyDeleted,
            seenPending = held.seenPending,
        )
    }

    private companion object {
        const val TAG = "AinsmailSync"
        const val META_TAGS_SEEDED = "tag_catalog_seeded"
        const val SWEEP_THROTTLE_MS = 5L * 60L * 1000L
        const val MAX_RECENT_TRIGGERS_PER_TAG = 16
        val writes = Mutex()
        var lastSweptAt = 0L
        val early = HashMap<String, EarlyLocal>()
        val recentTagTriggers = HashMap<String, ArrayDeque<Long>>()
        val headersSignal = MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val bodySavedSignal = MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    }
}

private data class EarlyLocal(
    val unread: Boolean,
    val archived: Boolean,
    val locallyDeleted: Boolean,
    val seenPending: Boolean,
)

private fun MailHeaderEntity.parsedMailType(): MailType? =
    typeName?.let { runCatching { MailType.valueOf(it) }.getOrNull() }

private fun MailHeaderEntity.isEligibleForAutoClassification(): Boolean =
    remoteFolder == RemoteFolder.Inbox.name &&
        !locallyDeleted &&
        classificationState == CLASSIFICATION_NONE &&
        typeName == null

private fun MailHeaderEntity.toClassifiableMail(): ClassifiableMail = ClassifiableMail(
    id = id,
    accountId = accountId,
    fromName = fromName,
    fromAddress = fromAddress,
    toCsv = toCsv,
    ccCsv = ccCsv,
    subject = subject,
    timeMillis = timeMillis,
    bodyReady = bodyProcessedAt != null && bodyRelativePath.isNotBlank(),
)

private fun seenPendingFor(existing: MailHeaderEntity?, mail: Mail): Boolean = when {
    existing == null -> !mail.unread
    existing.unread && !mail.unread -> true
    !mail.unread && existing.seenPending -> true
    else -> false
}
