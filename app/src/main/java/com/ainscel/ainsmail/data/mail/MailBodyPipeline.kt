package com.ainscel.ainsmail.data.mail

import android.util.Log
import com.ainscel.ainsmail.data.imap.BatchTextFetch
import com.ainscel.ainsmail.data.imap.ImapConnectResult
import com.ainscel.ainsmail.data.imap.ImapConnector
import com.ainscel.ainsmail.data.imap.ImapTextFolderSession
import com.ainscel.ainsmail.data.imap.TextBodyFetch
import com.ainscel.ainsmail.security.AccountBook
import jakarta.mail.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 打开的信这一轮洗涤结果。失败不会清掉已经写好的文件。 */
sealed interface BodyAttempt {
    data object Saved : BodyAttempt
    data object Failed : BodyAttempt
    data object NeedsReauth : BodyAttempt
}

/**
 * 事件驱动的前台正文洗涤管道：
 * - 监听 [MailLocalStore.headersInserted]，新信头落库即零延迟唤醒，空闲时零轮询挂起。
 * - 按账号分轨并发（后台最多 [MAX_ACCOUNT_WORKERS] 个账号并行），同账号复用 IMAP 连接与只读文件夹，
 *   并对同夹一批未洗邮件一次性预取 BODYSTRUCTURE，消除跨账号反复重连与逐封开关夹开销。
 * - CPU 密集的 Jsoup/CSS 清洗统一经 [cleanSemaphore]（单许可）串行通过，避免多核飙频发烫与抢占渲染帧。
 * - 离开前台只停后续任务，当前这一封写完再关闭文件夹与连接。
 */
