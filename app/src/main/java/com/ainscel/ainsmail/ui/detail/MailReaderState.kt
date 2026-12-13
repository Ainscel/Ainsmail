package com.ainscel.ainsmail.ui.detail

import androidx.compose.runtime.Immutable

/** 详情页正文展示状态。单向流向无状态展示组件。 */
@Immutable
sealed interface ReaderBodyState {
    data object Waiting : ReaderBodyState
    /** WebView 已就绪，正在载入本封 HTML；用纯底色遮盖旧内容，不先闪出 Markdown 或等待文案。 */
    data object LoadingHtml : ReaderBodyState
    data object Failed : ReaderBodyState
    data class Markdown(val text: String) : ReaderBodyState

    /**
     * WebView 已完成首帧实际绘制。
     * [handoffMarkdown] 非空时，上层 Markdown 做一次淡出交接；为 null 时直接显示底层 WebView。
     */
    data class HtmlReady(
        val mailId: String,
        val handoffMarkdown: String?,
        val loadToken: Long,
    ) : ReaderBodyState
}

enum class ReaderHintKind {
    OriginalFailed,
    ImagesFailed,
}

@Immutable
data class ReaderHint(
    val kind: ReaderHintKind,
    val id: Long,
)

@Immutable
data class ReaderUiState(
    val mailId: String? = null,
    val isSample: Boolean = false,
    val body: ReaderBodyState = ReaderBodyState.Waiting,
    val originalBusy: Boolean = false,
    val canLoadImages: Boolean = false,
    val imagesBusy: Boolean = false,
    val webCreated: Boolean = false,
    val hint: ReaderHint? = null,
)

/**
 * 单个复用 WebView 的纯决策状态机，不依赖 Android View / Context，便于 JVM 单测覆盖。
 */
internal class ReaderWebPolicy(initialWebCreated: Boolean = false) {
    sealed interface IdleWork {
        data object CreateWebView : IdleWork
        data class LoadHtml(
            val mailId: String,
            val token: Long,
            val immediate: Boolean,
        ) : IdleWork
    }

    enum class OriginalAction { AlreadyShown, Queued, Failed, Ignored }

    sealed interface LoadOutcome {
        data class Shown(val mailId: String, val token: Long) : LoadOutcome
        data object OriginalFailed : LoadOutcome
        data object Failed : LoadOutcome
        data object Ignored : LoadOutcome
    }

    var webCreated: Boolean = initialWebCreated
        private set
    var originalBusy: Boolean = false
        private set
    var shownMailId: String? = null
        private set

    private var createBlockedUntilNextIdle = false
    private var expectHtmlOnOpen = false
    private var openMailId: String? = null
    private var openIsSample = false
    private var openHtmlReady = false
    private var openHtmlAllowsImages = false
    private var shownAllowsImages = false
    private var activeLoadMailId: String? = null
    private var activeLoadToken = 0L
    private var activeLoadAllowsImages = false
    private var failedMailId: String? = null
    private var pendingWidthReload = false
    private var nextToken = 1L

    fun isShowingHtml(mailId: String): Boolean = webCreated && shownMailId == mailId

    fun hasActiveLoad(mailId: String): Boolean = activeLoadMailId == mailId && activeLoadToken > 0L

    /**
     * 仅在「打开本封时 WebView 已就绪」且本封将直接走 HTML 渲染时返回 true，
     * 避免切信时闪出 Markdown；若打开时已在看 Markdown，则保持 Markdown 直到首帧就绪再淡出。
     */
    fun isExpectingHtml(mailId: String): Boolean =
        expectHtmlOnOpen &&
            webCreated &&
            !openIsSample &&
            openMailId == mailId &&
            openHtmlReady &&
            failedMailId != mailId &&
            shownMailId != mailId

    fun hasPendingImmediateLoad(): Boolean {
        if (!webCreated) return false
        val id = openMailId ?: return false
        if (openIsSample || !openHtmlReady) return false
        if (failedMailId == id || activeLoadMailId == id) return false
        return needsLoad(id) && !originalBusy
    }

    fun onOpen(mailId: String, isSample: Boolean) {
        if (openMailId == mailId && openIsSample == isSample) return
        openMailId = mailId
        openIsSample = isSample
        expectHtmlOnOpen = webCreated && !isSample
        openHtmlReady = false
        openHtmlAllowsImages = false
        originalBusy = false
        pendingWidthReload = false
        failedMailId = null
        activeLoadMailId = null
        activeLoadToken = 0L
        activeLoadAllowsImages = false
        if (shownMailId != mailId) shownMailId = null
    }

