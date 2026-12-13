package com.ainscel.ainsmail.data.classify

import android.util.Log
import com.ainscel.ainsmail.data.mail.MailLocalStore
import com.ainscel.ainsmail.data.mail.MailSyncGate
import com.ainscel.ainsmail.data.prefs.AiPreferences
import com.ainscel.ainsmail.model.AI_CONCURRENCY_DEFAULT
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MAX
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MIN
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagCollectionConfig
import com.ainscel.ainsmail.security.SecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 分类管道对本地库的窄端口，隔离 Room 实现便于纯 JVM 单测。 */
interface ClassificationStore {
    val bodySaved: Flow<Unit>
    val headersInserted: Flow<Unit> get() = emptyFlow()
    suspend fun unclassifiedInboxMails(limit: Int, windowLimit: Int = 0): List<ClassifiableMail>
    suspend fun findClassifiableMail(id: String): ClassifiableMail?
    suspend fun readMarkdown(id: String): String?
    suspend fun currentTagCatalog(): TagCatalog
    suspend fun commitModelClassification(
        id: String,
        type: MailType,
        tags: List<String>,
        nowMillis: Long,
    ): Boolean
}

sealed interface ClassificationStatus {
    /** 未配置密钥：不发起任何请求，列表静默不显示「分类中」。 */
    data object Unconfigured : ClassificationStatus

    /** 方案 B 批量归纳尚未完成：暂停常规分类与打标，列表不显示「分类中」。 */
    data object PausedForBootstrap : ClassificationStatus

    /** 已配置密钥且未暂停：后台队列可正常运行。 */
    data object Active : ClassificationStatus

    /** 遇到 401/402/模型不可用等终止错误：暂停队列等待用户调整配置。 */
    data class Halted(val reason: HaltReason) : ClassificationStatus
}

data class ClassificationUiSnapshot(
    val status: ClassificationStatus = ClassificationStatus.Unconfigured,
    /** 当前会话因连续返回无效格式或缺少正文而暂搁的邮件 id，避免行上永久显示「分类中」。 */
    val parkedMailIds: Set<String> = emptySet(),
) {
    val showClassifyingEnabled: Boolean
        get() = status == ClassificationStatus.Active
}

/**
 * 事件驱动的后台邮件分类管道：
 * - 监听 [ClassificationStore.bodySaved] 零延迟唤醒，空闲时零轮询挂起。
 * - 支持动态并发（1～10，默认 4）与收件箱最新 N 封自动解析窗口上限；打开的信不受窗口限制可按需插队。
 * - 支持方案 A（积极收集待定标签，活跃+待定达量自动关闭）与方案 B（选中即暂停常规分类，直到自动或手动批量归纳建池完成后恢复）。
 * - 网络/超时/429/5xx 走指数退避；401/402/模型错误暂停并仅上报一次提示，配置代次防竞态。
 */
