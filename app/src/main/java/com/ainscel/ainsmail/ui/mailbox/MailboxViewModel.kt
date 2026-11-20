package com.ainscel.ainsmail.ui.mailbox

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.ainscel.ainsmail.data.mail.BodyAttempt
import com.ainscel.ainsmail.data.mail.StoredHtml
import com.ainscel.ainsmail.data.prefs.DisplayPreferences
import com.ainscel.ainsmail.model.Account
import com.ainscel.ainsmail.model.AccountBadgeStyle
import com.ainscel.ainsmail.model.WeekDateStyle
import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailboxScope
import com.ainscel.ainsmail.model.Section
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.security.AccountBook
import com.ainscel.ainsmail.security.AccountDirectory
import com.ainscel.ainsmail.ui.detail.ReadingGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 首拉结果里界面需要知道的部分。凭证和异常原文留在数据层。 */
sealed interface MailboxSyncHint {
    val accountId: String
    data class NeedsReauth(override val accountId: String) : MailboxSyncHint
    data class Failed(override val accountId: String) : MailboxSyncHint
}

/** 正文清洗由组合根接上。本类不引用数据库和 IMAP。 */
class BodyWash(
    val attach: (CoroutineScope) -> Unit,
    val resume: (onNeedsReauth: (String) -> Unit) -> Unit,
    val pause: () -> Unit,
    val stop: () -> Unit,
    val prioritize: suspend (String) -> BodyAttempt,
    val readMarkdown: suspend (String) -> String?,
    val readHtml: suspend (String) -> StoredHtml?,
    val reloadImages: suspend (String) -> BodyAttempt,
    val invalidateBody: suspend (String) -> Unit,
)

/** 首拉结果。失败的账号不在 [readyIds] 里，这一轮不进入保活。 */
data class InitialSyncResult(
    val hints: List<MailboxSyncHint>,
    val readyIds: List<String>,
)

/**
 * 没有保存过账号时用传入的样例。
 * 一旦加密文件里有账号，会话改成这些账号，邮件改订本地库 Flow，并触发首拉。
 * 本类不引用数据库或 IMAP 类型；观察、同步、回写、按账号清库由组合根传入。
 */