    fun onHtmlAvailable(mailId: String, allowsImages: Boolean) {
        if (openMailId != mailId || openIsSample) return
        openHtmlReady = true
        if (openHtmlAllowsImages != allowsImages) {
            openHtmlAllowsImages = allowsImages
            failedMailId = null
        }
    }

    fun requestOriginal(): OriginalAction {
        val id = openMailId ?: return OriginalAction.Failed
        if (openIsSample) return OriginalAction.Failed
        if (isShowingHtml(id)) return OriginalAction.AlreadyShown
        if (originalBusy) return OriginalAction.Ignored
        originalBusy = true
        createBlockedUntilNextIdle = false
        failedMailId = null
        return OriginalAction.Queued
    }

    /** 宽屏分栏拖动松手后栏宽或标题高度发生变化，触发一次本地内存 HTML 重适配。 */
    fun onSettledWidthChanged(mailId: String) {
        if (!webCreated || openMailId != mailId || openIsSample || !openHtmlReady) return
        if (shownMailId != mailId && activeLoadMailId != mailId) return
        pendingWidthReload = true
        failedMailId = null
    }

    /** 交互从忙再回到闲时，允许之前失败过的创建再尝试一次。 */
    fun onInteractionBusy() {
        createBlockedUntilNextIdle = false
    }

    /** 空闲窗口（或换信立即加载）询问下一步该做什么。 */
    fun nextWork(): IdleWork? {
        if (!webCreated) {
            return if (createBlockedUntilNextIdle) null else IdleWork.CreateWebView
        }
        val id = openMailId ?: return null
        if (openIsSample || !openHtmlReady) return null
        if (failedMailId == id) return null
        if (!needsLoad(id)) return null
        if (activeLoadMailId == id && activeLoadToken > 0L) return null
        val token = nextToken++
        activeLoadMailId = id
        activeLoadToken = token
        activeLoadAllowsImages = openHtmlAllowsImages
        val immediate = !originalBusy
        pendingWidthReload = false
        return IdleWork.LoadHtml(mailId = id, token = token, immediate = immediate)
    }

    /** 调用方在真正派发给 WebView 前被协程取消，释放本次占位 token 但不记为失败。 */
    fun onLoadCancelled(token: Long) {
        if (token <= 0L || token != activeLoadToken) return
        activeLoadToken = 0L
        activeLoadMailId = null
        activeLoadAllowsImages = false
    }

    /** 返回 true 表示这次创建失败中断了用户点击的「按原版式查看」，需要给提示。 */
    fun onCreateResult(ok: Boolean): Boolean {
        if (ok) {
            webCreated = true
            createBlockedUntilNextIdle = false
            return false
        }
        createBlockedUntilNextIdle = true
        val notifyOriginal = originalBusy
        originalBusy = false
        return notifyOriginal
    }

    fun onLoadFinished(token: Long, ok: Boolean): LoadOutcome {
        val id = openMailId
        if (token <= 0L || token != activeLoadToken || activeLoadMailId != id || id == null) {
            return LoadOutcome.Ignored
        }
        val loadedAllowsImages = activeLoadAllowsImages
        activeLoadToken = 0L
        activeLoadMailId = null
        activeLoadAllowsImages = false
        if (!ok) {
            failedMailId = id
            val wasOriginal = originalBusy
            originalBusy = false
            return if (wasOriginal) LoadOutcome.OriginalFailed else LoadOutcome.Failed
        }
        shownMailId = id
        shownAllowsImages = loadedAllowsImages
        failedMailId = null
        originalBusy = false
        return LoadOutcome.Shown(id, token)
    }

    fun onClose() {
        openMailId = null
        openIsSample = false
        expectHtmlOnOpen = false
        openHtmlReady = false
        openHtmlAllowsImages = false
        shownMailId = null
        shownAllowsImages = false
        activeLoadMailId = null
        activeLoadToken = 0L
        activeLoadAllowsImages = false
        failedMailId = null
        pendingWidthReload = false
        originalBusy = false
    }

    fun onCacheCleared() {
        openHtmlReady = false
        openHtmlAllowsImages = false
        shownMailId = null
        shownAllowsImages = false
        activeLoadMailId = null
        activeLoadToken = 0L
        activeLoadAllowsImages = false
        failedMailId = null
        pendingWidthReload = false
        originalBusy = false
    }

    fun onReleased() {
        webCreated = false
        createBlockedUntilNextIdle = false
        expectHtmlOnOpen = false
        shownMailId = null
        shownAllowsImages = false
        activeLoadMailId = null
        activeLoadToken = 0L
        activeLoadAllowsImages = false
        failedMailId = null
        pendingWidthReload = false
        originalBusy = false
    }

    private fun needsLoad(id: String): Boolean =
        shownMailId != id || shownAllowsImages != openHtmlAllowsImages || pendingWidthReload
}
