package com.ainscel.ainsmail.ui.detail

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * 裁剪并控制触摸透传的容器。
 * - 非原版式态拦住触摸，防止底层 WebView 误抢焦点或滚动；
 * - 原版式态完全放行给 Chromium 原生单滚动引擎，并把 scrollY 同步给上层原生标题。
 */
internal class TouchGatedFrameLayout(context: Context) : FrameLayout(context) {
    var interactive: Boolean = false
    var onWidthChanged: ((Int) -> Unit)? = null
    var headerScroll: DetailHeaderScrollState? = null
    private var boundWebView: WebView? = null

    init {
        clipChildren = true
        clipToPadding = true
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = !interactive

    fun bindWebView(web: WebView) {
        if (boundWebView === web) {
            if (interactive) headerScroll?.syncToScrollY(web.scrollY)
            return
        }
        boundWebView?.setOnScrollChangeListener(null)
        boundWebView = web
        web.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (interactive) headerScroll?.syncToScrollY(scrollY)
        }
        if (interactive) headerScroll?.syncToScrollY(web.scrollY)
    }

    fun unbindWebView(web: WebView) {
        if (boundWebView === web) {
            web.setOnScrollChangeListener(null)
            boundWebView = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (width > 0) onWidthChanged?.invoke(width)
    }

    override fun onDetachedFromWindow() {
        boundWebView?.setOnScrollChangeListener(null)
        boundWebView = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && w != oldw) onWidthChanged?.invoke(w)
    }
}

/**
 * 进程内固定维护单个复用的 WebView。
 * 通过 [MutableContextWrapper] 在挂载时绑定当前 Activity、摘除时切回 applicationContext，
 * 避免折叠屏展开或配置变更时白屏和 Activity 泄漏。
 */
class MailWebHost private constructor() {
    private var appContext: Context? = null
    private var contextWrapper: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var activeToken: Long = -1L
    private var pendingLoad: PendingLoad? = null
    private var lastLoadedWidthPx: Int = 0
    private var lastLoadedHeaderHeightPx: Int = 0
    private var measuredHeaderMailId: String? = null
    private var measuredHeaderHeightPx: Int = 0

    val isCreated: Boolean get() = webView != null
    val loadedWidthPx: Int get() = lastLoadedWidthPx
    val loadedHeaderHeightPx: Int get() = lastLoadedHeaderHeightPx

    /** 空闲窗口创建唯一实例。失败返回 false，调用方等到下一次忙→闲再重试。 */
    fun create(activityContext: Context): Boolean {
        val existing = webView
        if (existing != null) {
            contextWrapper?.baseContext = activityContext
            return true
        }
        return try {
            val app = activityContext.applicationContext
            val wrapper = MutableContextWrapper(activityContext)
            val web = WebView(wrapper)
            web.setBackgroundColor(Color.WHITE)
            web.settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                allowContentAccess = false
                domStorageEnabled = false
                setGeolocationEnabled(false)
                useWideViewPort = true
                // 保持文档 1:1 视口以对齐顶部原生标题占位；宽表格邮件改由正文内部 zoom 缩放。
                loadWithOverviewMode = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                textZoom = 100
                layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
                blockNetworkLoads = false
                blockNetworkImage = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            web.webViewClient = QuietClient
            web.isFocusable = true
            web.isFocusableInTouchMode = true
            appContext = app
            contextWrapper = wrapper
            webView = web
            true
        } catch (error: Throwable) {
            Log.w(TAG, "create ${error.javaClass.simpleName}")
            false
        }
    }

