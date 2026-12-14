package com.ainscel.ainsmail.ui.detail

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
import com.ainscel.ainsmail.model.Mail
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 阅读器与数据/邮箱层之间的窄接口，由组合根注入，保持单向低耦合。 */
class ReaderBodyPort(
    val prioritize: suspend (String) -> BodyAttempt,
    val readMarkdown: suspend (String) -> String?,
    val readHtml: suspend (String) -> StoredHtml?,
    val reloadImages: suspend (String) -> BodyAttempt,
    val invalidateBody: suspend (String) -> Unit,
    val findMail: (String) -> Mail?,
    val reauthAccountIds: () -> Set<String>,
    val autoLoadImages: () -> Boolean = { false },
    val prioritizeClassification: (String) -> Unit = {},
)

/**
 * 独立的邮件阅读协调器：负责正文拉取、Markdown/HTML 交接、图片重载与单 WebView 调度。
 * 与 [com.ainscel.ainsmail.ui.mailbox.MailboxViewModel] 解耦，避免列表与阅读状态互相膨胀。
 */
class MailReaderViewModel(
    private val port: ReaderBodyPort,
    initialWebCreated: Boolean,
) : ViewModel() {
    private val policy = ReaderWebPolicy(initialWebCreated)

    private var openJob: Job? = null
    private var imagesJob: Job? = null
    private var openedId: String? = null
    private var isSample: Boolean = false
    private var bodyPhase: BodyPhase = BodyPhase.Waiting
    private var markdownText: String? = null
    private var cachedHtml: StoredHtml? = null
    private var imagesBusy: Boolean = false
    private var lastShownToken: Long = 0L
    private var lastHandoffMarkdown: String? = null
    private var lastLoadedWidthPx: Int = 0
    private var lastLoadedHeaderHeightPx: Int = 0

    var uiState by mutableStateOf(ReaderUiState(webCreated = initialWebCreated))
        private set

    /** 递增此计数以唤醒空闲调度协程。 */
    var idleTick by mutableIntStateOf(0)
        private set

    fun openMail(id: String, sample: Boolean, sampleBody: String?) {
        if (openedId == id && isSample == sample) {
            if (!sample && openJob?.isActive != true &&
                (bodyPhase == BodyPhase.Waiting || bodyPhase == BodyPhase.LoadingLocal)
            ) {
                openJob = viewModelScope.launch { loadOpenedBody(id) }
            }
            return
        }
        openJob?.cancel()
        imagesJob?.cancel()
        openedId = id
        isSample = sample
        imagesBusy = false
        cachedHtml = null
        lastHandoffMarkdown = null
        lastShownToken = 0L
        lastLoadedHeaderHeightPx = 0
        policy.onOpen(id, sample)
        if (sample) {
            bodyPhase = BodyPhase.Ready
            markdownText = sampleBody.orEmpty()
            publish()
            return
        }
        // 正文已落盘且 WebView 已就绪时直接进入纯底色加载态，避免闪一下「正在整理这封邮件」。
        val mail = port.findMail(id)
        if (mail?.type == null) {
            port.prioritizeClassification(id)
        }
        val readyOnDisk = mail?.bodyReady == true
        bodyPhase = if (policy.webCreated && readyOnDisk) BodyPhase.LoadingLocal else BodyPhase.Waiting
        markdownText = null
        publish()
        openJob = viewModelScope.launch { loadOpenedBody(id) }
    }

    /** 离开详情页或宽屏关闭当前邮件。取消读取并重置打开状态，不销毁 WebView。 */
    fun closeMail() {
        openJob?.cancel()
        openJob = null
        imagesJob?.cancel()
        imagesJob = null
        openedId = null
        isSample = false
        bodyPhase = BodyPhase.Waiting
        markdownText = null
        cachedHtml = null
        imagesBusy = false
        lastHandoffMarkdown = null
        lastShownToken = 0L
        lastLoadedHeaderHeightPx = 0
        policy.onClose()
        publish()
    }

    /** 设置里清除了本地邮件缓存。当前正打开的真信退回等待态并重新获取。 */
    fun onCacheCleared() {
        cachedHtml = null
        markdownText = null
        imagesBusy = false
        lastHandoffMarkdown = null
        lastShownToken = 0L
        lastLoadedHeaderHeightPx = 0
        policy.onCacheCleared()
        val id = openedId
        if (id == null || isSample) {
            publish()
            return
        }
        bodyPhase = BodyPhase.Waiting
        publish()
        openJob?.cancel()
        imagesJob?.cancel()
        openJob = viewModelScope.launch { loadOpenedBody(id) }
    }

    fun requestOriginalLayout() {
        val html = cachedHtml
        if (isSample || bodyPhase != BodyPhase.Ready || html == null || html.html.isBlank()) {
            publish(hint = ReaderHint(ReaderHintKind.OriginalFailed, System.nanoTime()))
            return
        }
        when (policy.requestOriginal()) {
            ReaderWebPolicy.OriginalAction.AlreadyShown -> publish()
            ReaderWebPolicy.OriginalAction.Ignored -> Unit
            ReaderWebPolicy.OriginalAction.Failed -> {
                publish(hint = ReaderHint(ReaderHintKind.OriginalFailed, System.nanoTime()))
            }
            ReaderWebPolicy.OriginalAction.Queued -> {
                publish()
                idleTick++
            }
        }
    }

    fun requestLoadImages() {
        startLoadImages(silentFailure = false)
    }

    private fun startLoadImages(silentFailure: Boolean) {
        val id = openedId ?: return
        val html = cachedHtml ?: return
        if (isSample || imagesBusy || !html.hasBlockedImages || html.allowsImages) return
        imagesBusy = true
        publish()
        imagesJob?.cancel()
        imagesJob = viewModelScope.launch {
            val attempt = try {
                port.reloadImages(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "images id=$id ${error.javaClass.simpleName}")
                BodyAttempt.Failed
            }
            if (openedId != id) return@launch
            imagesBusy = false
            if (attempt != BodyAttempt.Saved) {
                publish(
                    hint = if (silentFailure) uiState.hint else ReaderHint(ReaderHintKind.ImagesFailed, System.nanoTime()),
                )
                return@launch
            }
            val refreshed = readHtmlSafe(id)
            if (openedId != id) return@launch
            if (refreshed == null) {
                publish(
                    hint = if (silentFailure) uiState.hint else ReaderHint(ReaderHintKind.ImagesFailed, System.nanoTime()),
                )
                return@launch
            }
            cachedHtml = refreshed
            policy.onHtmlAvailable(id, allowsImages = refreshed.allowsImages)
            publish()
            idleTick++
        }
    }

    /** 宽屏分栏拖动停稳后，如栏宽相对上次加载有明显变化，用内存 HTML 重适配缩放。 */
    fun onSettledWidthChanged(widthPx: Int) {
        val id = openedId ?: return
        if (widthPx <= 0 || isSample) return
        if (!policy.isShowingHtml(id) && !policy.hasActiveLoad(id)) return
        if (lastLoadedWidthPx <= 0 || abs(widthPx - lastLoadedWidthPx) <= WIDTH_RELOAD_SLOP_PX) return
        lastLoadedWidthPx = widthPx
        policy.onSettledWidthChanged(id)
        idleTick++
    }

    /** 标题高度在停稳后发生明显变化（如分栏改宽导致主题换行数变化），同步重适配顶部占位。 */
    fun onSettledHeaderHeightChanged(mailId: String, heightPx: Int) {
        if (openedId != mailId || heightPx <= 0 || isSample) return
        if (!policy.isShowingHtml(mailId) && !policy.hasActiveLoad(mailId)) return
        if (lastLoadedHeaderHeightPx <= 0 || abs(heightPx - lastLoadedHeaderHeightPx) <= WIDTH_RELOAD_SLOP_PX) return
        lastLoadedHeaderHeightPx = heightPx
        policy.onSettledWidthChanged(mailId)
        idleTick++
    }

    fun cancelPendingWebLoad(token: Long) {
        policy.onLoadCancelled(token)
    }

    fun onInteractionBusy() {
        policy.onInteractionBusy()
    }

    fun hasImmediateWebWork(): Boolean = policy.hasPendingImmediateLoad()

    internal fun nextIdleWork(): ReaderWebPolicy.IdleWork? = policy.nextWork()

    fun cachedHtmlFor(mailId: String): StoredHtml? = if (openedId == mailId) cachedHtml else null

    fun onWebCreated(ok: Boolean) {
        val notifyOriginal = policy.onCreateResult(ok)
        publish(
            hint = if (notifyOriginal) ReaderHint(ReaderHintKind.OriginalFailed, System.nanoTime()) else uiState.hint,
        )
        if (ok) idleTick++
    }

    fun onWebFirstFrame(token: Long, ok: Boolean, loadedWidthPx: Int, loadedHeaderHeightPx: Int = 0) {
        when (val outcome = policy.onLoadFinished(token, ok)) {
            is ReaderWebPolicy.LoadOutcome.Shown -> {
                if (loadedWidthPx > 0) lastLoadedWidthPx = loadedWidthPx
                if (loadedHeaderHeightPx > 0) lastLoadedHeaderHeightPx = loadedHeaderHeightPx
                // 仅当当前界面真的在展示 Markdown 时才做淡出交接；从 LoadingHtml 或同封刷新直接切入。
                val wasMarkdown = uiState.body is ReaderBodyState.Markdown
                lastHandoffMarkdown = if (wasMarkdown) markdownText else null
                lastShownToken = outcome.token
                publish()
                if (policy.hasPendingImmediateLoad()) idleTick++
            }
            ReaderWebPolicy.LoadOutcome.OriginalFailed -> {
                publish(hint = ReaderHint(ReaderHintKind.OriginalFailed, System.nanoTime()))
            }
            ReaderWebPolicy.LoadOutcome.Failed -> publish()
            ReaderWebPolicy.LoadOutcome.Ignored -> Unit
        }
    }

    fun onWebReleased() {
        policy.onReleased()
        lastLoadedWidthPx = 0
        lastLoadedHeaderHeightPx = 0
        lastHandoffMarkdown = null
        lastShownToken = 0L
        publish()
        idleTick++
    }

    fun consumeHint() {
        if (uiState.hint != null) uiState = uiState.copy(hint = null)
    }

    private suspend fun loadOpenedBody(id: String) {
        var forceWash = false
        var readMisses = 0
        while (currentCoroutineContext().isActive && openedId == id) {
            val mail = port.findMail(id) ?: return
            if (!mail.bodyReady || forceWash) {
                when (port.prioritize(id)) {
                    BodyAttempt.Saved -> forceWash = false
                    BodyAttempt.Failed -> {
                        if (openedId != id) return
                        bodyPhase = BodyPhase.Failed
                        publish()
                        delay(BODY_RETRY_MS)
                        continue
                    }
                    BodyAttempt.NeedsReauth -> {
                        if (openedId != id) return
                        bodyPhase = BodyPhase.Failed
                        publish()
                        waitUntilLoginFresh(mail.accountId)
                        if (openedId != id) return
                        bodyPhase = BodyPhase.Waiting
                        publish()
                        continue
                    }
                }
            }
            if (openedId != id) return
            val text = readMarkdownSafe(id)
            val html = readHtmlSafe(id)
            if (openedId != id) return
            if (text != null) {
                bodyPhase = BodyPhase.Ready
                markdownText = text
                cachedHtml = html
                if (html != null && html.html.isNotBlank()) {
                    policy.onHtmlAvailable(id, allowsImages = html.allowsImages)
                }
                publish()
                if (html != null && html.html.isNotBlank()) idleTick++
                // 先零等待展示已缓存正文，若开启了「自动加载图片」再异步补洗本封外链图。
                if (port.autoLoadImages() && html != null && html.hasBlockedImages && !html.allowsImages) {
                    startLoadImages(silentFailure = true)
                }
                return
            }
            readMisses++
            bodyPhase = BodyPhase.Failed
            publish()
            forceWash = true
            val cleared = try {
                port.invalidateBody(id)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "invalidate id=$id ${error.javaClass.simpleName}")
                false
            }
            if (!cleared || readMisses >= BODY_READ_MISS_LIMIT) delay(BODY_RETRY_MS)
        }
    }

    private suspend fun readMarkdownSafe(id: String): String? = try {
        port.readMarkdown(id)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "read_md id=$id ${error.javaClass.simpleName}")
        null
    }

    private suspend fun readHtmlSafe(id: String): StoredHtml? = try {
        port.readHtml(id)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "read_html id=$id ${error.javaClass.simpleName}")
        null
    }

    private suspend fun waitUntilLoginFresh(accountId: String) {
        if (!awaitReauthMarked(accountId, REAUTH_MARK_MS) &&
            !awaitReauthMarked(accountId, BODY_REAUTH_RETRY_MS)
        ) {
            return
        }
        snapshotFlow { accountId !in port.reauthAccountIds() }.first { it }
    }

    private suspend fun awaitReauthMarked(accountId: String, timeoutMs: Long): Boolean {
        if (accountId in port.reauthAccountIds()) return true
        return withTimeoutOrNull(timeoutMs) {
            snapshotFlow { accountId in port.reauthAccountIds() }.first { it }
        } != null
    }

    private fun publish(hint: ReaderHint? = uiState.hint) {
        val id = openedId
        val body = when {
            id != null && policy.isShowingHtml(id) -> ReaderBodyState.HtmlReady(
                mailId = id,
                handoffMarkdown = lastHandoffMarkdown,
                loadToken = lastShownToken,
            )
            bodyPhase == BodyPhase.Failed -> ReaderBodyState.Failed
            bodyPhase == BodyPhase.LoadingLocal -> ReaderBodyState.LoadingHtml
            id != null && policy.isExpectingHtml(id) -> ReaderBodyState.LoadingHtml
            markdownText != null -> ReaderBodyState.Markdown(markdownText!!)
            else -> ReaderBodyState.Waiting
        }
        val html = cachedHtml
        val canImages = !isSample &&
            bodyPhase == BodyPhase.Ready &&
            html != null &&
            html.hasBlockedImages &&
            !html.allowsImages
        uiState = ReaderUiState(
            mailId = id,
            isSample = isSample,
            body = body,
            originalBusy = policy.originalBusy,
            canLoadImages = canImages,
            imagesBusy = imagesBusy,
            webCreated = policy.webCreated,
            hint = hint,
        )
    }

    private enum class BodyPhase { Waiting, LoadingLocal, Failed, Ready }

    companion object {
        private const val TAG = "AinsmailBody"
        private const val BODY_RETRY_MS = 10_000L
        private const val BODY_READ_MISS_LIMIT = 3
        private const val REAUTH_MARK_MS = 2_000L
        private const val BODY_REAUTH_RETRY_MS = 5 * 60_000L
        private const val WIDTH_RELOAD_SLOP_PX = 4

        fun factory(
            port: ReaderBodyPort,
            initialWebCreated: Boolean,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return MailReaderViewModel(port, initialWebCreated) as T
            }
        }
    }
}
