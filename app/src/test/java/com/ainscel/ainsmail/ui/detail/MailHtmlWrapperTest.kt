package com.ainscel.ainsmail.ui.detail

import com.ainscel.ainsmail.data.mail.BLOCKED_IMAGE_CLASS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailHtmlWrapperTest {
    @Test
    fun wrapsHtmlWithOverviewFriendlyViewportAndBaseStyles() {
        val doc = wrapMailHtml("<style>.x{color:red}</style><table width=\"600\"><tr><td>正文</td></tr></table>")
        assertTrue(doc.contains("<meta name=\"viewport\" content=\"width=device-width, maximum-scale=5.0, user-scalable=yes\">"))
        // 不能强锁 initial-scale=1.0，否则会阻断 600px 表格在窄栏中的 overview 自动缩放
        assertFalse(doc.contains("initial-scale=1"))
        // 不能对 table/td 硬写 max-width:100%，以免压扁多列表格邮件
        assertFalse(doc.contains("table,td{max-width:100%"))
        assertTrue(doc.contains(".$BLOCKED_IMAGE_CLASS{"))
        assertTrue(doc.contains("<style>.x{color:red}</style>"))
        assertTrue(doc.contains("正文"))
    }
}