    /** 将唯一 WebView 挂入当前正文容器，并同步最新 Activity Context 与触摸交互开关。 */
    internal fun attachTo(
        container: TouchGatedFrameLayout,
        activityContext: Context,
        interactive: Boolean,
    ) {
        container.interactive = interactive
        val web = webView ?: return
        contextWrapper?.baseContext = activityContext
        if (web.parent !== container) {
            (web.parent as? ViewGroup)?.removeView(web)
            container.addView(
                web,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        container.bindWebView(web)
        if (container.width > 0) flushPendingIfReady(web, container.width)
    }

    /** 容器拿到非零宽度后尝试派发挂起的加载请求。 */
    internal fun onContainerWidth(container: TouchGatedFrameLayout, widthPx: Int) {
        if (widthPx <= 0) return
        val web = webView ?: return
        if (web.parent === container) flushPendingIfReady(web, widthPx)
    }

    /** 原生标题完成测量后回报高度，确保当前邮件的顶部占位与标题 1:1 精确对齐。 */
    fun onHeaderMetrics(mailId: String, heightPx: Int) {
        if (heightPx <= 0) return
        measuredHeaderMailId = mailId
        measuredHeaderHeightPx = heightPx
        val web = webView ?: return
        val width = web.width.takeIf { it > 0 } ?: (web.parent as? ViewGroup)?.width ?: 0
        if (width > 0) flushPendingIfReady(web, width)
    }

    /** 在原生标题上直接拖动时，把位移交给 WebView 唯一滚动引擎。 */
    fun scrollBy(dy: Int) {
        val web = webView ?: return
        if (dy == 0) return
        if (dy > 0) {
            if (web.canScrollVertically(1)) web.scrollBy(0, dy)
        } else if (web.scrollY > 0) {
            web.scrollBy(0, -minOf(web.scrollY, -dy))
        }
    }

    /** 在原生标题上甩动时，把惯性速度直接交给 Chromium 原生滚动。 */
    fun flingBy(velocityY: Int) {
        val web = webView ?: return
        if (velocityY == 0) return
        web.flingScroll(0, velocityY)
    }

    /** 离开详情页或界面重建摘除时调用：归还 applicationContext，不销毁实例。 */
    internal fun detachFrom(container: FrameLayout) {
        val web = webView ?: return
        (container as? TouchGatedFrameLayout)?.unbindWebView(web)
        if (web.parent === container) container.removeView(web)
        appContext?.let { contextWrapper?.baseContext = it }
    }

    /**
     * 载入安全 HTML，待第一屏实际绘制完成（postVisualStateCallback）后在主线程回调 [onFirstFrame]。
     * 若容器宽度或本封标题高度尚未测量，先记下请求，测量完成即刻派发。
     */
    fun load(
        mailId: String,
        html: String,
        allowsImages: Boolean,
        loadToken: Long,
        onFirstFrame: (Long, Boolean) -> Unit,
    ) {
        val web = webView
        if (web == null) {
            onFirstFrame(loadToken, false)
            return
        }
        activeToken = loadToken
        val request = PendingLoad(mailId, html, allowsImages, loadToken, onFirstFrame)
        val width = web.width.takeIf { it > 0 } ?: (web.parent as? ViewGroup)?.width ?: 0
        if (canDispatch(web, request, width)) {
            pendingLoad = null
            dispatchLoad(web, request, width)
        } else {
            pendingLoad = request
        }
    }

    /** 离开正文页或清空缓存时清理当前文档内存，实例留作复用。 */
    fun clearDocument() {
        activeToken = -1L
        pendingLoad = null
        lastLoadedWidthPx = 0
        lastLoadedHeaderHeightPx = 0
        measuredHeaderMailId = null
        measuredHeaderHeightPx = 0
        val web = webView ?: return
        web.stopLoading()
        web.webViewClient = QuietClient
        web.scrollTo(0, 0)
        web.loadUrl("about:blank")
    }

    /** 后台超时或内存吃紧时彻底释放。调用方必须先让界面摘除并在下一帧调用本方法。 */
    fun destroy() {
        activeToken = -1L
        pendingLoad = null
        lastLoadedWidthPx = 0
        lastLoadedHeaderHeightPx = 0
        measuredHeaderMailId = null
        measuredHeaderHeightPx = 0
        val web = webView ?: return
        webView = null
        web.stopLoading()
        web.setOnScrollChangeListener(null)
        web.webViewClient = QuietClient
        (web.parent as? ViewGroup)?.removeView(web)
        appContext?.let { contextWrapper?.baseContext = it }
        contextWrapper = null
        web.destroy()
    }

    private fun canDispatch(web: WebView, request: PendingLoad, widthPx: Int): Boolean =
        web.isAttachedToWindow &&
            widthPx > 0 &&
            measuredHeaderMailId == request.mailId &&
            measuredHeaderHeightPx > 0

    private fun flushPendingIfReady(web: WebView, widthPx: Int) {
        val queued = pendingLoad ?: return
        if (!canDispatch(web, queued, widthPx)) return
        pendingLoad = null
        dispatchLoad(web, queued, widthPx)
    }

    private fun dispatchLoad(web: WebView, request: PendingLoad, widthPx: Int) {
        if (activeToken != request.loadToken) return
        lastLoadedWidthPx = widthPx
        lastLoadedHeaderHeightPx = measuredHeaderHeightPx
        val density = web.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val headerSpacerDp = (measuredHeaderHeightPx / density).roundToInt()
        val viewportWidthDp = (widthPx / density).roundToInt()
        val wrapped = wrapMailHtml(
            sanitizedHtml = request.html,
            headerSpacerDp = headerSpacerDp,
            viewportWidthDp = viewportWidthDp,
        )
        web.stopLoading()
        web.scrollTo(0, 0)
        web.settings.blockNetworkImage = !request.allowsImages
        web.setInitialScale(0)
        web.webViewClient = LoadClient(request.loadToken, request.onFirstFrame)
        web.loadDataWithBaseURL(null, wrapped, "text/html", "utf-8", null)
    }

    private data class PendingLoad(
        val mailId: String,
        val html: String,
        val allowsImages: Boolean,
        val loadToken: Long,
        val onFirstFrame: (Long, Boolean) -> Unit,
    )

    private inner class LoadClient(
        private val token: Long,
        private val onFirstFrame: (Long, Boolean) -> Unit,
    ) : WebViewClient() {
        private var started = false
        private var finishing = false
        private var reported = false

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url?.toString().orEmpty()
            if (url.isEmpty() || url == "about:blank" || url.startsWith("data:")) return false
            openExternalLink(view.context, url)
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (activeToken != token) return
            started = true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!started || finishing || activeToken != token) return
            val text = url.orEmpty()
            if (text.isNotEmpty() && text != "about:blank" && !text.startsWith("data:")) return
            finishing = true
            view.scrollTo(0, 0)
            // 等待 Chromium 首帧实际绘制完成后再淡出上层 Markdown，彻底消除白屏闪烁。
            view.postVisualStateCallback(
                token,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (requestId == token) report(true)
                    }
                },
            )
            // 极端机型若丢弃 VisualStateCallback，短超时兜底，避免永远停在遮罩。
            view.postDelayed({ report(true) }, VISUAL_STATE_FALLBACK_MS)
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (!request.isForMainFrame) return
            report(false)
        }

        private fun report(ok: Boolean) {
            if (reported || activeToken != token) return
            reported = true
            onFirstFrame(token, ok)
        }
    }

    private object QuietClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
    }

    companion object {
        const val IDLE_CREATE_MS = 300L
        const val BACKGROUND_RELEASE_MS = 120_000L
        private const val VISUAL_STATE_FALLBACK_MS = 250L
        private const val TAG = "AinsmailRead"

        @SuppressLint("StaticFieldLeak")
        private var instance: MailWebHost? = null

        fun shared(): MailWebHost {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: MailWebHost().also { instance = it }
            }
        }
    }
}