class MailClassificationPipeline(
    private val store: ClassificationStore,
    private val classifier: MailClassifier,
    private val configProvider: suspend () -> DeepSeekConfig?,
    private val configChanged: Flow<Unit>,
    private val io: CoroutineDispatcher,
    private val concurrencyProvider: () -> Int = { AI_CONCURRENCY_DEFAULT },
    private val autoClassifyLimitProvider: () -> Int = { 0 },
    private val collectionConfigProvider: () -> TagCollectionConfig = { TagCollectionConfig(enabled = false) },
    private val preferencesChanged: Flow<Unit> = emptyFlow(),
    private val runAutoBootstrap: (suspend () -> TagAiActionResult)? = null,
    private val onAfterCommit: suspend (TagCatalog) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val isAccountDropped: (String) -> Boolean = MailSyncGate::isDropped,
    private val baseBackoffMs: Long = BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val minWaitMs: Long = MIN_WAIT_MS,
    private val logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    private val stateLock = Mutex()
    private val priorityLock = Any()
    private val priorityQueue = ArrayDeque<String>()
    private val inFlight = HashMap<String, Job>()
    private val mailFailures = HashMap<String, MailFailure>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val uiState = MutableStateFlow(ClassificationUiSnapshot())
    val state: StateFlow<ClassificationUiSnapshot> = uiState.asStateFlow()

    private var scope: CoroutineScope? = null
    private var coordinatorJob: Job? = null
    private var bodySignalJob: Job? = null
    private var configSignalJob: Job? = null
    private var prefSignalJob: Job? = null
    private var onHalted: (HaltReason) -> Unit = {}

    private var hasApiKey = false
    private var configDirty = true
    private var configGeneration = 0L
    private var haltedReason: HaltReason? = null
    private var haltNotified = false
    private var consecutiveTransportFailures = 0
    private var globalHoldUntil = 0L
    private var autoBootstrapAttempted = false

    @Volatile
    private var paused = true

    @Volatile
    private var online = false

    @Volatile
    private var pendingTransientReset = false

    fun attach(scope: CoroutineScope) {
        val scopeChanged = this.scope !== scope
        this.scope = scope
        if (scopeChanged) {
            bodySignalJob?.cancel()
            bodySignalJob = null
            configSignalJob?.cancel()
            configSignalJob = null
            prefSignalJob?.cancel()
            prefSignalJob = null
        }
        if (bodySignalJob?.isActive != true) {
            bodySignalJob = scope.launch(io) {
                merge(store.bodySaved, store.headersInserted).collect {
                    if (!paused) wake.trySend(Unit)
                }
            }
        }
        if (configSignalJob?.isActive != true) {
            configSignalJob = scope.launch(io) {
                refreshConfig()
                configChanged.collect {
                    onConfigUpdated()
                }
            }
        }
        if (prefSignalJob?.isActive != true) {
            prefSignalJob = scope.launch(io) {
                preferencesChanged.collect {
                    onPreferencesUpdated()
                }
            }
        }
    }

    /** 回到前台时恢复分类调度，并清除此前的临时网络退避（不自动清除 401/402 等鉴权暂停）。 */
    fun resume(onHalted: (HaltReason) -> Unit) {
        this.onHalted = onHalted
        pendingTransientReset = true
        paused = false
        if (coordinatorJob?.isActive == true) {
            wake.trySend(Unit)
            return
        }
        val currentScope = scope ?: return
        if (bodySignalJob?.isActive != true ||
            configSignalJob?.isActive != true ||
            prefSignalJob?.isActive != true
        ) {
            attach(currentScope)
        }
        coordinatorJob = currentScope.launch(io) {
            try {
                coordinate()
            } finally {
                withContext(NonCancellable) {
                    cancelWorkers()
                }
            }
        }
    }

    fun setOnline(isOnline: Boolean) {
        if (online == isOnline) return
        online = isOnline
        if (isOnline) pendingTransientReset = true
        wake.trySend(Unit)
    }

    /** 将当前打开的邮件插到分类队首；即使超出自动解析上限窗口或正文尚未洗好，也能优先按需分类。 */
    fun prioritize(mailId: String) {
        if (mailId.isBlank()) return
        synchronized(priorityLock) {
            priorityQueue.remove(mailId)
            priorityQueue.addFirst(mailId)
            while (priorityQueue.size > MAX_PRIORITY_QUEUE) {
                priorityQueue.removeLast()
            }
        }
        wake.trySend(Unit)
    }

    fun pause() {
        paused = true
        wake.trySend(Unit)
    }

    fun stop() {
        paused = true
        coordinatorJob?.cancel()
        coordinatorJob = null
        synchronized(priorityLock) { priorityQueue.clear() }
        wake.trySend(Unit)
    }

    private suspend fun onConfigUpdated() {
        stateLock.withLock {
            configGeneration++
            configDirty = true
            haltedReason = null
            haltNotified = false
            consecutiveTransportFailures = 0
            globalHoldUntil = 0L
            autoBootstrapAttempted = false
            mailFailures.clear()
        }
        refreshConfig()
        wake.trySend(Unit)
    }

    private suspend fun onPreferencesUpdated() {
        stateLock.withLock {
            if (collectionConfigProvider().isBootstrapPaused) {
                autoBootstrapAttempted = false
            }
            publishSnapshotUnlocked()
        }
        wake.trySend(Unit)
    }

    private suspend fun refreshConfig() {
        val configured = try {
            val config = configProvider()
            config != null && config.apiKey.isNotBlank()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logWarn("config_read ${error.javaClass.simpleName}")
            false
        }
        stateLock.withLock {
            hasApiKey = configured
            configDirty = false
            if (!configured) {
                haltedReason = null
                haltNotified = false
            }
            publishSnapshotUnlocked()
        }
    }

    private suspend fun coordinate() {
        val workerScope = scope ?: return
        while (currentCoroutineContext().isActive) {
            val needConfig = stateLock.withLock { configDirty }
            if (needConfig) refreshConfig()

            val collection = collectionConfigProvider()
            val gate = stateLock.withLock {
                pruneFinishedWorkersUnlocked()
                publishSnapshotUnlocked()
                GateState(
                    runnable = !paused && online && hasApiKey && haltedReason == null,
                    bootstrapMode = collection.isBootstrapPaused,
                    needAutoBootstrap = collection.isBootstrapPaused && !autoBootstrapAttempted,
                    launchGen = configGeneration,
                )
            }
            if (!gate.runnable) {
                wake.receive()
                continue
            }

            if (gate.bootstrapMode) {
                // 方案 B：暂停常规分类与打标，尝试自动批量归纳一次（也可由用户在设置页手动触发）。
                val bootstrapper = runAutoBootstrap
                if (gate.needAutoBootstrap && bootstrapper != null) {
                    val outcome = try {
                        bootstrapper()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        logWarn("auto_bootstrap ${error.javaClass.simpleName}")
                        TagAiActionResult.Failed(reason = error.javaClass.simpleName)
                    }
                    when (outcome) {
                        is TagAiActionResult.Bootstrapped -> {
                            stateLock.withLock {
                                autoBootstrapAttempted = false
                                publishSnapshotUnlocked()
                            }
                            continue
                        }
                        TagAiActionResult.NothingToProcess -> {
                            // 尚无收件箱信头：挂起等 headersInserted 信号到来后再自动归纳。
                            wake.receive()
                            continue
                        }
                        is TagAiActionResult.Failed -> {
                            if (outcome.haltReason != null) {
                                handleHalted(outcome.haltReason, gate.launchGen)
                            } else {
                                stateLock.withLock { autoBootstrapAttempted = true }
                            }
                            wake.receive()
                            continue
                        }
                        is TagAiActionResult.Backfilled,
                        is TagAiActionResult.Retagged,
                        is TagAiActionResult.Organized,
                        -> Unit
                    }
                }
                wake.receive()
                continue
            }

            if (pendingTransientReset) {
                pendingTransientReset = false
                stateLock.withLock {
                    consecutiveTransportFailures = 0
                    globalHoldUntil = 0L
                    val iterator = mailFailures.entries.iterator()
                    var changed = false
                    while (iterator.hasNext()) {
                        if (!iterator.next().value.parked) {
                            iterator.remove()
                            changed = true
                        }
                    }
                    if (changed) publishSnapshotUnlocked()
                }
            }

            val concurrency = concurrencyProvider().coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)
            val now = nowMillis()
            val slot = stateLock.withLock {
                pruneFinishedWorkersUnlocked()
                SlotCheck(
                    available = (concurrency - inFlight.size).coerceAtLeast(0),
                    activeCount = inFlight.size,
                    globalHoldMs = (globalHoldUntil - now).coerceAtLeast(0L),
                )
            }
            if (slot.available <= 0) {
                wake.receive()
                continue
            }
            if (slot.globalHoldMs > 0L) {
                withTimeoutOrNull(slot.globalHoldMs.coerceAtLeast(minWaitMs)) { wake.receive() }
                continue
            }

            val selection = pickCandidates(slot.available, now)
            if (selection.toLaunch.isNotEmpty()) {
                var launched = 0
                stateLock.withLock {
                    pruneFinishedWorkersUnlocked()
                    val launchGen = configGeneration
                    val currentLimit = concurrencyProvider().coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)
                    for (mail in selection.toLaunch) {
                        if (inFlight.size >= currentLimit) break
                        if (mail.id in inFlight) continue
                        if (paused || !online || !hasApiKey || haltedReason != null) break
                        if (collectionConfigProvider().isBootstrapPaused) break
                        inFlight[mail.id] = workerScope.launch(io) {
                            runWorker(mail, launchGen)
                        }
                        launched++
                    }
                }
                if (launched > 0) continue
            }

            val activeNow = stateLock.withLock {
                pruneFinishedWorkersUnlocked()
                inFlight.size
            }
            if (activeNow > 0) {
                wake.receive()
                continue
            }
            val retryDelay = selection.earliestRetryDelayMs
            if (retryDelay != null) {
                withTimeoutOrNull(retryDelay.coerceAtLeast(minWaitMs)) { wake.receive() }
            } else {
                wake.receive()
            }
        }
    }

    private suspend fun pickCandidates(limit: Int, now: Long): CandidateSelection {
        val chosen = ArrayList<ClassifiableMail>(limit)
        val chosenIds = HashSet<String>(limit * 2)

        val prioritySnapshot = synchronized(priorityLock) { priorityQueue.toList() }
        for (priorityId in prioritySnapshot) {
            if (chosen.size >= limit) break
            val alreadyRunning = stateLock.withLock { priorityId in inFlight }
            if (alreadyRunning) continue
            val mail = store.findClassifiableMail(priorityId)
            if (mail == null || isAccountDropped(mail.accountId)) {
                synchronized(priorityLock) { priorityQueue.remove(priorityId) }
                continue
            }
            if (!mail.bodyReady) continue
            synchronized(priorityLock) { priorityQueue.remove(priorityId) }
            stateLock.withLock {
                val removed = mailFailures.remove(priorityId)
                if (removed?.parked == true) publishSnapshotUnlocked()
            }
            if (chosenIds.add(mail.id)) {
                chosen.add(mail)
            }
        }

        if (chosen.size >= limit) {
            return CandidateSelection(toLaunch = chosen, earliestRetryDelayMs = null)
        }

        val windowLimit = autoClassifyLimitProvider().coerceAtLeast(0)
        val candidates = store.unclassifiedInboxMails(limit = SCAN_LIMIT, windowLimit = windowLimit)
        var earliestRetryAt = Long.MAX_VALUE
        stateLock.withLock {
            for (mail in candidates) {
                if (mail.id in chosenIds || mail.id in inFlight) continue
                if (isAccountDropped(mail.accountId)) continue
                val failure = mailFailures[mail.id]
                if (failure != null) {
                    if (failure.parked) continue
                    if (failure.nextAt > now) {
                        if (failure.nextAt < earliestRetryAt) earliestRetryAt = failure.nextAt
                        continue
                    }
                }
                if (chosen.size < limit && chosenIds.add(mail.id)) {
                    chosen.add(mail)
                }
            }
        }

        val retryDelay = if (earliestRetryAt == Long.MAX_VALUE) {
            null
        } else {
            (earliestRetryAt - now).coerceAtLeast(minWaitMs)
        }
        return CandidateSelection(toLaunch = chosen, earliestRetryDelayMs = retryDelay)
    }

    private suspend fun runWorker(mail: ClassifiableMail, launchGen: Long) {
        try {
            val fresh = store.findClassifiableMail(mail.id) ?: return
            if (!fresh.bodyReady || isAccountDropped(fresh.accountId)) return
            val markdown = store.readMarkdown(fresh.id)
            if (markdown == null) {
                logWarn("missing_md id=${fresh.id}")
                recordFailure(fresh.id, RetryableKind.InvalidOutput, retryAfterMs = null, launchGen = launchGen)
                return
            }
            val catalog = store.currentTagCatalog()
            val input = ClassificationInput(
                fromName = fresh.fromName,
                fromAddress = fresh.fromAddress,
                toCsv = fresh.toCsv,
                ccCsv = fresh.ccCsv,
                subject = fresh.subject,
                timeMillis = fresh.timeMillis,
                markdown = markdown,
                catalog = catalog,
                aggressiveTagging = collectionConfigProvider().isAggressiveActive,
            )
            when (val result = classifier.classify(input)) {
                is ClassificationResult.Ok -> {
                    val committed = store.commitModelClassification(
                        id = fresh.id,
                        type = result.type,
                        tags = result.tags,
                        nowMillis = nowMillis(),
                    )
                    if (committed) {
                        onAfterCommit(store.currentTagCatalog())
                    }
                    stateLock.withLock {
                        val removed = mailFailures.remove(fresh.id)
                        consecutiveTransportFailures = 0
                        globalHoldUntil = 0L
                        if (removed?.parked == true) publishSnapshotUnlocked()
                    }
                }
                is ClassificationResult.Halted -> handleHalted(result.reason, launchGen)
                is ClassificationResult.Retryable -> {
                    logWarn("retry id=${fresh.id} kind=${result.kind} reason=${result.reason}")
                    recordFailure(fresh.id, result.kind, result.retryAfterMs, launchGen)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logWarn("worker id=${mail.id} ${error.javaClass.simpleName}")
            recordFailure(mail.id, RetryableKind.TransportOrServer, retryAfterMs = null, launchGen = launchGen)
        } finally {
            withContext(NonCancellable) {
                stateLock.withLock {
                    if (inFlight[mail.id] === currentCoroutineContext()[Job]) {
                        inFlight.remove(mail.id)
                    }
                }
                wake.trySend(Unit)
            }
        }
    }

    private suspend fun handleHalted(reason: HaltReason, launchGen: Long) {
        if (reason == HaltReason.MissingApiKey) {
            stateLock.withLock {
                if (launchGen != configGeneration) return@withLock
                hasApiKey = false
                haltedReason = null
                haltNotified = false
                publishSnapshotUnlocked()
            }
            return
        }
        val shouldNotify = stateLock.withLock {
            if (launchGen != configGeneration) return@withLock false
            haltedReason = reason
            val first = !haltNotified
            haltNotified = true
            publishSnapshotUnlocked()
            first
        }
        if (shouldNotify) {
            onHalted(reason)
        }
    }

    private suspend fun recordFailure(
        mailId: String,
        kind: RetryableKind,
        retryAfterMs: Long?,
        launchGen: Long,
    ) {
        val now = nowMillis()
        stateLock.withLock {
            if (launchGen != configGeneration) return@withLock
            when (kind) {
                RetryableKind.TransportOrServer -> {
                    consecutiveTransportFailures++
                    val backoff = maxOf(
                        backoffDelayMs(consecutiveTransportFailures),
                        retryAfterMs ?: 0L,
                    ).coerceAtMost(maxBackoffMs)
                    val until = now + backoff
                    globalHoldUntil = maxOf(globalHoldUntil, until)
                    val existingCount = mailFailures[mailId]?.count ?: 0
                    mailFailures[mailId] = MailFailure(
                        count = existingCount,
                        nextAt = until,
                        parked = false,
                    )
                }
                RetryableKind.InvalidOutput -> {
                    val nextCount = (mailFailures[mailId]?.count ?: 0) + 1
                    val parked = nextCount >= MAX_INVALID_OUTPUT_ATTEMPTS
                    val delay = backoffDelayMs(nextCount)
                    mailFailures[mailId] = MailFailure(
                        count = nextCount,
                        nextAt = if (parked) Long.MAX_VALUE else now + delay,
                        parked = parked,
                    )
                    if (parked) publishSnapshotUnlocked()
                }
            }
        }
    }

    private fun backoffDelayMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 6)
        return (baseBackoffMs shl shift).coerceAtMost(maxBackoffMs)
    }

    private fun publishSnapshotUnlocked() {
        val status = when {
            !hasApiKey -> ClassificationStatus.Unconfigured
            haltedReason != null -> ClassificationStatus.Halted(haltedReason!!)
            collectionConfigProvider().isBootstrapPaused -> ClassificationStatus.PausedForBootstrap
            else -> ClassificationStatus.Active
        }
        val parked = if (mailFailures.isEmpty()) {
            emptySet()
        } else {
            val set = HashSet<String>()
            for ((id, failure) in mailFailures) {
                if (failure.parked) set.add(id)
            }
            set
        }
        val next = ClassificationUiSnapshot(status = status, parkedMailIds = parked)
        if (uiState.value != next) {
            uiState.value = next
        }
    }

    private fun pruneFinishedWorkersUnlocked() {
        val iterator = inFlight.entries.iterator()
        while (iterator.hasNext()) {
            if (!iterator.next().value.isActive) iterator.remove()
        }
    }

    private suspend fun cancelWorkers() {
        val running = stateLock.withLock {
            val list = inFlight.values.toList()
            inFlight.clear()
            list
        }
        for (job in running) job.cancel()
    }

    private data class GateState(
        val runnable: Boolean,
        val bootstrapMode: Boolean,
        val needAutoBootstrap: Boolean,
        val launchGen: Long,
    )

    private data class SlotCheck(
        val available: Int,
        val activeCount: Int,
        val globalHoldMs: Long,
    )

    private data class CandidateSelection(
        val toLaunch: List<ClassifiableMail>,
        val earliestRetryDelayMs: Long?,
    )

    private data class MailFailure(
        val count: Int,
        val nextAt: Long,
        val parked: Boolean,
    )

    companion object {
        private const val TAG = "AinsmailClassify"
        private const val SCAN_LIMIT = 40
        private const val MAX_PRIORITY_QUEUE = 8
        private const val MAX_INVALID_OUTPUT_ATTEMPTS = 3
        private const val BASE_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 5L * 60L * 1_000L
        private const val MIN_WAIT_MS = 500L
    }
}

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

/** 默认装配的分类管道工厂，统一联动 [SecretStore]、[AiPreferences] 与 [TagPoolAiService]。 */
fun createMailClassificationPipeline(
    store: MailLocalStore,
    secrets: SecretStore,
    aiPrefs: AiPreferences,
    classifier: MailClassifier,
    tagAiService: TagPoolAiService,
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
        aiPrefs.concurrency.asUnitSignal(),
        aiPrefs.autoClassifyLimit.asUnitSignal(),
        aiPrefs.tagCollection.asUnitSignal(),
    ),
    runAutoBootstrap = { tagAiService.bootstrapPendingTags(emitEvent = true) },
    onAfterCommit = { catalog -> aiPrefs.maybeAutoCloseModeA(catalog) },
)

private fun <T> Flow<T>.asUnitSignal(): Flow<Unit> = kotlinx.coroutines.flow.flow {
    var first = true
    collect {
        if (first) {
            first = false
        } else {
            emit(Unit)
        }
    }
}
