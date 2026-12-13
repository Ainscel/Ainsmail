package com.ainscel.ainsmail.data.mail

import android.util.Log
import com.ainscel.ainsmail.data.imap.ImapConnectResult
import com.ainscel.ainsmail.data.imap.TextBodyFetch
import com.ainscel.ainsmail.data.imap.fetchTextBody
import com.ainscel.ainsmail.data.imap.openImapStore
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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 打开的信这一轮洗涤结果。失败不会清掉已经写好的文件。 */
sealed interface BodyAttempt {
    data object Saved : BodyAttempt
    data object Failed : BodyAttempt
    data object NeedsReauth : BodyAttempt
}

/**
 * 前台把未处理的信洗成文件。一次只开一条额外的 IMAP，不占用 IDLE 那条连接。
 * 离开前台只停后续任务，当前这一封写完再断开。
 */
class MailBodyPipeline(
    private val book: AccountBook,
    private val store: MailLocalStore,
    private val io: CoroutineDispatcher,
    private val autoLoadRemoteImages: () -> Boolean = { false },
) {
    private val queueLock = Mutex()
    private val priority = ArrayDeque<WashTask>()
    private val waiters = ArrayList<Waiter>()
    private val failures = HashMap<String, Failure>()
    private val accountHold = HashMap<String, Long>()
    private val reauthSent = HashSet<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var onNeedsReauth: (String) -> Unit = {}

    @Volatile
    private var paused = true

    @Volatile
    private var pendingReset = false

    private var openAccount: String? = null
    private var imap: Store? = null

    fun attach(scope: CoroutineScope) {
        this.scope = scope
    }

    /** 回到前台时标记在 IO 线程清掉上一轮的退避，重新扫未处理的信。 */
    fun resume(onNeedsReauth: (String) -> Unit) {
        this.onNeedsReauth = onNeedsReauth
        pendingReset = true
        paused = false
        if (job?.isActive == true) {
            wake.trySend(Unit)
            return
        }
        val currentScope = scope ?: return
        job = currentScope.launch(io) {
            try {
                loop()
            } finally {
                withContext(NonCancellable) {
                    closeConnection()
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
        job?.cancel()
        job = null
        wake.trySend(Unit)
    }

    /**
     * 插到队首并等这一轮结束。不看后台退避，打开的信可以立刻重试。
     * 调用方取消时不再占用名额，进行中的那一封仍会写完。
     */
    suspend fun prioritizeAndAwait(id: String): BodyAttempt =
        enqueue(WashTask(id, force = false, loadRemoteImages = autoLoadRemoteImages()))

    /** 再拉一次正文，并按打开图片的参数覆盖已经写好的文件。失败时原文件还在。 */
    suspend fun reloadImages(id: String): BodyAttempt =
        enqueue(WashTask(id, force = true, loadRemoteImages = true))

    private suspend fun enqueue(task: WashTask): BodyAttempt {
        val deferred = CompletableDeferred<BodyAttempt>()
        queueLock.withLock {
            priority.removeAll { it == task }
            priority.addFirst(task)
            waiters.add(Waiter(task, deferred))
        }
        wake.trySend(Unit)
        try {
            return deferred.await()
        } finally {
            queueLock.withLock { waiters.removeAll { it.deferred === deferred } }
        }
    }

    private suspend fun loop() {
        while (currentCoroutineContext().isActive) {
            if (paused) {
                closeConnection()
                wake.receive()
                continue
            }
            if (pendingReset) {
                pendingReset = false
                failures.clear()
                accountHold.clear()
                reauthSent.clear()
            }
            val task = nextTask()
            if (task == null) {
                withTimeoutOrNull(IDLE_WAIT_MS) { wake.receive() }
                continue
            }
            var attempt: BodyAttempt = BodyAttempt.Failed
            try {
                attempt = wash(task)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "wash id=${task.id} ${error.javaClass.simpleName}")
                closeConnection()
                noteFailure(task.id)
                attempt = BodyAttempt.Failed
            } finally {
                withContext(NonCancellable) { settle(task, attempt) }
            }
        }
    }

    private suspend fun nextTask(): WashTask? {
        val preferred = queueLock.withLock {
            if (priority.isEmpty()) null else priority.removeFirst()
        }
        if (preferred != null) return preferred
        val now = System.currentTimeMillis()
        val loadImages = autoLoadRemoteImages()
        for (id in store.unprocessedIds()) {
            if (ready(id, now)) return WashTask(id, force = false, loadRemoteImages = loadImages)
        }
        return null
    }

    private fun ready(id: String, now: Long): Boolean {
        val accountId = id.substringBefore(':')
        if ((accountHold[accountId] ?: 0L) > now) return false
        val failure = failures[id] ?: return true
        return failure.nextAt <= now
    }

    private suspend fun wash(task: WashTask): BodyAttempt {
        val id = task.id
        val header = store.findHeader(id) ?: return BodyAttempt.Failed
        if (!task.force && header.bodyProcessedAt != null) {
            failures.remove(id)
            return BodyAttempt.Saved
        }
        if (MailSyncGate.isDropped(header.accountId)) return BodyAttempt.Failed
        if (header.uid <= 0L) {
            return finish(id, prepareMailBody(html = null, plain = null))
        }
        val cursor = store.cursor(header.accountId, header.remoteFolder)
        if (cursor == null || cursor.folderPath.isBlank()) {
            noteFailure(id)
            return BodyAttempt.Failed
        }
        if (book.credentialsFor(header.accountId) == null) {
            noteFailure(id)
            return BodyAttempt.Failed
        }
        val imapStore = when (val link = connection(header.accountId)) {
            Link.Reauth -> return BodyAttempt.NeedsReauth
            Link.Failed -> {
                noteFailure(id)
                return BodyAttempt.Failed
            }
            is Link.Open -> link.store
        }
        return when (val fetched = fetchTextBody(imapStore, cursor.folderPath, header.uid)) {
            TextBodyFetch.NeedsReauth -> {
                closeConnection()
                reportReauth(header.accountId)
                BodyAttempt.NeedsReauth
            }
            is TextBodyFetch.Failed -> {
                Log.w(TAG, "fetch id=$id ${fetched.reason}")
                closeConnection()
                noteFailure(id)
                BodyAttempt.Failed
            }
            TextBodyFetch.Missing -> finish(id, prepareMailBody(html = null, plain = null))
            is TextBodyFetch.Found -> finish(
                id,
                prepareMailBody(fetched.html, fetched.plain, task.loadRemoteImages),
            )
        }
    }

    private fun connection(accountId: String): Link {
        val current = imap
        if (openAccount == accountId && current != null && current.isConnected) return Link.Open(current)
        closeConnection()
        val credentials = book.credentialsFor(accountId) ?: return Link.Failed
        return when (val connected = openImapStore(credentials)) {
            is ImapConnectResult.Ok -> {
                openAccount = accountId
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

    private suspend fun finish(id: String, prepared: PreparedBody): BodyAttempt {
        val saved = store.saveBody(
            id = id,
            html = prepared.html,
            markdown = prepared.markdown,
            preview = prepared.preview,
            processedAt = System.currentTimeMillis(),
        )
        return if (saved) {
            failures.remove(id)
            BodyAttempt.Saved
        } else {
            noteFailure(id)
            BodyAttempt.Failed
        }
    }

    private suspend fun settle(task: WashTask, attempt: BodyAttempt) {
        val pending = queueLock.withLock {
            val matched = waiters.filter { it.task == task }
            waiters.removeAll(matched)
            matched
        }
        for (waiter in pending) waiter.deferred.complete(attempt)
    }

    private suspend fun settleAll(attempt: BodyAttempt) {
        val pending = queueLock.withLock {
            val all = waiters.toList()
            waiters.clear()
            all
        }
        for (waiter in pending) waiter.deferred.complete(attempt)
    }

    private fun noteFailure(id: String) {
        val count = (failures[id]?.count ?: 0) + 1
        val delay = if (count >= FAIL_LIMIT) Long.MAX_VALUE / 4 else FAIL_STEP_MS * count
        failures[id] = Failure(count, System.currentTimeMillis() + delay)
    }

    private fun holdAccount(accountId: String, delayMs: Long) {
        accountHold[accountId] = System.currentTimeMillis() + delayMs
    }

    private fun reportReauth(accountId: String) {
        holdAccount(accountId, REAUTH_HOLD_MS)
        if (!reauthSent.add(accountId)) return
        onNeedsReauth(accountId)
    }

    private fun closeConnection() {
        val current = imap
        imap = null
        openAccount = null
        if (current == null) return
        runCatching {
            if (current.isConnected) current.close()
        }
    }

    private sealed interface Link {
        data class Open(val store: Store) : Link
        data object Reauth : Link
        data object Failed : Link
    }

    private data class WashTask(
        val id: String,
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
        const val IDLE_WAIT_MS = 15_000L
        const val CONNECT_HOLD_MS = 60_000L
        const val REAUTH_HOLD_MS = 5 * 60_000L
        const val FAIL_STEP_MS = 20_000L
        const val FAIL_LIMIT = 3
    }
}
