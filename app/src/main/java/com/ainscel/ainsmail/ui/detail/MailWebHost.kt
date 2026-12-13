package com.ainscel.ainsmail.ui.detail

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 裁剪、控制触摸透传，并与上层 Compose 原生标题联动滚动的 WebView 容器。
 * - 非原版式态拦住触摸，防止底层 WebView 误抢焦点或滚动；
 * - 原版式态下优先用原生标题吸收首段纵向拖动与惯性（保持双指缩放、横滑与长按选词完全原生）。
 */
internal class TouchGatedFrameLayout(context: Context) : FrameLayout(context) {
    var interactive: Boolean = false
    var onWidthChanged: ((Int) -> Unit)? = null
    var headerScroll: DetailHeaderScrollState? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private val scroller = OverScroller(context)

    private var velocityTracker: VelocityTracker? = null
    private var startX = 0f
    private var startY = 0f
    private var lastY = 0f
    private var touchDown = false
    private var pinching = false
    private var draggingVertical = false
    private var hijackedWebView = false
    private var flingActive = false
    private var prevFlingY = 0
    private var lastScrollTimeMs = 0L
    private var observedUpVelocityPxPerSec = 0f
    private var pendingTouchUpVelocityPxPerSec = 0f
    private var pendingTouchUpTimeMs = 0L
    private var boundWebView: WebView? = null

    private val flingStep = object : Runnable {
        override fun run() {
            if (!flingActive) return
            val web = childWebView()
            if (web == null || !scroller.computeScrollOffset()) {
                flingActive = false
                return
            }
            val currY = scroller.currY
            val delta = currY - prevFlingY
            prevFlingY = currY
            if (delta != 0) {
                val state = headerScroll
                if (delta > 0 && state != null && state.headerOffsetPx >= state.headerHeightPx.toFloat()) {
                    // 标题已完全收起，把剩余惯性交给 Chromium 原生滚动，手感更顺滑。
                    val remainingVelocity = scroller.currVelocity.roundToInt()
                    stopFling()
                    if (remainingVelocity > minFlingVelocity) {
                        web.flingScroll(0, remainingVelocity)
                    }
                    return
                }
                val moved = applyLinkedDelta(web, delta.toFloat())
                if (!moved) {
                    stopFling()
                    return
                }
            }
            if (scroller.isFinished) {
                flingActive = false
            } else {
                postOnAnimation(this)
            }
        }
    }

