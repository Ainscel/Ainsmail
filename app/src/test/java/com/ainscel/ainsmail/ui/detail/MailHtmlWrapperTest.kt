package com.ainscel.ainsmail.ui.detail

import com.ainscel.ainsmail.data.mail.BLOCKED_IMAGE_CLASS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailHtmlWrapperTest {
    @Test
    fun wrapsHtmlWithOneToOneHeaderSpacerAndScalesWideTableContentOnly() {
        val doc = wrapMailHtml(
            sanitizedHtml = "<style>.x{color:red}</style><table width=\"600\"><tr><td>正文</td></tr></table>",
            headerSpacerDp = 128,
            viewportWidthDp = 360,
        )
        // 文档保持 1:1 viewport，确保顶部占位与原生标题精确对齐
        assertTrue(doc.contains("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes\">"))
        assertTrue(doc.contains(".ainsmail-header-spacer{width:100%;height:128px;flex:none;}"))
        assertTrue(doc.contains("<div id=\"ainsmail-header-spacer\" class=\"ainsmail-header-spacer\"></div>"))
        // 600px 宽表格在 360dp 栏内只对正文容器 zoom 缩放，不缩顶部占位
        assertTrue(doc.contains("zoom:0.5733;"))
        assertTrue(doc.contains(".$BLOCKED_IMAGE_CLASS{"))
        assertTrue(doc.contains("<style>.x{color:red}</style>"))
        assertTrue(doc.contains("正文"))
        // 保护样式必须在邮件内容之后，防止邮件内 <style> 破坏滚动或隐藏顶部占位
        val contentIdx = doc.indexOf("<style>.x{color:red}</style>")
        val guardIdx = doc.indexOf("<style id=\"ainsmail-guard\">")
        assertTrue(guardIdx > contentIdx)
    }

    @Test
    fun responsiveHtmlDoesNotZoomContent() {
        val doc = wrapMailHtml(
            sanitizedHtml = "<p>普通邮件内容</p>",
            headerSpacerDp = 100,
            viewportWidthDp = 360,
        )
        assertFalse(doc.contains("zoom:"))
        assertEquals(1f, computeContentZoom("<p>普通邮件内容</p>", 360), 0.001f)
        assertEquals(0, detectFixedContentWidthPx("<table width=\"100%\"></table>"))
        assertEquals(600, detectFixedContentWidthPx("<div style=\"width: 600px\"></div>"))
    }

    @Test
    fun ignoresMaxWidthMediaQueriesAndImagesWhenComputingZoom() {
        val responsive = """
            <style>
              @media only screen and (max-width: 600px) { .card { width: 100%; } }
              @media (min-width: 768px) { .card { max-width: 720px; } }
            </style>
            <div style="max-width: 600px; width: 100%; border-width: 400px">
              <img src="https://cdn.example/banner.png" width="800" alt="横幅">
              <table width="600%"><tr><td>现代响应式邮件</td></tr></table>
            </div>
        """.trimIndent()
        assertEquals(0, detectFixedContentWidthPx(responsive))
        assertEquals(1f, computeContentZoom(responsive, 360), 0.001f)
        assertFalse(wrapMailHtml(responsive, headerSpacerDp = 100, viewportWidthDp = 360).contains("zoom:"))
    }
}
