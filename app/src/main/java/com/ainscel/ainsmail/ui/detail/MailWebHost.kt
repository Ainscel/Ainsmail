package com.ainscel.ainsmail.ui.detail

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/** 离开正文再进来仍用这两份。进程还在时不跟着页面销毁。 */
class MailWebHost private constructor() {
    private val views = arrayOfNulls<WebView>(2)
    private val tokens = IntArray(2)
    private var listed = true

    fun viewOrNull(slot: Int): WebView? = if (listed) views.getOrNull(slot) else null

    /** 先从界面摘掉，下一帧再 destroy，避免组合还握着已经销毁的实例。 */
    fun unlist() {
        listed = false
    }

    /**
     * 只建给出的那一槽。用界面的 Context，应用 Context 建出来的 WebView 经常是空白。
     * 缺包或构造失败时返回 false，调用方等下一次空闲。
     */
    fun create(uiContext: Context, slot: Int): Boolean {
        if (views.getOrNull(slot) != null) return true
        return try {
            val web = WebView(uiContext)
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
                // 只拦图片。拦全部网络时，带 https 基址的正文也会被收成空白页。
                blockNetworkLoads = false
                blockNetworkImage = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            web.webViewClient = QuietClient
            web.isFocusable = true
            web.isFocusableInTouchMode = true
            views[slot] = web
            true
        } catch (error: Throwable) {
            Log.w(TAG, "create slot=$slot ${error.javaClass.simpleName}")
            false
        }
    }

    /**
     * 载入必须发生在空闲窗口。隐藏的那份也可以载，画不画由界面决定。
     * [onDone] 在主线程回来，成功或主框架失败各一次。
     */
    fun load(slot: Int, html: String, allowsImages: Boolean, onDone: (Boolean) -> Unit) {
        val web = views.getOrNull(slot)
        if (web == null) {
            onDone(false)
            return
        }
        val token = ++tokens[slot]
        web.webViewClient = LoadClient(slot, token) { ok ->
            if (tokens[slot] == token) {
                tokens[slot] = token + 1
                onDone(ok)
            }
        }
        web.settings.blockNetworkImage = !allowsImages
        web.loadDataWithBaseURL(PAGE, document(html), "text/html", "utf-8", null)
    }

    fun destroyAll() {
        listed = false
        for (slot in views.indices) {
            tokens[slot] = tokens[slot] + 1
            val web = views[slot] ?: continue
            views[slot] = null
            web.webViewClient = QuietClient
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        listed = true
    }

    private inner class LoadClient(
        private val slot: Int,
        private val token: Int,
        private val onDone: (Boolean) -> Unit,
    ) : WebViewClient() {
        private var reported = false

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val text = request.url?.toString().orEmpty()
            if (text.isEmpty() || text == "about:blank" || text.startsWith(PAGE) || text.startsWith("data:")) {
                return false
            }
            openExternalLink(view.context, text)
            return true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            // 构造时的 about:blank 不算载完，否则会在正文写上之前就切到空白页。
            if (url == null || !url.startsWith(PAGE)) return
            report(true)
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
            if (reported || tokens[slot] != token) return
            reported = true
            onDone(ok)
        }
    }

    private object QuietClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
    }

    companion object {
        const val IDLE_MS = 500L
        const val BACKGROUND_RELEASE_MS = 120_000L

        private const val TAG = "AinsmailRead"
        private const val PAGE = "https://ainsmail.invalid/"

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

/** 片段包成一页。底部空出圆形按钮，样式表不进落盘文件。 */
private fun document(html: String): String = buildString {
    append("<!DOCTYPE html><html><head>")
    append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
    append("<style>")
    append("html,body{margin:0;background:#fff;color:#1b1b1b;}")
    append("body{padding:16px 20px 188px;font-size:16px;line-height:1.5;overflow-wrap:anywhere;}")
    append("img{max-width:100%;height:auto;}")
    append("a{color:#1a73e8;}")
    append("</style></head><body>")
    append(html)
    append("</body></html>")
}