    init {
        clipChildren = true
        clipToPadding = true
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = !interactive

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!interactive) return super.dispatchTouchEvent(ev)
        val state = headerScroll
        val web = childWebView()
        if (state == null || state.headerHeightPx <= 0 || web == null) {
            return super.dispatchTouchEvent(ev)
        }

        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            touchDown = true
            stopFling()
            clearObservedFling()
            recycleVelocityTracker()
            velocityTracker = VelocityTracker.obtain()
            pinching = false
            draggingVertical = false
            hijackedWebView = false
            startX = ev.rawX
            startY = ev.rawY
            lastY = ev.rawY
        }

        trackRawVelocity(ev)

        when (action) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                pinching = true
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (pinching || ev.pointerCount > 1) {
                    lastY = ev.rawY
                    return super.dispatchTouchEvent(ev)
                }
                val rawX = ev.rawX
                val rawY = ev.rawY
                val dy = lastY - rawY
                lastY = rawY

                if (!draggingVertical) {
                    val totalY = abs(rawY - startY)
                    val totalX = abs(rawX - startX)
                    if (totalY > touchSlop && totalY > totalX) {
                        draggingVertical = true
                    } else if (totalX > touchSlop && totalX > totalY) {
                        return super.dispatchTouchEvent(ev)
                    } else {
                        return super.dispatchTouchEvent(ev)
                    }
                }

                val shouldTakeUp = dy > 0f &&
                    state.headerOffsetPx < state.headerHeightPx.toFloat() &&
                    canCollapseHeader(web, state)
                val shouldTakeDown = dy < 0f &&
                    web.scrollY <= 0 &&
                    state.headerOffsetPx > 0f

                if (shouldTakeUp || shouldTakeDown || hijackedWebView) {
                    if (!hijackedWebView) {
                        hijackedWebView = true
                        sendCancelToChild(ev)
                    }
                    applyLinkedDelta(web, dy)
                    return true
                }
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchDown = false
                val handled = hijackedWebView
                if (action == MotionEvent.ACTION_UP) {
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                    val vy = -(velocityTracker?.yVelocity ?: 0f)
                    if (handled) {
                        if (abs(vy) > minFlingVelocity) {
                            startFling(vy.roundToInt())
                        }
                    } else if (vy < -minFlingVelocity && web.scrollY > 0) {
                        // WebView 接管了回顶惯性：记下离手初速度，若一帧内冲到 scrollY=0 时用于续接标题展开。
                        pendingTouchUpVelocityPxPerSec = vy
                        pendingTouchUpTimeMs = SystemClock.uptimeMillis()
                    }
                }
                recycleVelocityTracker()
                pinching = false
                draggingVertical = false
                hijackedWebView = false
                return if (handled) true else super.dispatchTouchEvent(ev)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 供 Compose 原生标题区域拖动时复用同一套联动逻辑。 */
    fun dragFromHeader(dy: Float) {
        if (!interactive) return
        stopFling()
        val web = childWebView() ?: return
        applyLinkedDelta(web, dy)
    }

    /** 供 Compose 原生标题区域甩动时复用同一套惯性逻辑。 */
    fun flingFromHeader(velocityY: Float) {
        if (!interactive) return
        if (abs(velocityY) <= minFlingVelocity) return
        startFling(velocityY.roundToInt())
    }

    /** 绑定子 WebView 的滚动回调，让 Chromium 原生回顶惯性到达 scrollY=0 后无缝续接展开标题。 */
    fun bindWebView(web: WebView) {
        if (boundWebView === web) return
        boundWebView?.setOnScrollChangeListener(null)
        boundWebView = web
        web.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            onWebScrollChanged(scrollY, oldScrollY)
        }
    }

    fun unbindWebView(web: WebView) {
        if (boundWebView === web) {
            web.setOnScrollChangeListener(null)
            boundWebView = null
        }
        clearObservedFling()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (width > 0) onWidthChanged?.invoke(width)
    }

    override fun onDetachedFromWindow() {
        stopFling()
        boundWebView?.setOnScrollChangeListener(null)
        boundWebView = null
        clearObservedFling()
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }

    private fun onWebScrollChanged(scrollY: Int, oldScrollY: Int) {
        val now = SystemClock.uptimeMillis()
        if (touchDown || flingActive) {
            lastScrollTimeMs = now
            return
        }
        val delta = scrollY - oldScrollY
        if (delta >= 0) {
            // 正在向下滚动，清空向上回顶惯性记录。
            clearObservedFling()
            lastScrollTimeMs = now
            return
        }
        if (scrollY > 0) {
            val dtMs = (now - lastScrollTimeMs).coerceIn(4L, 120L)
            val instantVelocity = (delta * 1000f / dtMs.toFloat())
                .coerceIn(-maxFlingVelocity.toFloat(), 0f)
            observedUpVelocityPxPerSec = if (observedUpVelocityPxPerSec < 0f && now - lastScrollTimeMs <= 80L) {
                observedUpVelocityPxPerSec * 0.4f + instantVelocity * 0.6f
            } else {
                instantVelocity
            }
            lastScrollTimeMs = now
            return
        }
        // scrollY == 0 且 oldScrollY > 0：Chromium 惯性刚好冲到正文顶边，把剩余向上的速度交给标题展开。
        val state = headerScroll
        if (state == null || state.headerOffsetPx <= 0f) {
            clearObservedFling()
            return
        }
        val handoffVelocity = when {
            observedUpVelocityPxPerSec < -minFlingVelocity && now - lastScrollTimeMs <= 120L ->
                observedUpVelocityPxPerSec
            pendingTouchUpVelocityPxPerSec < -minFlingVelocity && now - pendingTouchUpTimeMs <= 200L ->
                pendingTouchUpVelocityPxPerSec * 0.85f
            else -> 0f
        }
        clearObservedFling()
        if (handoffVelocity < -minFlingVelocity) {
            startFling(handoffVelocity.roundToInt())
        }
    }

    private fun clearObservedFling() {
        observedUpVelocityPxPerSec = 0f
        pendingTouchUpVelocityPxPerSec = 0f
        pendingTouchUpTimeMs = 0L
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && w != oldw) onWidthChanged?.invoke(w)
    }

    private fun childWebView(): WebView? {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child is WebView) return child
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun canCollapseHeader(web: WebView, state: DetailHeaderScrollState): Boolean {
        if (state.headerHeightPx <= 0) return false
        if (web.scrollY > 0 || web.canScrollVertically(1)) return true
        val contentHeightPx = (web.contentHeight * web.scale).roundToInt()
        if (contentHeightPx <= 0) return false
        return contentHeightPx > (height - state.headerHeightPx)
    }

    /**
     * 联动执行纵向偏移 [dy]（向上阅读为正，向下回顶为负）。
     * 返回 true 表示标题或 WebView 实际产生了位移。
     */
    private fun applyLinkedDelta(web: WebView, dy: Float): Boolean {
        val state = headerScroll ?: return false
        if (dy == 0f) return false
        var moved = false
        if (dy > 0f) {
            val allow = canCollapseHeader(web, state)
            val consumed = state.consumeScroll(dy, allowCollapse = allow)
            if (consumed != 0f) moved = true
            val leftover = (dy - consumed).roundToInt()
            if (leftover > 0 && scrollWebBy(web, leftover)) moved = true
        } else {
            val wantUp = (-dy).roundToInt()
            val webConsumed = if (web.scrollY > 0) {
                val step = minOf(web.scrollY, wantUp)
                if (step > 0) {
                    web.scrollBy(0, -step)
                    moved = true
                }
                step
            } else {
                0
            }
            val remaining = dy + webConsumed
            if (remaining < 0f && state.consumeScroll(remaining, allowCollapse = true) != 0f) {
                moved = true
            }
        }
        return moved
    }

    private fun scrollWebBy(web: WebView, dy: Int): Boolean {
        if (dy <= 0 || !web.canScrollVertically(1)) return false
        val before = web.scrollY
        web.scrollBy(0, dy)
        return web.scrollY != before
    }

    private fun startFling(velocityY: Int) {
        stopFling()
        prevFlingY = 0
        scroller.fling(
            0,
            0,
            0,
            velocityY,
            0,
            0,
            Int.MIN_VALUE / 2,
            Int.MAX_VALUE / 2,
        )
        flingActive = true
        postOnAnimation(flingStep)
    }

    private fun stopFling() {
        if (!flingActive) return
        flingActive = false
        removeCallbacks(flingStep)
        scroller.abortAnimation()
    }

    private fun sendCancelToChild(source: MotionEvent) {
        val cancel = MotionEvent.obtain(source)
        cancel.action = MotionEvent.ACTION_CANCEL
        try {
            super.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun trackRawVelocity(ev: MotionEvent) {
        val tracker = velocityTracker ?: return
        val copy = MotionEvent.obtain(ev)
        copy.setLocation(ev.rawX, ev.rawY)
        try {
            tracker.addMovement(copy)
        } finally {
            copy.recycle()
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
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

    val isCreated: Boolean get() = webView != null
    val loadedWidthPx: Int get() = lastLoadedWidthPx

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
                loadWithOverviewMode = true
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

    /** 容器拿到非零宽度后立刻派发挂起的加载请求。 */
    internal fun onContainerWidth(container: TouchGatedFrameLayout, widthPx: Int) {
        if (widthPx <= 0) return
        val web = webView ?: return
        if (web.parent === container) flushPendingIfReady(web, widthPx)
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
     * 若容器尚未完成首次布局（宽度为 0），先记下请求，等 onSizeChanged 拿到宽度后再载。
     */
    fun load(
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
        val request = PendingLoad(html, allowsImages, loadToken, onFirstFrame)
        val width = web.width.takeIf { it > 0 } ?: (web.parent as? ViewGroup)?.width ?: 0
        if (web.isAttachedToWindow && width > 0) {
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

    private fun flushPendingIfReady(web: WebView, widthPx: Int) {
        val queued = pendingLoad ?: return
        if (!web.isAttachedToWindow || widthPx <= 0) return
        pendingLoad = null
        dispatchLoad(web, queued, widthPx)
    }

    private fun dispatchLoad(web: WebView, request: PendingLoad, widthPx: Int) {
        if (activeToken != request.loadToken) return
        lastLoadedWidthPx = widthPx
        web.stopLoading()
        web.settings.blockNetworkImage = !request.allowsImages
        web.setInitialScale(0)
        web.webViewClient = LoadClient(request.loadToken, request.onFirstFrame)
        web.loadDataWithBaseURL(null, wrapMailHtml(request.html), "text/html", "utf-8", null)
    }

    private data class PendingLoad(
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
