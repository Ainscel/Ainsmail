package com.ainscel.ainsmail.ui.mailbox

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.ainscel.ainsmail.data.prefs.DisplayPreferences
import com.ainscel.ainsmail.model.Account
import com.ainscel.ainsmail.model.AccountBadgeStyle
import com.ainscel.ainsmail.model.HaltReason
import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.MailboxScope
import com.ainscel.ainsmail.model.Section
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.WeekDateStyle
import com.ainscel.ainsmail.security.AccountBook
import com.ainscel.ainsmail.security.AccountDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 首拉结果里界面需要知道的部分。凭证和异常原文留在数据层。 */
sealed interface MailboxSyncHint {
    val accountId: String
    data class NeedsReauth(override val accountId: String) : MailboxSyncHint
    data class Failed(override val accountId: String) : MailboxSyncHint
}

/** 后台正文洗涤控制口。正文读取与展示由独立的阅读器管理。 */
class BodyWash(
    val attach: (CoroutineScope) -> Unit,
    val resume: (onNeedsReauth: (String) -> Unit) -> Unit,
    val pause: () -> Unit,
    val stop: () -> Unit,
)

/** 后台分类管道向邮箱 ViewModel 暴露的精简状态。 */
data class MailClassifyState(
    val active: Boolean = false,
    val parkedMailIds: Set<String> = emptySet(),
    val autoClassifyLimit: Int = 0,
)

/** 后台模型分类控制口，不把 DeepSeek 或分类管道实现泄漏进 ViewModel。 */
class MailClassifyPort(
    val state: Flow<MailClassifyState>,
    val attach: (CoroutineScope) -> Unit,
    val resume: (onHalted: (HaltReason) -> Unit) -> Unit,
    val setOnline: (Boolean) -> Unit,
    val pause: () -> Unit,
    val stop: () -> Unit,
)

/** 首拉结果。失败的账号不在 [readyIds] 里，这一轮不进入保活。 */
data class InitialSyncResult(
    val hints: List<MailboxSyncHint>,
    val readyIds: List<String>,
)

/** 本地邮件与词表持久化端口，不把 Room / DAO 泄漏进 ViewModel。 */
class MailboxStorePort(
    val observeMails: () -> Flow<List<Mail>>,
    val observeCatalog: () -> Flow<TagCatalog>,
    val initTagCatalog: suspend () -> Unit,
    val persistMails: suspend (List<Mail>) -> Unit,
    val persistMailTypes: suspend (List<String>, MailType) -> Unit,
    val persistManualTag: suspend (List<String>, String) -> Boolean,
    val clearStoredMail: suspend () -> Unit,
)

/** 同步、保活与账号清库端口，不把 IMAP 类型泄漏进 ViewModel。 */
class MailboxSyncPort(
    val syncAccounts: suspend (List<String>) -> InitialSyncResult,
    val watchScope: suspend (List<String>, Section, (MailboxSyncHint) -> Unit, () -> Unit) -> Unit,
    val pushSeen: suspend (List<String>) -> Unit,
    val forgetAccounts: suspend (List<String>) -> Unit,
)

/**
 * 没有保存过账号时用传入的样例。
 * 一旦加密文件里有账号，会话改成这些账号，邮件改订本地库 Flow，并触发首拉。
 * 本类不引用数据库或 IMAP 类型；观察、同步、回写、按账号清库由组合根传入。
 */