class MailboxViewModel(
    private val sampleAccounts: List<Account>,
    private val sampleMails: List<Mail>,
    catalog: TagCatalog,
    private val book: AccountBook,
    private val observeMails: () -> Flow<List<Mail>>,
    private val syncAccounts: suspend (List<String>) -> InitialSyncResult,
    private val watchScope: suspend (List<String>, Section, (MailboxSyncHint) -> Unit) -> Unit,
    private val pushSeen: suspend (List<String>) -> Unit,
    private val persistMails: suspend (List<Mail>) -> Unit,
    private val forgetAccounts: suspend (List<String>) -> Unit,
    private val clearStoredMail: suspend () -> Unit,
    private val bodyWash: BodyWash,
    private val display: DisplayPreferences,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    private var showingSamples = true
    private var syncedAccountIds: Set<String> = emptySet()
    /** 已写库、库快照还没跟上的三个本机标记。 */
    private val pendingLocal = LinkedHashMap<String, LocalFlags>()
    /** 清库还没结束时，不要另开一轮首拉。 */
    private var forgetting = false
    private var forgetGeneration = 0
    private var foreground = false
    private var online = false
    private var snapshotPaused = false
    private var heldSnapshot: List<Mail>? = null
    private val initiallySynced = HashSet<String>()
    private var session = MailboxSession(
        accounts = sampleAccounts,
        mails = sampleMails,
        catalog = catalog,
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
    private var watchJob: Job? = null
    private var openJob: Job? = null
    private var openedId by mutableStateOf<String?>(null)
    private var openedReading by mutableStateOf<DetailReading>(DetailReading.Waiting)
    private val gate = ReadingGate()
    private var markdownText: String? = null
    private var bodyPhase = BodyPhase.Waiting
    private var imagesKnown = false
    private var imagesAllowed = false
    private var imagesBusy = false
    private var cachedHtmlId: String? = null
    private var cachedHtml: StoredHtml? = null
    private var reader by mutableStateOf(ReaderChrome())
    /** 上一轮保活退出并关掉连接之后，下一轮才开始。 */
    private val watchLock = Mutex()

    init {
        bodyWash.attach(viewModelScope)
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

    /** 空闲窗口靠它醒来。建好一槽、换了待载的信、或一份载完，都会加一。 */
    var webRevision by mutableIntStateOf(0)
        private set

    var readerHint by mutableStateOf<ReaderHint?>(null)
        private set

    /** 正文只订阅信件本身的变化，筛选和多选不带动正文重组。 */
    private var contentEpoch by mutableIntStateOf(0)

    fun onIntent(intent: MailboxIntent): AddTagResult? {
        val outcome = reduce(session, intent, System.nanoTime())
        val previous = session
        session = outcome.session
        if (session != previous) {
            publish(previous)
            if (intent.writesLocalMail()) persistLocal(previous, session)
            if (intent is MailboxIntent.ClearReauth && !showingSamples) {
                startRealMailPipeline(session.accounts.map { it.id })
            }
        }
        return outcome.tagResult
    }

    /** 调用方声明为 `() -> Unit` 时用这个，变更仍然只走 [onIntent]。 */
    fun perform(intent: MailboxIntent) {
        onIntent(intent)
    }

    /** 进程进入前台或离开。离开时停掉 IDLE。 */
    fun setForeground(foreground: Boolean) {
        if (this.foreground == foreground) return
        this.foreground = foreground
        if (foreground) resumeBody() else bodyWash.pause()
        restartWatch()
    }

    /** 默认网络有没有连通。没网时不刷新。 */
    fun setOnline(online: Boolean) {
        if (this.online == online) return
        this.online = online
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
        val step = nextSnapshot(paused = false, held = heldSnapshot, incoming = null)
        heldSnapshot = step.held
        val apply = step.apply ?: return
        if (!showingSamples) applySnapshot(apply)
    }

    /**
     * 在组合里调用。读取 [contentEpoch] 才会在信件变化后重组。
     * 打开哪封信由导航传入，不写入会话。
     */
    fun detail(id: String): MailDetailUi? {
        contentEpoch
        val chrome = reader
        val structural = session.detailOf(id, System.currentTimeMillis(), weekDateStyle) ?: return null
        if (showingSamples) return structural
        if (openedId != id) return structural.copy(reading = DetailReading.Waiting)
        return structural.copy(
            reading = openedReading,
            originalBusy = chrome.originalBusy,
            showImages = chrome.showImages,
            imagesBusy = chrome.imagesBusy,
            frontSlot = chrome.frontSlot,
        )
    }

    /**
     * 打开一封真信。已经洗好就读 Markdown；还没有就把这一封插到队首。
     * 这一轮失败就停在失败文案上，过一会儿再试。登录过期则等到重新登录。
     * 槽里已经有这封时直接用 WebView。否则先撤下当前网页，这封的文字先出来。
     */
    fun onMailOpened(id: String) {
        if (showingSamples) return
        if (openedId == id) {
            if (openJob?.isActive == true || bodyPhase != BodyPhase.Waiting) return
            openJob = viewModelScope.launch { loadOpenedBody(id) }
            return
        }
        openedId = id
        bodyPhase = BodyPhase.Waiting
        markdownText = null
        imagesKnown = false
        imagesAllowed = false
        imagesBusy = false
        cachedHtml = null
        cachedHtmlId = null
        gate.onOpen(id)
        syncReader()
        if (gate.pendingMailId != null) webRevision++
        openJob?.cancel()
        openJob = viewModelScope.launch { loadOpenedBody(id) }
    }

    /** 样例信没有 HTML。真信能显示就换上，否则按钮进入进行中，等空闲再载。 */
    fun requestOriginal(id: String) {
        if (showingSamples || openedId != id) {
            readerHint = ReaderHint(ReaderHintKind.OriginalFailed, System.nanoTime())
            return
        }
        when (gate.requestOriginal()) {
            ReadingGate.Original.Ignored -> Unit
            ReadingGate.Original.Shown -> syncReader()
            ReadingGate.Original.Busy -> {
                syncReader()
                webRevision++
            }
        }
    }

    /** 强制重洗这一封。正在用 WebView 看时，等空闲再载进隐藏槽。 */
    fun requestImages(id: String) {
        if (showingSamples || openedId != id || imagesBusy || !imagesKnown || imagesAllowed) return
        imagesBusy = true
        syncReader()
        viewModelScope.launch {
            val attempt = try {
                bodyWash.reloadImages(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailBody", "images id=$id ${error.javaClass.simpleName}")
                BodyAttempt.Failed
            }
            if (openedId != id) return@launch
            imagesBusy = false
            if (attempt != BodyAttempt.Saved) {
                readerHint = ReaderHint(ReaderHintKind.ImagesFailed, System.nanoTime())
                syncReader()
                return@launch
            }
            val html = try {
                bodyWash.readHtml(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailBody", "html id=$id ${error.javaClass.simpleName}")
                null
            }
            if (openedId != id) return@launch
            noteHtml(id, html)
            if (html?.allowsImages == true) gate.onImagesReady(id)
            syncReader()
            if (gate.pendingMailId != null) webRevision++
        }
    }

    fun consumeReaderHint() {
        readerHint = null
    }

    fun cachedHtml(id: String): StoredHtml? = if (cachedHtmlId == id) cachedHtml else null

    fun rememberHtml(id: String, html: StoredHtml) {
        noteHtml(id, html)
        syncReader()
    }

    fun isBodyFailed(): Boolean = openedId != null && bodyPhase == BodyPhase.Failed

    fun isBodyReady(): Boolean = openedId != null && bodyPhase == BodyPhase.Ready

    /** 用户刚打开的这封已经能载，不必再等半秒。创建和原版式预载不算。 */
    fun webLoadIsImmediate(): Boolean = gate.pendingImmediateLoad()

    /** 空闲窗口问下一件。隐藏槽里已经是这封时会直接换上，不再载。 */
    fun nextIdleAction(): ReadingGate.Action? {
        val before = gate.frontSlot
        val action = gate.nextAction()
        if (gate.frontSlot != before) syncReader()
        return action
    }

    fun onSlotCreated(slot: Int) {
        gate.onCreateSucceeded(slot)
        webRevision++
    }

    fun beginWebLoad(slot: Int, ticket: Int): Boolean = gate.onLoadStarted(slot, ticket)

    fun onWebLoadFinished(slot: Int, mailId: String, ok: Boolean) {
        when (gate.onLoadFinished(slot, mailId, ok)) {
            ReadingGate.LoadResult.Shown -> syncReader()
            ReadingGate.LoadResult.OriginalFailed -> {
                readerHint = ReaderHint(ReaderHintKind.OriginalFailed, System.nanoTime())
                syncReader()
            }
            ReadingGate.LoadResult.Ignored -> {
                syncReader()
                if (ok && gate.pendingMailId != null) webRevision++
            }
        }
    }

    /** 票号过期，下一轮空闲再看最新一封。 */
    fun retryWebIdle() {
        webRevision++
    }

    /**
     * 删掉本机已下载的正文。列表和账号留着。
     * 正打开的那封回到等待，并重新获取。
     */
    suspend fun clearMailCache() {
        clearStoredMail()
        if (showingSamples) return
        gate.onCacheCleared()
        cachedHtml = null
        cachedHtmlId = null
        markdownText = null
        imagesKnown = false
        imagesAllowed = false
        imagesBusy = false
        bodyPhase = BodyPhase.Waiting
        syncReader()
        webRevision++
        resumeBody()
        val id = openedId ?: return
        openJob?.cancel()
        openJob = viewModelScope.launch { loadOpenedBody(id) }
    }

    /** 两份一起释放。正开着的那封回到 Markdown，重建后也不自动换上。 */
    fun onWebReleased() {
        gate.onReleased()
        if (openedReading is DetailReading.Html) {
            openedReading = markdownText?.let { DetailReading.Markdown(it) } ?: DetailReading.Waiting
        }
        syncReader()
        webRevision++
    }

    private suspend fun loadOpenedBody(id: String) {
        var forceWash = false
        var readMisses = 0
        while (currentCoroutineContext().isActive && openedId == id) {
            val mail = session.mails.find { it.id == id } ?: return
            if (!mail.bodyReady || forceWash) {
                when (val attempt = bodyWash.prioritize(id)) {
                    BodyAttempt.Saved -> forceWash = false
                    BodyAttempt.Failed -> {
                        if (openedId != id) return
                        bodyPhase = BodyPhase.Failed
                        syncReader()
                        delay(BODY_RETRY_MS)
                        continue
                    }
                    BodyAttempt.NeedsReauth -> {
                        if (openedId != id) return
                        bodyPhase = BodyPhase.Failed
                        syncReader()
                        waitUntilLoginFresh(mail.accountId)
                        if (openedId != id) return
                        bodyPhase = BodyPhase.Waiting
                        syncReader()
                        continue
                    }
                }
            }
            if (openedId != id) return
            val text = try {
                bodyWash.readMarkdown(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailBody", "read id=$id ${error.javaClass.simpleName}")
                null
            }
            val html = try {
                bodyWash.readHtml(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailBody", "html id=$id ${error.javaClass.simpleName}")
                null
            }
            if (openedId != id) return
            if (text != null) {
                noteHtml(id, html)
                bodyPhase = BodyPhase.Ready
                markdownText = text
                syncReader()
                if (gate.pendingMailId == id && html != null) webRevision++
                return
            }
            readMisses++
            bodyPhase = BodyPhase.Failed
            syncReader()
            forceWash = true
            val cleared = try {
                bodyWash.invalidateBody(id)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailBody", "invalidate id=$id ${error.javaClass.simpleName}")
                false
            }
            if (!cleared || readMisses >= BODY_READ_MISS_LIMIT) delay(BODY_RETRY_MS)
        }
    }

    /** 过期标记出现后，等到用户重新登录再洗。标记没写上时隔一段时间再试，避免空转连 IMAP。 */
    private suspend fun waitUntilLoginFresh(accountId: String) {
        if (!awaitReauthMarked(accountId, REAUTH_MARK_MS) &&
            !awaitReauthMarked(accountId, BODY_REAUTH_RETRY_MS)
        ) {
            return
        }
        snapshotFlow { accountId !in reauthAccountIds }.first { it }
    }

    private suspend fun awaitReauthMarked(accountId: String, timeoutMs: Long): Boolean {
        if (accountId in reauthAccountIds) return true
        return withTimeoutOrNull(timeoutMs) {
            snapshotFlow { accountId in reauthAccountIds }.first { it }
        } != null
    }

    private fun noteHtml(id: String, html: StoredHtml?) {
        if (openedId != id) return
        cachedHtmlId = id
        cachedHtml = html
        imagesKnown = html != null
        imagesAllowed = html?.allowsImages == true
    }

    private fun syncReader() {
        openedReading = when {
            gate.showingHtml -> DetailReading.Html
            bodyPhase == BodyPhase.Failed -> DetailReading.Failed
            markdownText != null -> DetailReading.Markdown(markdownText!!)
            else -> DetailReading.Waiting
        }
        reader = ReaderChrome(
            originalBusy = gate.isOriginalBusy,
            showImages = imagesKnown && !imagesAllowed && bodyPhase == BodyPhase.Ready,
            imagesBusy = imagesBusy,
            frontSlot = gate.frontSlot,
        )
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
                pendingLocal.clear()
                stopRealMailPipeline()
                    onIntent(MailboxIntent.RestoreSamples(sampleAccounts, sampleMails))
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
                forgetAccounts(removed)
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
                observeMails().collectLatest { mails ->
                    if (showingSamples) return@collectLatest
                    onDatabaseMails(mails)
                }
            }
        }
        if (foreground) resumeBody()
        restartWatch()
    }

    private fun stopRealMailPipeline() {
        observeJob?.cancel()
        observeJob = null
        watchJob?.cancel()
        watchJob = null
        openJob?.cancel()
        openJob = null
        bodyWash.stop()
    }

    private fun resumeBody() {
        if (showingSamples || !foreground) return
        bodyWash.resume { accountId ->
            viewModelScope.launch { showHints(listOf(MailboxSyncHint.NeedsReauth(accountId))) }
        }
    }

    private fun restartWatch() {
        watchJob?.cancel()
        watchJob = viewModelScope.launch {
            watchLock.withLock {
                if (showingSamples || forgetting || !foreground) return@withLock
                val ids = scopeIds()
                val section = session.section
                val unchecked = ids.filter { it !in initiallySynced }
                if (unchecked.isNotEmpty()) {
                    if (!online) return@withLock
                    val result = syncAccounts(unchecked)
                    showHints(result.hints)
                    initiallySynced.addAll(result.readyIds)
                }
                if (!foreground || !online || showingSamples || !currentCoroutineContext().isActive) return@withLock
                val ready = ids.filter { it in initiallySynced }
                if (ready.isEmpty()) return@withLock
                watchScope(ready, section) { hint ->
                    viewModelScope.launch { showHints(listOf(hint)) }
                }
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
        applySnapshot(apply)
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
        val previousById = HashMap<String, Mail>(previous.mails.size)
        for (mail in previous.mails) previousById.putIfAbsent(mail.id, mail)
        val changed = ArrayList<Mail>()
        for (mail in next.mails) {
            if (previousById[mail.id] != mail) changed.add(mail)
        }
        if (changed.isEmpty()) return
        for (mail in changed) pendingLocal[mail.id] = mail.localFlags()
        val readAccounts = ArrayList<String>()
        for (mail in changed) {
            val prior = previousById[mail.id] ?: continue
            if (prior.unread && !mail.unread) readAccounts.add(mail.accountId)
        }
        viewModelScope.launch(io) {
            try {
                persistMails(changed)
                if (readAccounts.isNotEmpty()) pushSeen(readAccounts.distinct())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AinsmailSync", "persist_local ${error.javaClass.simpleName}: ${error.message}")
            }
        }
    }

    private fun publish(previous: MailboxSession, restyleRows: Boolean = false) {
        val now = System.currentTimeMillis()
        val reuse = if (!restyleRows && rowsReusable(previous, session, rowMinute, now)) {
            ListReuse(list.entries, chrome.sectionMailIds, list.tagGroups)
        } else {
            null
        }
        rowMinute = now / 60_000L
        val projected = project(session, now, chrome.accounts, reuse, badgeStyle, weekDateStyle)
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

    private enum class BodyPhase { Waiting, Failed, Ready }

    private data class ReaderChrome(
        val originalBusy: Boolean = false,
        val showImages: Boolean = false,
        val imagesBusy: Boolean = false,
        val frontSlot: Int? = null,
    )

    companion object {
        private const val BODY_RETRY_MS = 10_000L
        private const val BODY_READ_MISS_LIMIT = 3
        private const val REAUTH_MARK_MS = 2_000L
        private const val BODY_REAUTH_RETRY_MS = 5 * 60_000L

        fun factory(
            accounts: List<Account>,
            mails: List<Mail>,
            catalog: TagCatalog,
            book: AccountBook,
            observeMails: () -> Flow<List<Mail>>,
            syncAccounts: suspend (List<String>) -> InitialSyncResult,
            watchScope: suspend (List<String>, Section, (MailboxSyncHint) -> Unit) -> Unit,
            pushSeen: suspend (List<String>) -> Unit,
            persistMails: suspend (List<Mail>) -> Unit,
            forgetAccounts: suspend (List<String>) -> Unit,
            clearStoredMail: suspend () -> Unit,
            bodyWash: BodyWash,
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
                        observeMails,
                        syncAccounts,
                        watchScope,
                        pushSeen,
                        persistMails,
                        forgetAccounts,
                        clearStoredMail,
                        bodyWash,
                        display,
                        io,
                    ) as T
                }
            }
        }
    }
}