class MailBodyPipeline(
    private val book: AccountBook,
    private val connector: ImapConnector,
    private val store: MailLocalStore,
    private val io: CoroutineDispatcher,
    private val autoLoadRemoteImages: () -> Boolean = { false },
) {
    private val stateLock = Mutex()
    private val priority = ArrayDeque<WashTask>()
    private val waiters = ArrayList<Waiter>()
    private val failures = HashMap<String, Failure>()
    private val accountHold = HashMap<String, Long>()
    private val reauthSent = HashSet<String>()
    private val activeWorkers = HashMap<String, Job>()
    private val cleanSemaphore = Semaphore(MAX_CONCURRENT_CLEAN)
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private var scope: CoroutineScope? = null
    private var coordinatorJob: Job? = null
    private var signalJob: Job? = null
    private var onNeedsReauth: (String) -> Unit = {}

    @Volatile
    private var paused = true

    @Volatile
    private var pendingReset = false

    fun attach(scope: CoroutineScope) {
        val scopeChanged = this.scope !== scope
        this.scope = scope
        if (scopeChanged) {
            signalJob?.cancel()
            signalJob = null
        }
        if (signalJob?.isActive != true) {
            signalJob = scope.launch(io) {
                store.headersInserted.collect {
                    if (!paused) wake.trySend(Unit)
                }
            }
        }
    }

    /** 回到前台时标记在 IO 线程清掉上一轮的退避，立刻扫描未处理的信。 */
    fun resume(onNeedsReauth: (String) -> Unit) {
        this.onNeedsReauth = onNeedsReauth
        pendingReset = true
        paused = false
        if (coordinatorJob?.isActive == true) {
            wake.trySend(Unit)
            return
        }
        val currentScope = scope ?: return
        if (signalJob?.isActive != true) attach(currentScope)
        coordinatorJob = currentScope.launch(io) {
            try {
                coordinate()
            } finally {
                withContext(NonCancellable) {
                    cancelWorkers()
                    settleAll(BodyAttempt.Failed)
                }
            }
        }
    }

    fun pause() {
        paused = true
        wake.trySend(Unit)
    }

    fun stop() {
        paused = true
        coordinatorJob?.cancel()
        coordinatorJob = null
        wake.trySend(Unit)
    }

    /**
     * 插到对应账号队首并等这一轮结束。不看后台退避，打开的信可以立刻重试。
     * 调用方取消时不再占用名额，进行中的那一封仍会写完。
     */
    suspend fun prioritizeAndAwait(id: String): BodyAttempt =
        enqueue(
            WashTask(
                id = id,
                accountId = resolveAccountId(id),
                force = false,
                loadRemoteImages = autoLoadRemoteImages(),
            ),
        )

    /** 再拉一次正文，并按打开图片的参数覆盖已经写好的文件。失败时原文件还在。 */
    suspend fun reloadImages(id: String): BodyAttempt =
        enqueue(
            WashTask(
                id = id,
                accountId = resolveAccountId(id),
                force = true,
                loadRemoteImages = true,
            ),
        )

    private suspend fun resolveAccountId(id: String): String =
        store.findHeader(id)?.accountId ?: id.substringBefore(':')

    private suspend fun enqueue(task: WashTask): BodyAttempt {
        val deferred = CompletableDeferred<BodyAttempt>()
        stateLock.withLock {
            priority.removeAll { it == task }
            priority.addFirst(task)
            waiters.add(Waiter(task, deferred))
        }
        wake.trySend(Unit)
        try {
            return deferred.await()
        } finally {
            stateLock.withLock { waiters.removeAll { it.deferred === deferred } }
        }
    }

    private suspend fun coordinate() {
        val workerScope = scope ?: return
        while (currentCoroutineContext().isActive) {
            if (paused) {
                wake.receive()
                continue
            }
            if (pendingReset) {
                pendingReset = false
                stateLock.withLock {
                    failures.clear()
                    accountHold.clear()
                    reauthSent.clear()
                }
            }

            val refs = store.unprocessedRefs(SCAN_LIMIT)
            val now = System.currentTimeMillis()
            val launchList = ArrayList<String>()
            var nextRetryDelayMs: Long? = null

            stateLock.withLock {
                // 清理已经结束的工作协程句柄。
                val iterator = activeWorkers.entries.iterator()
                while (iterator.hasNext()) {
                    if (!iterator.next().value.isActive) iterator.remove()
                }

                // 1. 用户点开的优先任务涉及的账号立即启动，不被后台账号占满额度卡住。
                for (task in priority) {
                    if (task.accountId !in activeWorkers && task.accountId !in launchList) {
                        launchList.add(task.accountId)
                    }
                }

                // 2. 常规后台账号按最新未洗信的先后顺序启动，最多同时跑 MAX_ACCOUNT_WORKERS 个账号。
                var bgSlots = (MAX_ACCOUNT_WORKERS - activeWorkers.size - launchList.size).coerceAtLeast(0)
                if (bgSlots > 0) {
                    val seenAccounts = HashSet<String>()
                    for (ref in refs) {
                        if (ref.accountId in activeWorkers || ref.accountId in launchList) continue
                        if (!seenAccounts.add(ref.accountId)) continue
                        if (hasReadyWorkUnlocked(refs, ref.accountId, now)) {
                            launchList.add(ref.accountId)
                            bgSlots--
                            if (bgSlots == 0) break
                        }
                    }
                }

                // 3. 若当前没有可立刻启动的新账号，且有延迟重试中的项，计算最近的退避唤醒时间。
                if (launchList.isEmpty() && activeWorkers.isEmpty()) {
                    nextRetryDelayMs = earliestRetryDelayUnlocked(refs, now)
                }

                for (accountId in launchList) {
                    activeWorkers[accountId] = workerScope.launch(io) {
                        runAccountWorker(accountId)
                    }
                }
            }

            if (launchList.isNotEmpty()) continue
            val delayMs = nextRetryDelayMs
            if (delayMs != null) {
                withTimeoutOrNull(delayMs.coerceAtLeast(MIN_RETRY_WAIT_MS)) { wake.receive() }
            } else {
                // 没有任何未处理任务或退避中的项：彻底挂起，零轮询唤醒。
                wake.receive()
            }
        }
    }

    private suspend fun runAccountWorker(accountId: String) {
        val folderSession = ImapTextFolderSession()
        var imap: Store? = null

        fun closeLink() {
            folderSession.close()
            val current = imap
            imap = null
            if (current != null) {
                runCatching {
                    if (current.isConnected) current.close()
                }
            }
        }

        suspend fun ensureLink(): Link {
            val current = imap
            if (current != null && current.isConnected) return Link.Open(current)
            closeLink()
            return when (val connected = connector.open(accountId)) {
                is ImapConnectResult.Ok -> {
                    imap = connected.store
                    Link.Open(connected.store)
                }
                ImapConnectResult.NeedsReauth -> {
                    reportReauth(accountId)
                    Link.Reauth
                }
                is ImapConnectResult.Failed -> {
                    Log.w(TAG, "connect account=$accountId ${connected.reason}")
                    holdAccount(accountId, CONNECT_HOLD_MS)
                    Link.Failed
                }
            }
        }

        try {
            while (currentCoroutineContext().isActive && !paused && !MailSyncGate.isDropped(accountId)) {
                val preferred = pollPriorityFor(accountId)
                if (preferred != null) {
                    val outcome = runSingleTask(
                        task = preferred,
                        ensureLink = ::ensureLink,
                        closeLink = ::closeLink,
                        folderSession = folderSession,
                    )
                    if (outcome == AccountFlow.StopAccount) break
                    continue
                }

                val batch = nextFolderBatch(accountId)
                if (batch.isEmpty()) break

                val folderName = batch.first().remoteFolder
                val cursor = store.cursor(accountId, folderName)
                if (cursor == null || cursor.folderPath.isBlank()) {
                    for (ref in batch) noteFailure(ref.id)
                    continue
                }
                if (book.credentialsFor(accountId) == null) {
                    for (ref in batch) noteFailure(ref.id)
                    break
                }

                val loadImages = autoLoadRemoteImages()
                val localOnly = batch.filter { it.uid <= 0L }
                val remoteRefs = batch.filter { it.uid > 0L }

                if (localOnly.isNotEmpty()) {
                    val emptyEntries = ArrayList<SavedBodyEntry>(localOnly.size)
                    for (ref in localOnly) {
                        val prepared = cleanSemaphore.withPermit { prepareMailBody(html = null, plain = null) }
                        emptyEntries.add(
                            SavedBodyEntry(
                                id = ref.id,
                                html = prepared.html,
                                markdown = prepared.markdown,
                                preview = prepared.preview,
                                processedAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                    flushSavedBodies(emptyEntries)
                }

                if (remoteRefs.isEmpty()) continue
                if (remoteRefs.size == 1) {
                    val ref = remoteRefs.first()
                    val task = WashTask(
                        id = ref.id,
                        accountId = accountId,
                        force = false,
                        loadRemoteImages = loadImages,
                    )
                    val outcome = runSingleTask(
                        task = task,
                        ensureLink = ::ensureLink,
                        closeLink = ::closeLink,
                        folderSession = folderSession,
                    )
                    if (outcome == AccountFlow.StopAccount) break
                    continue
                }

                // 批量 UID FETCH：一次往返拿齐整批 BODYSTRUCTURE，1～2 次往返灌回全部目标正文段。
                val imapStore = when (val link = ensureLink()) {
                    Link.Reauth -> break
                    Link.Failed -> {
                        for (ref in remoteRefs) noteFailure(ref.id)
                        break
                    }
                    is Link.Open -> link.store
                }
                val batchFetch = folderSession.fetchBatch(
                    store = imapStore,
                    folderPath = cursor.folderPath,
                    uids = remoteRefs.map { it.uid },
                )
                val ok = when (batchFetch) {
                    BatchTextFetch.NeedsReauth -> {
                        closeLink()
                        reportReauth(accountId)
                        break
                    }
                    is BatchTextFetch.Failed -> {
                        Log.w(TAG, "batch_fetch account=$accountId folder=$folderName ${batchFetch.reason}")
                        closeLink()
                        for (ref in remoteRefs) noteFailure(ref.id)
                        continue
                    }
                    is BatchTextFetch.Ok -> batchFetch
                }

                val refByUid = HashMap<Long, UnprocessedMailRef>(remoteRefs.size)
                for (ref in remoteRefs) refByUid[ref.uid] = ref

                val pendingSaves = ArrayList<SavedBodyEntry>(SAVE_CHUNK_SIZE)
                var interruptedByPriority = false
                var stopAccount = false
                for (ref in remoteRefs) {
                    if (!currentCoroutineContext().isActive || paused || MailSyncGate.isDropped(accountId)) {
                        stopAccount = true
                        break
                    }
                    val fetched = ok.results[ref.uid] ?: continue
                    val prepared = when (fetched) {
                        is TextBodyFetch.Found -> cleanSemaphore.withPermit {
                            prepareMailBody(fetched.html, fetched.plain, loadImages)
                        }
                        TextBodyFetch.Missing -> cleanSemaphore.withPermit {
                            prepareMailBody(html = null, plain = null)
                        }
                        TextBodyFetch.NeedsReauth,
                        is TextBodyFetch.Failed,
                        -> continue
                    }
                    pendingSaves.add(
                        SavedBodyEntry(
                            id = ref.id,
                            html = prepared.html,
                            markdown = prepared.markdown,
                            preview = prepared.preview,
                            processedAt = System.currentTimeMillis(),
                        ),
                    )
                    if (pendingSaves.size >= SAVE_CHUNK_SIZE) {
                        flushSavedBodies(pendingSaves)
                        pendingSaves.clear()
                    }
                    if (hasPriorityFor(accountId)) {
                        interruptedByPriority = true
                        break
                    }
                }
                if (pendingSaves.isNotEmpty()) {
                    flushSavedBodies(pendingSaves)
                    pendingSaves.clear()
                }
                if (stopAccount) break
                if (interruptedByPriority) continue

                for (uid in ok.fallbackUids) {
                    if (!currentCoroutineContext().isActive || paused || MailSyncGate.isDropped(accountId)) {
                        stopAccount = true
                        break
                    }
                    if (hasPriorityFor(accountId)) break
                    val ref = refByUid[uid] ?: continue
                    val task = WashTask(
                        id = ref.id,
                        accountId = accountId,
                        force = false,
                        loadRemoteImages = loadImages,
                    )
                    val outcome = runSingleTask(
                        task = task,
                        ensureLink = ::ensureLink,
                        closeLink = ::closeLink,
                        folderSession = folderSession,
                    )
                    if (outcome == AccountFlow.StopAccount) {
                        stopAccount = true
                        break
                    }
                }
                if (stopAccount) break
            }
        } finally {
            withContext(NonCancellable) {
                closeLink()
                stateLock.withLock {
                    if (activeWorkers[accountId] === currentCoroutineContext()[Job]) {
                        activeWorkers.remove(accountId)
                    }
                }
                wake.trySend(Unit)
            }
        }
    }

    private suspend fun runSingleTask(
        task: WashTask,
        ensureLink: suspend () -> Link,
        closeLink: () -> Unit,
        folderSession: ImapTextFolderSession,
    ): AccountFlow {
        var attempt: BodyAttempt = BodyAttempt.Failed
        var flow = AccountFlow.Continue
        try {
            val result = wash(task, ensureLink, closeLink, folderSession)
            attempt = result.attempt
            flow = result.flow
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "wash id=${task.id} ${error.javaClass.simpleName}")
            closeLink()
            noteFailure(task.id)
            attempt = BodyAttempt.Failed
        } finally {
            withContext(NonCancellable) { settle(task, attempt) }
        }
        return flow
    }

    private suspend fun wash(
        task: WashTask,
        ensureLink: suspend () -> Link,
        closeLink: () -> Unit,
        folderSession: ImapTextFolderSession,
    ): WashOutcome {
        val id = task.id
        val header = store.findHeader(id) ?: return WashOutcome(BodyAttempt.Failed, AccountFlow.Continue)
        if (!task.force && header.bodyProcessedAt != null) {
            clearFailure(id)
            return WashOutcome(BodyAttempt.Saved, AccountFlow.Continue)
        }
        if (MailSyncGate.isDropped(header.accountId)) {
            return WashOutcome(BodyAttempt.Failed, AccountFlow.StopAccount)
        }
        if (header.uid <= 0L) {
            val prepared = cleanSemaphore.withPermit { prepareMailBody(html = null, plain = null) }
            return WashOutcome(finish(id, prepared), AccountFlow.Continue)
        }
        val cursor = store.cursor(header.accountId, header.remoteFolder)
        if (cursor == null || cursor.folderPath.isBlank()) {
            noteFailure(id)
            return WashOutcome(BodyAttempt.Failed, AccountFlow.Continue)
        }
        if (book.credentialsFor(header.accountId) == null) {
            noteFailure(id)
            return WashOutcome(BodyAttempt.Failed, AccountFlow.StopAccount)
        }
        val imapStore = when (val link = ensureLink()) {
            Link.Reauth -> return WashOutcome(BodyAttempt.NeedsReauth, AccountFlow.StopAccount)
            Link.Failed -> {
                noteFailure(id)
                return WashOutcome(BodyAttempt.Failed, AccountFlow.StopAccount)
            }
            is Link.Open -> link.store
        }
        return when (val fetched = folderSession.fetch(imapStore, cursor.folderPath, header.uid)) {
            TextBodyFetch.NeedsReauth -> {
                closeLink()
                reportReauth(header.accountId)
                WashOutcome(BodyAttempt.NeedsReauth, AccountFlow.StopAccount)
            }
            is TextBodyFetch.Failed -> {
                Log.w(TAG, "fetch id=$id ${fetched.reason}")
                closeLink()
                noteFailure(id)
                WashOutcome(BodyAttempt.Failed, AccountFlow.Continue)
            }
            TextBodyFetch.Missing -> {
                val prepared = cleanSemaphore.withPermit { prepareMailBody(html = null, plain = null) }
                WashOutcome(finish(id, prepared), AccountFlow.Continue)
            }
            is TextBodyFetch.Found -> {
                val prepared = cleanSemaphore.withPermit {
                    prepareMailBody(fetched.html, fetched.plain, task.loadRemoteImages)
                }
                WashOutcome(finish(id, prepared), AccountFlow.Continue)
            }
        }
    }

    private suspend fun nextFolderBatch(accountId: String): List<UnprocessedMailRef> {
        val refs = store.unprocessedRefs(SCAN_LIMIT)
        val now = System.currentTimeMillis()
        return stateLock.withLock {
            if ((accountHold[accountId] ?: 0L) > now) return@withLock emptyList()
            var targetFolder: String? = null
            val batch = ArrayList<UnprocessedMailRef>(BATCH_PREFETCH_SIZE)
            for (ref in refs) {
                if (ref.accountId != accountId) continue
                if (!readyMailUnlocked(ref.id, now)) continue
                if (targetFolder == null) targetFolder = ref.remoteFolder
                if (ref.remoteFolder != targetFolder) continue
                batch.add(ref)
                if (batch.size >= BATCH_PREFETCH_SIZE) break
            }
            batch
        }
    }

    private suspend fun pollPriorityFor(accountId: String): WashTask? = stateLock.withLock {
        val index = priority.indexOfFirst { it.accountId == accountId }
        if (index < 0) null else priority.removeAt(index)
    }

    private suspend fun hasPriorityFor(accountId: String): Boolean = stateLock.withLock {
        priority.any { it.accountId == accountId }
    }

    private fun hasReadyWorkUnlocked(
        refs: List<UnprocessedMailRef>,
        accountId: String,
        now: Long,
    ): Boolean {
        if ((accountHold[accountId] ?: 0L) > now) return false
        for (ref in refs) {
            if (ref.accountId == accountId && readyMailUnlocked(ref.id, now)) return true
        }
        return false
    }

    private fun readyMailUnlocked(id: String, now: Long): Boolean {
        val failure = failures[id] ?: return true
        return failure.nextAt <= now
    }

    private fun earliestRetryDelayUnlocked(refs: List<UnprocessedMailRef>, now: Long): Long? {
        var earliest = Long.MAX_VALUE
        for (ref in refs) {
            val holdUntil = accountHold[ref.accountId] ?: 0L
            val failUntil = failures[ref.id]?.nextAt ?: 0L
            val readyAt = maxOf(holdUntil, failUntil)
            if (readyAt > now && readyAt < Long.MAX_VALUE / 8) {
                if (readyAt < earliest) earliest = readyAt
            }
        }
        return if (earliest == Long.MAX_VALUE) null else (earliest - now).coerceAtLeast(MIN_RETRY_WAIT_MS)
    }

    private suspend fun flushSavedBodies(entries: List<SavedBodyEntry>) {
        val saved = store.saveBodies(entries)
        for (entry in entries) {
            if (entry.id in saved) {
                clearFailure(entry.id)
            } else {
                noteFailure(entry.id)
            }
        }
    }

    private suspend fun finish(id: String, prepared: PreparedBody): BodyAttempt {
        val saved = store.saveBody(
            id = id,
            html = prepared.html,
            markdown = prepared.markdown,
            preview = prepared.preview,
            processedAt = System.currentTimeMillis(),
        )
        return if (saved) {
            clearFailure(id)
            BodyAttempt.Saved
        } else {
            noteFailure(id)
            BodyAttempt.Failed
        }
    }

    private suspend fun settle(task: WashTask, attempt: BodyAttempt) {
        val pending = stateLock.withLock {
            val matched = waiters.filter { it.task == task }
            waiters.removeAll(matched)
            matched
        }
        for (waiter in pending) waiter.deferred.complete(attempt)
    }

    private suspend fun settleAll(attempt: BodyAttempt) {
        val pending = stateLock.withLock {
            val all = waiters.toList()
            waiters.clear()
            all
        }
        for (waiter in pending) waiter.deferred.complete(attempt)
    }

    private suspend fun cancelWorkers() {
        val running = stateLock.withLock {
            val list = activeWorkers.values.toList()
            activeWorkers.clear()
            list
        }
        for (job in running) job.cancel()
    }

    private suspend fun clearFailure(id: String) {
        stateLock.withLock { failures.remove(id) }
    }

    private suspend fun noteFailure(id: String) {
        stateLock.withLock {
            val count = (failures[id]?.count ?: 0) + 1
            val delay = if (count >= FAIL_LIMIT) Long.MAX_VALUE / 4 else FAIL_STEP_MS * count
            failures[id] = Failure(count, System.currentTimeMillis() + delay)
        }
    }

    private suspend fun holdAccount(accountId: String, delayMs: Long) {
        stateLock.withLock {
            accountHold[accountId] = System.currentTimeMillis() + delayMs
        }
    }

    private suspend fun reportReauth(accountId: String) {
        val shouldNotify = stateLock.withLock {
            accountHold[accountId] = System.currentTimeMillis() + REAUTH_HOLD_MS
            reauthSent.add(accountId)
        }
        if (shouldNotify) onNeedsReauth(accountId)
    }

    private sealed interface Link {
        data class Open(val store: Store) : Link
        data object Reauth : Link
        data object Failed : Link
    }

    private enum class AccountFlow {
        Continue,
        StopAccount,
    }

    private data class WashOutcome(
        val attempt: BodyAttempt,
        val flow: AccountFlow,
    )

    private data class WashTask(
        val id: String,
        val accountId: String,
        val force: Boolean,
        val loadRemoteImages: Boolean,
    )

    private data class Waiter(
        val task: WashTask,
        val deferred: CompletableDeferred<BodyAttempt>,
    )

    private data class Failure(val count: Int, val nextAt: Long)

    private companion object {
        const val TAG = "AinsmailBody"
        const val MAX_ACCOUNT_WORKERS = 2
        const val MAX_CONCURRENT_CLEAN = 1
        const val BATCH_PREFETCH_SIZE = 12
        const val SAVE_CHUNK_SIZE = 4
        const val SCAN_LIMIT = 60
        const val MIN_RETRY_WAIT_MS = 1_000L
        const val CONNECT_HOLD_MS = 60_000L
        const val REAUTH_HOLD_MS = 5 * 60_000L
        const val FAIL_STEP_MS = 20_000L
        const val FAIL_LIMIT = 3
    }
}