class MailboxViewModel(
    private val sampleAccounts: List<Account>,
    private val sampleMails: List<Mail>,
    private val sampleCatalog: TagCatalog,
    private val book: AccountBook,
    private val store: MailboxStorePort,
    private val sync: MailboxSyncPort,
    private val bodyWash: BodyWash,
    private val classifyPort: MailClassifyPort,
    private val display: DisplayPreferences,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    private var showingSamples = true
    private var syncedAccountIds: Set<String> = emptySet()
    /** 已写库、库快照还没跟上的局部本机改动。 */
    private val pendingLocal = LinkedHashMap<String, LocalFlags>()
    /** 所有本地写库严格按用户意图顺序串行提交，避免并发乱序反盖。 */
    private val writeQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    /** 清库还没结束时，不要另开一轮首拉。 */
    private var forgetting = false
    private var forgetGeneration = 0
    private var foreground = false
    private var online = false
    private var snapshotPaused = false
    private var heldSnapshot: List<Mail>? = null
    private var heldCatalog: TagCatalog? = null
    private var pendingClassifyRestyle = false
    private var classifyState = MailClassifyState()
    private var lastDbMails: List<Mail>? = null
    private var lastDbCatalog: TagCatalog? = null
    private var lastSnapshotAppliedAt = 0L
    private var coalesceJob: Job? = null
    private val initiallySynced = HashSet<String>()
    private var session = MailboxSession(
        accounts = sampleAccounts,
        mails = sampleMails,
        catalog = sampleCatalog,
    )
    private val initialNow = System.currentTimeMillis()
    /** 行上的时间文字按这一分钟生成。同一分钟里内容没变就不再格式化。 */
    private var rowMinute = initialNow / 60_000L
    /** 收件账户小圆的重复方式。和会话无关，换它时不能沿用上一份行。 */
    private var badgeStyle: AccountBadgeStyle = display.accountBadge.value
    /** 本周日期的写法。换它时同样不能沿用上一份行。 */
    private var weekDateStyle by mutableStateOf(display.weekDateStyle.value)
    private val initial = project(
        session,
        initialNow,
        badgeStyle = badgeStyle,
        weekDate = weekDateStyle,
    )
    private var observeJob: Job? = null
    private var catalogJob: Job? = null
    private var watchJob: Job? = null
    private var watchGeneration = 0
    /** 上一轮保活退出并关掉连接之后，下一轮才开始。 */
    private val watchLock = Mutex()

    init {
        bodyWash.attach(viewModelScope)
        classifyPort.attach(viewModelScope)
        viewModelScope.launch {
            classifyPort.state.collect { next ->
                if (next == classifyState) return@collect
                classifyState = next
                if (showingSamples) return@collect
                if (snapshotPaused) {
                    pendingClassifyRestyle = true
                } else {
                    publish(session, restyleRows = true)
                }
            }
        }
        viewModelScope.launch(io) {
            for (task in writeQueue) task()
        }
        viewModelScope.launch(io) {
            runCatching { store.initTagCatalog() }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w("AinsmailSync", "init_tags ${error.javaClass.simpleName}: ${error.message}")
            }
        }
        viewModelScope.launch {
            display.accountBadge.collect { style ->
                if (style == badgeStyle) return@collect
                badgeStyle = style
                publish(session, restyleRows = true)
            }
        }
        viewModelScope.launch {
            display.weekDateStyle.collect { style ->
                if (style == weekDateStyle) return@collect
                weekDateStyle = style
                publish(session, restyleRows = true)
            }
        }
        viewModelScope.launch {
            book.directory.collect { directory ->
                if (directory is AccountDirectory.Ready) applySaved(directory.accounts)
            }
        }
        viewModelScope.launch(io) { book.load() }
    }

    var chrome by mutableStateOf(initial.chrome)
        private set

    var list by mutableStateOf(initial.list)
        private set

    /** 列表标题和胶囊只用这一份。不订 [chrome]，提示和账号变化不会重组列表。 */
    var place by mutableStateOf(MailboxPlace(session.scope, session.section))
        private set

    /** 加密文件里的账号。样例不放进来，设置页和侧栏因此不会各持一份。 */
    var savedAccounts by mutableStateOf<List<Account>>(emptyList())
        private set

    var reauthAccountIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /** 手动刷新是否正在进行。供顶部刷新按钮与后续下拉刷新共用，只在叶子按钮读取。 */
    var refreshing by mutableStateOf(false)
        private set

    /** 正文只订阅信件本身的变化，筛选和多选不带动正文重组。 */
    private var contentEpoch by mutableIntStateOf(0)

    fun onIntent(intent: MailboxIntent): AddTagResult? {
        val now = System.currentTimeMillis()
        val outcome = reduce(session, intent, System.nanoTime(), now)
        val previous = session
        session = outcome.session
        if (session != previous) {
            publish(previous)
            when {
                intent.writesLocalMail() -> persistLocal(previous, session)
                intent is MailboxIntent.SetType -> persistTypeChange(previous, session, intent.type)
                intent is MailboxIntent.AddTag && outcome.tagResult == AddTagResult.Added ->
                    persistTagAddition(previous, session, intent.name)
            }
        }
        return outcome.tagResult
    }

    /** 同邮箱重新登录写入新凭证后调用：清过期标记并重新启动拉信（哪怕之前是 Failed 而非 NeedsReauth）。 */
    fun onCredentialsUpdated(accountId: String) {
        onIntent(MailboxIntent.ClearReauth(accountId))
        if (!showingSamples) {
            startRealMailPipeline(session.accounts.map { it.id })
        }
    }

    /** 手动触发一次当前范围刷新：重试未首拉成功的账号，并对已就绪账号拉取最新增量。 */
    fun refresh() {
        if (showingSamples || forgetting || !foreground || !online || refreshing) return
        restartWatch(forceRefresh = true)
    }

    /** 调用方声明为 `() -> Unit` 时用这个，变更仍然只走 [onIntent]。 */
    fun perform(intent: MailboxIntent) {
        onIntent(intent)
    }

    /** 进程进入前台或离开。离开时停掉 IDLE。 */
    fun setForeground(foreground: Boolean) {
        if (this.foreground == foreground) return
        this.foreground = foreground
        if (foreground) {
            resumeBody()
            resumeClassification()
        } else {
            bodyWash.pause()
            classifyPort.pause()
        }
        restartWatch()
    }

    /** 默认网络有没有连通。没网时不刷新。 */
    fun setOnline(online: Boolean) {
        if (this.online == online) return
        this.online = online
        classifyPort.setOnline(online)
        restartWatch()
    }

    /**
     * 列表在滚、分界线在拖、遮罩在动时先攒着库快照。
     * 停下来再应用最后一份，避免刷新挤进当前这一帧。
     */
    fun setSnapshotPaused(paused: Boolean) {
        if (snapshotPaused == paused) return
        snapshotPaused = paused
        if (paused) return
        coalesceJob?.cancel()
        coalesceJob = null
        val catalogStep = nextSnapshot(paused = false, held = heldCatalog, incoming = null)
        heldCatalog = catalogStep.held
        val mailStep = nextSnapshot(paused = false, held = heldSnapshot, incoming = null)
        heldSnapshot = mailStep.held
        if (showingSamples) return
        val nextCatalog = catalogStep.apply
        val nextMails = mailStep.apply
        val restyleClassify = pendingClassifyRestyle
        pendingClassifyRestyle = false
        if (nextCatalog == null && nextMails == null) {
            if (restyleClassify) publish(session, restyleRows = true)
            return
        }
        val previous = session
        var current = session
        if (nextCatalog != null) {
            current = reduce(current, MailboxIntent.ReplaceCatalog(nextCatalog), System.nanoTime()).session
        }
        if (nextMails != null) {
            lastSnapshotAppliedAt = System.currentTimeMillis()
            val merged = mergeSnapshot(pendingLocal, nextMails, current.mails)
            current = reduce(current, MailboxIntent.ReplaceMails(merged), System.nanoTime()).session
        }
        session = current
        if (session != previous || restyleClassify) publish(previous, restyleRows = restyleClassify)
    }

    /**
     * 在组合里调用。读取 [contentEpoch] 才会在信件变化后重组。
     * 打开哪封信由导航传入，不写入会话。
     */
    fun detail(id: String): MailDetailUi? {
        contentEpoch
        return session.detailOf(id, System.currentTimeMillis(), weekDateStyle, isSample = showingSamples)
    }

    /** 供阅读器查询当前邮件的洗好状态与所属账号，不暴露整份会话。 */
    fun findMail(id: String): Mail? = session.mails.find { it.id == id }

    /** 删掉本机已下载的正文并恢复后台洗涤。列表和账号留着。 */
    suspend fun clearMailCache() {
        store.clearStoredMail()
        if (!showingSamples) resumeBody()
    }

    /** 在组合里调用。和 [detail] 用同一次订阅。 */
    fun subjectOf(id: String): String? {
        contentEpoch
        return session.subjectOf(id)
    }

    private fun applySaved(saved: List<Account>) {
        val removed = if (showingSamples) {
            emptyList()
        } else {
            val nextIds = saved.map { it.id }.toSet()
            session.accounts.map { it.id }.filter { it !in nextIds }
        }
        when {
            saved.isEmpty() -> {
                if (!showingSamples) {
                    showingSamples = true
                    syncedAccountIds = emptySet()
                    initiallySynced.clear()
                    heldSnapshot = null
                    heldCatalog = null
                    lastDbMails = null
                    lastDbCatalog = null
                    pendingLocal.clear()
                    stopRealMailPipeline()
                    onIntent(MailboxIntent.RestoreSamples(sampleAccounts, sampleMails, sampleCatalog))
                }
            }
            showingSamples -> {
                showingSamples = false
                pendingLocal.clear()
                onIntent(MailboxIntent.UseRealAccounts(saved))
                startRealMailPipeline(saved.map { it.id })
            }
            else -> {
                onIntent(MailboxIntent.ReplaceAccounts(saved))
                if (removed.isEmpty()) {
                    val ids = saved.map { it.id }
                    if (ids.toSet() != syncedAccountIds) startRealMailPipeline(ids)
                }
            }
        }
        if (removed.isNotEmpty()) forgetRemoved(removed, saved.map { it.id })
    }

    private fun forgetRemoved(removed: List<String>, nextIds: List<String>) {
        val prefixes = removed.map { "$it:" }
        pendingLocal.keys.removeAll { id -> prefixes.any { prefix -> id.startsWith(prefix) } }
        removed.forEach { initiallySynced.remove(it) }
        val generation = ++forgetGeneration
        forgetting = true
        watchJob?.cancel()
        watchJob = null
        syncedAccountIds = nextIds.toSet()
        viewModelScope.launch {
            try {
                sync.forgetAccounts(removed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailSync", "forget_accounts ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                if (generation == forgetGeneration) forgetting = false
            }
            if (generation == forgetGeneration && !showingSamples) {
                startRealMailPipeline(session.accounts.map { it.id })
            }
        }
    }

    private fun startRealMailPipeline(accountIds: List<String>) {
        syncedAccountIds = accountIds.toSet()
        if (forgetting) return
        if (observeJob == null) {
            observeJob = viewModelScope.launch {
                store.observeMails().collectLatest { mails ->
                    if (showingSamples) return@collectLatest
                    lastDbMails = mails
                    onDatabaseMails(mails)
                }
            }
        }
        if (catalogJob == null) {
            catalogJob = viewModelScope.launch {
                store.observeCatalog().collectLatest { catalog ->
                    if (showingSamples) return@collectLatest
                    lastDbCatalog = catalog
                    onDatabaseCatalog(catalog)
                }
            }
        }
        if (foreground) {
            resumeBody()
            resumeClassification()
        }
        restartWatch()
    }

    private fun stopRealMailPipeline() {
        coalesceJob?.cancel()
        coalesceJob = null
        observeJob?.cancel()
        observeJob = null
        catalogJob?.cancel()
        catalogJob = null
        watchJob?.cancel()
        watchJob = null
        pendingClassifyRestyle = false
        bodyWash.stop()
        classifyPort.stop()
    }

    private fun resumeBody() {
        if (showingSamples || !foreground) return
        bodyWash.resume { accountId ->
            viewModelScope.launch { showHints(listOf(MailboxSyncHint.NeedsReauth(accountId))) }
        }
    }

    private fun resumeClassification() {
        if (showingSamples || !foreground) return
        classifyPort.setOnline(online)
        classifyPort.resume { reason ->
            viewModelScope.launch {
                onIntent(MailboxIntent.ReportClassificationHalted(reason))
            }
        }
    }

    private fun restartWatch(forceRefresh: Boolean = false) {
        watchJob?.cancel()
        val generation = ++watchGeneration
        refreshing = forceRefresh
        watchJob = viewModelScope.launch {
            try {
                watchLock.withLock {
                    if (showingSamples || forgetting || !foreground) return@withLock
                    val ids = scopeIds()
                    val section = session.section
                    val unchecked = ids.filter { it !in initiallySynced }
                    if (unchecked.isNotEmpty()) {
                        if (!online) return@withLock
                        val result = sync.syncAccounts(unchecked)
                        showHints(result.hints)
                        initiallySynced.addAll(result.readyIds)
                    }
                    if (!foreground || !online || showingSamples || !currentCoroutineContext().isActive) {
                        return@withLock
                    }
                    val ready = ids.filter { it in initiallySynced }
                    if (ready.isEmpty()) return@withLock
                    sync.watchScope(
                        ready,
                        section,
                        { hint -> viewModelScope.launch { showHints(listOf(hint)) } },
                        {
                            if (forceRefresh) {
                                viewModelScope.launch {
                                    if (generation == watchGeneration) refreshing = false
                                }
                            }
                        },
                    )
                }
            } finally {
                if (forceRefresh && generation == watchGeneration) refreshing = false
            }
        }
    }

    private fun scopeIds(): List<String> = when (val scope = session.scope) {
        MailboxScope.All -> session.accounts.map { it.id }
        is MailboxScope.Account -> listOf(scope.id)
    }

    private fun showHints(hints: List<MailboxSyncHint>) {
        for (hint in hints) {
            when (hint) {
                is MailboxSyncHint.NeedsReauth ->
                    onIntent(MailboxIntent.ReportNeedsReauth(hint.accountId))
                is MailboxSyncHint.Failed ->
                    onIntent(MailboxIntent.ReportSyncFailed)
            }
        }
    }

    private fun onDatabaseMails(mails: List<Mail>) {
        val step = nextSnapshot(snapshotPaused, heldSnapshot, mails)
        heldSnapshot = step.held
        val apply = step.apply ?: return
        scheduleSnapshotApply(apply)
    }

    private fun onDatabaseCatalog(catalog: TagCatalog) {
        val step = nextSnapshot(snapshotPaused, heldCatalog, catalog)
        heldCatalog = step.held
        val apply = step.apply ?: return
        onIntent(MailboxIntent.ReplaceCatalog(apply))
    }

    /**
     * 静止看列表时：首份快照零延迟上屏，100ms 内的连续突发写入合批成一次列表发布，
     * 既不拖慢首封预览，又避免多封快洗连刷触发高频整表重组。
     */
    private fun scheduleSnapshotApply(mails: List<Mail>) {
        val now = System.currentTimeMillis()
        val elapsed = now - lastSnapshotAppliedAt
        if (coalesceJob == null && elapsed >= SNAPSHOT_COALESCE_MS) {
            lastSnapshotAppliedAt = now
            applySnapshot(mails)
            return
        }
        heldSnapshot = mails
        if (coalesceJob?.isActive == true) return
        val waitMs = (SNAPSHOT_COALESCE_MS - elapsed).coerceIn(16L, SNAPSHOT_COALESCE_MS)
        coalesceJob = viewModelScope.launch {
            delay(waitMs)
            coalesceJob = null
            if (showingSamples || snapshotPaused) return@launch
            val latest = heldSnapshot ?: return@launch
            heldSnapshot = null
            lastSnapshotAppliedAt = System.currentTimeMillis()
            applySnapshot(latest)
        }
    }

    private fun applySnapshot(mails: List<Mail>) {
        onIntent(
            MailboxIntent.ReplaceMails(
                mergeSnapshot(pendingLocal, mails, session.mails),
            ),
        )
    }

    private fun persistLocal(previous: MailboxSession, next: MailboxSession) {
        if (showingSamples) return
        val previousById = previous.mails.indexById()
        val changed = ArrayList<Mail>()
        for (mail in next.mails) {
            if (previousById[mail.id] != mail) changed.add(mail)
        }
        if (changed.isEmpty()) return
        val expectedById = HashMap<String, LocalFlags>(changed.size)
        for (mail in changed) {
            val flags = mail.localFlags()
            expectedById[mail.id] = flags
            recordPending(mail.id, flags)
        }
        val readAccounts = ArrayList<String>()
        for (mail in changed) {
            val prior = previousById[mail.id] ?: continue
            if (prior.unread && !mail.unread) readAccounts.add(mail.accountId)
        }
        val accountsToPush = readAccounts.distinct()
        enqueueWrite {
            val saved = try {
                store.persistMails(changed)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailSync", "persist_local ${error.javaClass.simpleName}: ${error.message}")
                rollbackPending(expectedById, restoreCatalog = false)
                false
            }
            if (saved && accountsToPush.isNotEmpty()) {
                // 网络回写独立派发，绝不占用本地串行写库队列。
                viewModelScope.launch(io) {
                    try {
                        sync.pushSeen(accountsToPush)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("AinsmailSync", "push_seen ${error.javaClass.simpleName}: ${error.message}")
                    }
                }
            }
        }
    }

    private fun persistTypeChange(previous: MailboxSession, next: MailboxSession, type: MailType) {
        if (showingSamples) return
        val previousById = previous.mails.indexById()
        val changedIds = ArrayList<String>()
        val expectedById = HashMap<String, LocalFlags>()
        for (mail in next.mails) {
            if (previousById[mail.id]?.type != mail.type) {
                changedIds.add(mail.id)
                val flags = LocalFlags(type = mail.type)
                expectedById[mail.id] = flags
                recordPending(mail.id, flags)
            }
        }
        if (changedIds.isEmpty()) return
        enqueueWrite {
            try {
                store.persistMailTypes(changedIds, type)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailSync", "persist_type ${error.javaClass.simpleName}: ${error.message}")
                rollbackPending(expectedById, restoreCatalog = false)
            }
        }
    }

    private fun persistTagAddition(previous: MailboxSession, next: MailboxSession, rawName: String) {
        if (showingSamples) return
        val previousById = previous.mails.indexById()
        val changedIds = ArrayList<String>()
        val expectedById = HashMap<String, LocalFlags>()
        for (mail in next.mails) {
            if (previousById[mail.id]?.tagNames != mail.tagNames) {
                changedIds.add(mail.id)
                val flags = LocalFlags(tagNames = mail.tagNames)
                expectedById[mail.id] = flags
                recordPending(mail.id, flags)
            }
        }
        if (changedIds.isEmpty()) return
        enqueueWrite {
            val committed = try {
                store.persistManualTag(changedIds, rawName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailSync", "persist_tag ${error.javaClass.simpleName}: ${error.message}")
                false
            }
            if (!committed) rollbackPending(expectedById, restoreCatalog = true)
        }
    }

    private fun enqueueWrite(task: suspend () -> Unit) {
        writeQueue.trySend(task)
    }

    private fun rollbackPending(
        expectedById: Map<String, LocalFlags>,
        restoreCatalog: Boolean,
    ) {
        viewModelScope.launch {
            if (showingSamples) return@launch
            for ((id, failed) in expectedById) {
                val current = pendingLocal[id] ?: continue
                val remaining = current.withoutMatching(failed)
                if (remaining.isEmpty) pendingLocal.remove(id) else pendingLocal[id] = remaining
            }
            if (restoreCatalog) {
                lastDbCatalog?.let { onDatabaseCatalog(it) }
            }
            lastDbMails?.let { onDatabaseMails(it) }
        }
    }

    private fun recordPending(id: String, update: LocalFlags) {
        val existing = pendingLocal[id]
        pendingLocal[id] = if (existing == null) update else existing.mergedWith(update)
    }

    override fun onCleared() {
        writeQueue.close()
        super.onCleared()
    }

    private fun publish(previous: MailboxSession, restyleRows: Boolean = false) {
        val now = System.currentTimeMillis()
        val reuse = if (!restyleRows && rowsReusable(previous, session, rowMinute, now)) {
            ListReuse(list.entries, chrome.sectionMailIds, list.tagGroups)
        } else {
            null
        }
        rowMinute = now / 60_000L
        val showClassifyingEnabled = showingSamples || classifyState.active
        val parkedClassifyingIds = if (showingSamples) emptySet() else classifyState.parkedMailIds
        val autoClassifyLimit = if (showingSamples) 0 else classifyState.autoClassifyLimit
        val projected = project(
            session = session,
            now = now,
            previousAccounts = chrome.accounts,
            reuse = reuse,
            badgeStyle = badgeStyle,
            weekDate = weekDateStyle,
            showClassifyingEnabled = showClassifyingEnabled,
            parkedClassifyingIds = parkedClassifyingIds,
            autoClassifyLimit = autoClassifyLimit,
        )
        if (projected.chrome != chrome) chrome = projected.chrome
        if (projected.list != list) list = projected.list
        val nextPlace = MailboxPlace(session.scope, session.section)
        val placeChanged = nextPlace != place
        if (placeChanged) place = nextPlace
        val nextSaved = if (showingSamples) emptyList() else session.accounts
        if (nextSaved != savedAccounts) savedAccounts = nextSaved
        if (session.reauthAccountIds != reauthAccountIds) reauthAccountIds = session.reauthAccountIds
        val contentChanged = previous.mails != session.mails ||
            previous.accounts != session.accounts ||
            previous.catalog != session.catalog
        if (contentChanged) contentEpoch++
        if (placeChanged && !showingSamples) restartWatch()
    }

    companion object {
        private const val SNAPSHOT_COALESCE_MS = 100L

        fun factory(
            accounts: List<Account>,
            mails: List<Mail>,
            catalog: TagCatalog,
            book: AccountBook,
            store: MailboxStorePort,
            sync: MailboxSyncPort,
            bodyWash: BodyWash,
            classifyPort: MailClassifyPort,
            display: DisplayPreferences,
            io: CoroutineDispatcher,
        ): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MailboxViewModel(
                        accounts,
                        mails,
                        catalog,
                        book,
                        store,
                        sync,
                        bodyWash,
                        classifyPort,
                        display,
                        io,
                    ) as T
                }
            }
        }
    }
}

private fun List<Mail>.indexById(): Map<String, Mail> {
    val map = HashMap<String, Mail>(size * 2)
    for (mail in this) map.putIfAbsent(mail.id, mail)
    return map
}
