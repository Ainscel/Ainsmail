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
        assertTrue(doc.contains("<div class=\"ainsmail-header-spacer\"></div>"))
        // 600px 宽表格在 360dp 栏内只对正文容器 zoom 缩放，不缩顶部占位
        assertTrue(doc.contains("zoom:0.5733;"))
        assertTrue(doc.contains(".$BLOCKED_IMAGE_CLASS{"))
        assertTrue(doc.contains("<style>.x{color:red}</style>"))
        assertTrue(doc.contains("正文"))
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
}
