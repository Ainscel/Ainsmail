package com.ainscel.ainsmail.data.classify

import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagCollectionConfig
import com.ainscel.ainsmail.model.TagCollectionScheme
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailClassificationPipelineTest {
    @Test
    fun wakesOnBodySavedAndClassifiesOnceIdempotently() = runBlocking {
        val store = FakeClassificationStore()
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val calls = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        calls.add(input.subject)
                        return ClassificationResult.Ok(MailType.Notice, listOf("账单"))
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            awaitCondition { pipeline.state.value.status == ClassificationStatus.Active }
            assertEquals(0, calls.size)

            // 模拟正文洗涤完成落盘发出 bodySaved 事件，应零延迟唤醒分类。
            store.putMail(mail("m1", subject = "月度账单", bodyReady = true), markdown = "金额 50 元")
            store.emitBodySaved()

            awaitCondition { store.committed["m1"] != null }
            assertEquals(MailType.Notice to listOf("账单"), store.committed["m1"])
            delay(40)
            assertEquals(listOf("月度账单"), calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unconfiguredKeySkipsRequestsAndResumesImmediatelyWhenSaved() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m1", subject = "测试信", bodyReady = true), markdown = "正文")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val currentConfig = AtomicReference<DeepSeekConfig?>(null)
        val calls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        calls.incrementAndGet()
                        return ClassificationResult.Ok(MailType.Important, listOf("AI"))
                    }
                },
                configProvider = { currentConfig.get() },
                configChanged = configChanged,
                io = Dispatchers.Default,
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            delay(50)
            assertEquals(ClassificationStatus.Unconfigured, pipeline.state.value.status)
            assertFalse(pipeline.state.value.showClassifyingEnabled)
            assertEquals(0, calls.get())

            // 用户在设置页填写密钥并保存。
            currentConfig.set(DeepSeekConfig("sk-live", "deepseek-flash"))
            configChanged.tryEmit(Unit)

            awaitCondition { store.committed["m1"] != null }
            assertEquals(ClassificationStatus.Active, pipeline.state.value.status)
            assertTrue(pipeline.state.value.showClassifyingEnabled)
            assertEquals(1, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun prioritizesOpenedMailAheadOfNewerUnclassifiedMails() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m-new", subject = "最新信", timeMillis = 200L, bodyReady = true), markdown = "最新")
        store.putMail(mail("m-old", subject = "被点开的旧信", timeMillis = 100L, bodyReady = true), markdown = "旧信")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val order = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        order.add(input.subject)
                        return ClassificationResult.Ok(MailType.Important, emptyList())
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                concurrencyProvider = { 1 },
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.prioritize("m-old")
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            awaitCondition { store.committed.size == 2 }
            assertEquals(listOf("被点开的旧信", "最新信"), order)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun haltsOnceOnAuthErrorAndResumesOnlyAfterConfigChange() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m1", subject = "一", bodyReady = true), markdown = "正文1")
        store.putMail(mail("m2", subject = "二", bodyReady = true), markdown = "正文2")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val haltedReasons = CopyOnWriteArrayList<HaltReason>()
        val calls = AtomicInteger(0)
        val shouldFailAuth = AtomicBoolean(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        calls.incrementAndGet()
                        return if (shouldFailAuth.get()) {
                            ClassificationResult.Halted(HaltReason.AuthInvalid)
                        } else {
                            ClassificationResult.Ok(MailType.Promo, listOf("活动"))
                        }
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume { haltedReasons.add(it) }

            awaitCondition { pipeline.state.value.status == ClassificationStatus.Halted(HaltReason.AuthInvalid) }
            delay(50)
            val callsWhenHalted = calls.get()
            assertEquals(listOf(HaltReason.AuthInvalid), haltedReasons)
            assertFalse(pipeline.state.value.showClassifyingEnabled)
            assertTrue(callsWhenHalted in 1..2)

            // 前后台切换不重复空转，也不重复弹提示。
            pipeline.pause()
            pipeline.resume { haltedReasons.add(it) }
            delay(50)
            assertEquals(callsWhenHalted, calls.get())
            assertEquals(1, haltedReasons.size)

            // 修改密钥后解除暂停并分类两封信。
            shouldFailAuth.set(false)
            configChanged.tryEmit(Unit)
            awaitCondition { store.committed.size == 2 }
            assertEquals(ClassificationStatus.Active, pipeline.state.value.status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retriesTransientTransportErrorAndParksPersistentInvalidOutput() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m-bad", subject = "坏输出", timeMillis = 200L, bodyReady = true), markdown = "a")
        store.putMail(mail("m-ok", subject = "好输出", timeMillis = 100L, bodyReady = true), markdown = "b")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val okAttempts = AtomicInteger(0)
        val badAttempts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        return if (input.subject == "坏输出") {
                            badAttempts.incrementAndGet()
                            ClassificationResult.Retryable(RetryableKind.InvalidOutput, "invalid_json")
                        } else {
                            if (okAttempts.incrementAndGet() == 1) {
                                ClassificationResult.Retryable(RetryableKind.TransportOrServer, "http_503")
                            } else {
                                ClassificationResult.Ok(MailType.Important, listOf("公司"))
                            }
                        }
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                baseBackoffMs = 15L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            awaitCondition {
                store.committed["m-ok"] != null && "m-bad" in pipeline.state.value.parkedMailIds
            }
            assertEquals(MailType.Important to listOf("公司"), store.committed["m-ok"])
            assertEquals(3, badAttempts.get())
            assertTrue(okAttempts.get() >= 2)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleAuthErrorFromPreviousConfigGenerationDoesNotHaltNewConfig() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m1", subject = "竞态信", bodyReady = true), markdown = "内容")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val firstCallStarted = CompletableDeferred<Unit>()
        val releaseFirstCall = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val haltedReasons = CopyOnWriteArrayList<HaltReason>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        return if (calls.incrementAndGet() == 1) {
                            firstCallStarted.complete(Unit)
                            releaseFirstCall.await()
                            ClassificationResult.Halted(HaltReason.AuthInvalid)
                        } else {
                            ClassificationResult.Ok(MailType.Important, emptyList())
                        }
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume { haltedReasons.add(it) }

            withTimeout(2_000L) { firstCallStarted.await() }
            // 在旧密钥的 401 回来之前，用户已经保存了新密钥。
            configChanged.tryEmit(Unit)
            delay(30)
            releaseFirstCall.complete(Unit)

            awaitCondition { store.committed["m1"] != null }
            assertEquals(ClassificationStatus.Active, pipeline.state.value.status)
            assertTrue(haltedReasons.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun respectsMaxConcurrencyAndRetainsPriorityUntilBodySaved() = runBlocking {
        val store = FakeClassificationStore()
        // m-opened 尚未洗好正文，m-1、m-2 已就绪。
        store.putMail(mail("m-opened", subject = "刚点开的信", timeMillis = 50L, bodyReady = false), markdown = null)
        store.putMail(mail("m-1", subject = "信1", timeMillis = 300L, bodyReady = true), markdown = "1")
        store.putMail(mail("m-2", subject = "信2", timeMillis = 200L, bodyReady = true), markdown = "2")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val currentConcurrency = AtomicInteger(0)
        val peakConcurrency = AtomicInteger(0)
        val order = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        val active = currentConcurrency.incrementAndGet()
                        peakConcurrency.accumulateAndGet(active, ::maxOf)
                        try {
                            order.add(input.subject)
                            if (input.subject == "信1") {
                                firstStarted.complete(Unit)
                                releaseFirst.await()
                            }
                            return ClassificationResult.Ok(MailType.Important, emptyList())
                        } finally {
                            currentConcurrency.decrementAndGet()
                        }
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                concurrencyProvider = { 1 },
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.prioritize("m-opened")
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            withTimeout(2_000L) { firstStarted.await() }
            // 在信1处理期间，刚点开的信洗好落盘；下一个应优先分类「刚点开的信」而非「信2」。
            store.putMail(mail("m-opened", subject = "刚点开的信", timeMillis = 50L, bodyReady = true), markdown = "刚洗好")
            store.emitBodySaved()
            releaseFirst.complete(Unit)

            awaitCondition { store.committed.size == 3 }
            assertEquals(1, peakConcurrency.get())
            assertEquals(listOf("信1", "刚点开的信", "信2"), order)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun respectsAutoClassifyWindowLimitAndAllowsPriorityOverride() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m1", subject = "最新1", timeMillis = 300L, bodyReady = true), markdown = "1")
        store.putMail(mail("m2", subject = "最新2", timeMillis = 200L, bodyReady = true), markdown = "2")
        store.putMail(mail("m3", subject = "超窗旧信3", timeMillis = 100L, bodyReady = true), markdown = "3")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult =
                        ClassificationResult.Ok(MailType.Important, listOf("测试"))
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                concurrencyProvider = { 2 },
                autoClassifyLimitProvider = { 2 },
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            awaitCondition { store.committed.size == 2 }
            delay(60)
            // 超窗旧信 m3 不被自动分类。
            assertTrue(store.committed.containsKey("m1"))
            assertTrue(store.committed.containsKey("m2"))
            assertFalse(store.committed.containsKey("m3"))

            // 用户点开 m3 触发插队后，按需分类生效。
            pipeline.prioritize("m3")
            awaitCondition { store.committed.containsKey("m3") }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun modeBPausesRegularClassificationUntilBootstrapCompletes() = runBlocking {
        val store = FakeClassificationStore()
        store.putMail(mail("m1", subject = "信1", timeMillis = 100L, bodyReady = true), markdown = "1")
        val configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val prefsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val mode = AtomicReference(
            TagCollectionConfig(enabled = true, scheme = TagCollectionScheme.BatchBootstrap),
        )
        val bootstrapStarted = CompletableDeferred<Unit>()
        val allowBootstrapFinish = CompletableDeferred<Unit>()
        val classifyCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = MailClassificationPipeline(
                store = store,
                classifier = object : MailClassifier {
                    override suspend fun classify(input: ClassificationInput): ClassificationResult {
                        classifyCalls.incrementAndGet()
                        return ClassificationResult.Ok(MailType.Important, listOf("新词"))
                    }
                },
                configProvider = { DeepSeekConfig("sk-test", "deepseek-flash") },
                configChanged = configChanged,
                io = Dispatchers.Default,
                collectionConfigProvider = { mode.get() },
                preferencesChanged = prefsChanged,
                runAutoBootstrap = {
                    bootstrapStarted.complete(Unit)
                    allowBootstrapFinish.await()
                    // 仅关闭独立开关，保留方案 B 选中态。
                    mode.set(TagCollectionConfig(enabled = false, scheme = TagCollectionScheme.BatchBootstrap))
                    prefsChanged.tryEmit(Unit)
                    TagAiActionResult.Bootstrapped(listOf("新词"))
                },
                baseBackoffMs = 20L,
                minWaitMs = 10L,
                isAccountDropped = { false },
                logWarn = {},
            )
            pipeline.attach(scope)
            pipeline.setOnline(true)
            pipeline.resume {}

            withTimeout(2_000L) { bootstrapStarted.await() }
            // 方案 B 归纳完成前，状态为暂停且常规分类不得执行。
            assertEquals(ClassificationStatus.PausedForBootstrap, pipeline.state.value.status)
            assertFalse(pipeline.state.value.showClassifyingEnabled)
            assertEquals(0, classifyCalls.get())

            // 归纳完成后自动切回常规分类并处理 m1。
            allowBootstrapFinish.complete(Unit)
            awaitCondition { store.committed.containsKey("m1") }
            assertEquals(ClassificationStatus.Active, pipeline.state.value.status)
            assertEquals(1, classifyCalls.get())
        } finally {
            scope.cancel()
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(10)
            }
        }
    }

    private fun mail(
        id: String,
        subject: String,
        timeMillis: Long = 100L,
        bodyReady: Boolean = true,
    ): ClassifiableMail = ClassifiableMail(
        id = id,
        accountId = "acc-1",
        fromName = "发件人",
        fromAddress = "sender@example.com",
        toCsv = "me@example.com",
        ccCsv = "",
        subject = subject,
        timeMillis = timeMillis,
        bodyReady = bodyReady,
    )

    private class FakeClassificationStore : ClassificationStore {
        private val savedFlow = MutableSharedFlow<Unit>(
            extraBufferCapacity = 4,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        private val mails = ConcurrentHashMap<String, ClassifiableMail>()
        private val markdowns = ConcurrentHashMap<String, String>()
        val committed = ConcurrentHashMap<String, Pair<MailType, List<String>>>()

        override val bodySaved: Flow<Unit> = savedFlow

        fun putMail(mail: ClassifiableMail, markdown: String?) {
            mails[mail.id] = mail
            if (markdown != null) markdowns[mail.id] = markdown
        }

        fun emitBodySaved() {
            savedFlow.tryEmit(Unit)
        }

        override suspend fun unclassifiedInboxMails(limit: Int, windowLimit: Int): List<ClassifiableMail> {
            val sortedAll = mails.values.sortedByDescending { it.timeMillis }
            val windowed = if (windowLimit > 0) sortedAll.take(windowLimit) else sortedAll
            return windowed
                .filter { it.bodyReady && !committed.containsKey(it.id) }
                .take(limit)
        }

        override suspend fun findClassifiableMail(id: String): ClassifiableMail? =
            mails[id]?.takeIf { !committed.containsKey(it.id) }

        override suspend fun readMarkdown(id: String): String? = markdowns[id]

        override suspend fun currentTagCatalog(): TagCatalog = TagCatalog(emptyList())

        override suspend fun commitModelClassification(
            id: String,
            type: MailType,
            tags: List<String>,
            nowMillis: Long,
        ): Boolean {
            if (committed.containsKey(id)) return false
            committed[id] = type to tags
            return true
        }
    }
}
