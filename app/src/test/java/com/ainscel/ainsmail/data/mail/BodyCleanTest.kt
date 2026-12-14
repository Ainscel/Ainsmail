package com.ainscel.ainsmail.data.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyCleanTest {
    @Test
    fun dropsScriptFramesPluginsAndForms() {
        val html = sanitizeMailHtml(
            """
            <p>可见正文</p>
            <script>alert(1)</script>
            <iframe src="https://evil.example"></iframe>
            <object data="https://evil.example/plugin"></object>
            <form><p>验证码 123</p><input value="secret-token"><button>提交</button></form>
            """.trimIndent(),
        )
        assertTrue(html.contains("可见正文"))
        assertTrue(html.contains("验证码 123"))
        assertFalse(html.contains("alert"))
        assertFalse(html.contains("script"))
        assertFalse(html.contains("iframe"))
        assertFalse(html.contains("evil"))
        assertFalse(html.contains("object"))
        assertFalse(html.contains("secret-token"))
        assertFalse(html.contains("<input"))
        assertFalse(html.contains("<button"))
        assertFalse(html.contains("<form"))
    }

    @Test
    fun dropsEventAttributesAndJavascriptLinks() {
        val html = sanitizeMailHtml(
            """<p onclick="alert(1)" style="color:red">你好</p><a href="javascript:alert(1)">点我</a>""",
        )
        assertTrue(html.contains("你好"))
        assertTrue(html.contains("点我"))
        assertTrue(html.contains("color:red"))
        assertFalse(html.contains("onclick"))
        assertFalse(html.contains("javascript"))
        assertFalse(html.contains("alert"))
        val markdown = mailHtmlToMarkdown(html)
        assertTrue(markdown.contains("点我"))
        assertFalse(markdown.contains("javascript"))
    }

    @Test
    fun dropsHiddenKeywordNodes() {
        val html = sanitizeMailHtml(
            """
            <p>留下</p>
            <div style="display:none">关键词</div>
            <span style="visibility:hidden">再藏</span>
            <span style="font-size:0px">堆词</span>
            <font size="0">零号</font>
            <div style="color:#ffffff;background-color:white">同色</div>
            <p style="color:transparent">透明</p>
            """.trimIndent(),
        )
        assertTrue(html.contains("留下"))
        assertFalse(html.contains("关键词"))
        assertFalse(html.contains("再藏"))
        assertFalse(html.contains("堆词"))
        assertFalse(html.contains("零号"))
        assertFalse(html.contains("同色"))
        assertFalse(html.contains("透明"))
        assertFalse(mailHtmlToMarkdown(html).contains("堆词"))
    }

    @Test
    fun remoteImagesStayPlaceholderUntilAllowed() {
        val html = """
            <p>见<img src="https://cdn.example/a.png" alt="封面">
            <img src="http://cdn.example/b.png" alt="普通">
            <img src="cid:abc" alt="内嵌">
            <img src="data:image/png;base64,AAAA"></p>
        """.trimIndent()
        val blocked = sanitizeMailHtml(html)
        assertFalse(blocked.contains("https://"))
        assertFalse(blocked.contains("http://"))
        assertFalse(blocked.contains("cid:"))
        assertFalse(blocked.contains("base64"))
        assertTrue(blocked.contains("封面"))
        assertTrue(blocked.contains("图片"))
        assertTrue(htmlHasBlockedImages(blocked))
        val markdown = mailHtmlToMarkdown(blocked)
        assertTrue(markdown.contains("封面"))
        assertTrue(markdown.contains("图片"))
        assertFalse(markdown.contains("base64"))

        val allowed = sanitizeMailHtml(html, loadRemoteImages = true)
        assertTrue(allowed.contains("https://cdn.example/a.png"))
        assertFalse(htmlHasBlockedImages(allowed))
        assertFalse(allowed.contains("http://cdn.example/b.png"))
        assertFalse(allowed.contains("cid:"))
        assertFalse(allowed.contains("base64"))
        assertTrue(allowed.contains("普通"))
        assertTrue(allowed.contains("内嵌"))

        // 纯文本与伪造标记都不应触发外链图加载按钮
        val plainOnly = sanitizeMailHtml("""<p><span data-remote-img="1">假占位</span></p>""")
        assertFalse(htmlHasBlockedImages(plainOnly))
    }

    @Test
    fun markdownKeepsParagraphsLinksListsAndImageText() {
        val safe = sanitizeMailHtml(
            """
            <p>请看<a href="https://example.com/a">这里</a>。</p>
            <ul><li>甲</li><li>乙</li></ul>
            <p><img src="https://cdn.example/a.png" alt="封面"></p>
            <p><b>粗体</b>就这样</p>
            """.trimIndent(),
        )
        val markdown = mailHtmlToMarkdown(safe)
        assertTrue(markdown.contains("请看[这里](https://example.com/a)。"))
        assertTrue(markdown.contains("- 甲"))
        assertTrue(markdown.contains("- 乙"))
        assertTrue(markdown.contains("封面"))
        assertTrue(markdown.contains("粗体就这样"))
        assertFalse(markdown.contains("cdn.example"))
        assertFalse(markdown.contains("**"))
    }

    @Test
    fun plainTextUsesTheSameFiles() {
        val prepared = prepareMailBody(
            html = null,
            plain = "第一段\n第二行\n\n第二段 <tag>",
        )
        assertTrue(prepared.html.contains("<p>"))
        assertTrue(prepared.html.contains("第一段"))
        assertTrue(prepared.html.contains("&lt;tag&gt;"))
        assertFalse(prepared.html.contains("<tag>"))
        assertTrue(prepared.markdown.contains("第一段"))
        assertTrue(prepared.markdown.contains("第二行"))
        assertTrue(prepared.markdown.contains("第二段"))
        assertEquals(prepared.preview, previewFromMarkdown(prepared.markdown))
    }

    @Test
    fun keepsLayoutAndDropsLoadingStyles() {
        val html = sanitizeMailHtml(
            """
            <table width="600" cellpadding="8" bgcolor="#f6f6f6">
              <tr><td colspan="2" align="center" style="color:#333333;padding:12px;background-image:url(https://evil.example/a.png);font-size:18px">
                <font face="Arial" color="#112233">标题</font>
              </td></tr>
            </table>
            <p style="behavior:url(x);color:expression(alert(1));text-align:right">靠右</p>
            """.trimIndent(),
        )
        assertTrue(html.contains("width=\"600\""))
        assertTrue(html.contains("cellpadding=\"8\""))
        assertTrue(html.contains("colspan=\"2\""))
        assertTrue(html.contains("align=\"center\""))
        assertTrue(html.contains("color:#333333"))
        assertTrue(html.contains("padding:12px"))
        assertTrue(html.contains("font-size:18px"))
        assertTrue(html.contains("face=\"Arial\""))
        assertTrue(html.contains("#112233"))
        assertTrue(html.contains("text-align:right"))
        assertTrue(html.contains("标题"))
        assertTrue(html.contains("靠右"))
        assertFalse(html.contains("url("))
        assertFalse(html.contains("expression"))
        assertFalse(html.contains("evil.example"))
        assertFalse(html.contains("alert"))
    }

    @Test
    fun dropsAttributeSameColor() {
        val html = sanitizeMailHtml(
            """<table bgcolor="#ffffff"><tr><td><font color="white">藏词</font>正文</td></tr></table>""",
        )
        assertFalse(html.contains("藏词"))
        assertTrue(html.contains("正文"))
    }

    @Test
    fun dropsInheritedSameColor() {
        val html = sanitizeMailHtml(
            """<div style="background-color:#ffffff"><span style="color:white">父级同色</span>留下</div>""",
        )
        assertFalse(html.contains("父级同色"))
        assertTrue(html.contains("留下"))
    }

    @Test
    fun dropsProtocolRelativeLink() {
        val html = sanitizeMailHtml("""<p><a href="//evil.example/a">相对</a></p>""")
        assertTrue(html.contains("相对"))
        assertFalse(html.contains("evil.example"))
        assertFalse(html.contains("href"))
        val markdown = mailHtmlToMarkdown(html)
        assertTrue(markdown.contains("相对"))
        assertFalse(markdown.contains("evil.example"))
    }

    @Test
    fun prepareMatchesSanitizeAndMarkdown() {
        val source = """<p onclick="x">你好</p><div style="display:none">藏</div><a href="//evil.example">相对</a>"""
        val prepared = prepareMailBody(html = source, plain = "纯文本不该出现")
        val safe = sanitizeMailHtml(source)
        assertEquals(safe, prepared.html)
        assertEquals(mailHtmlToMarkdown(safe), prepared.markdown)
        assertFalse(prepared.markdown.contains("藏"))
        assertFalse(prepared.preview.contains("藏"))
    }

    @Test
    fun htmlWinsWhenBothPartsExist() {
        val prepared = prepareMailBody(
            html = "<p>网页</p>",
            plain = "纯文本不该出现",
        )
        assertTrue(prepared.markdown.contains("网页"))
        assertFalse(prepared.markdown.contains("纯文本不该出现"))
    }

    @Test
    fun previewIsThePlainOpening() {
        val markdown = "[这里](https://example.com/" + "a".repeat(40) + ")\n\n" + "字".repeat(200)
        val preview = previewFromMarkdown(markdown)
        assertTrue(preview.startsWith("这里"))
        assertEquals(MAIL_PREVIEW_CHARS, preview.length)
        assertFalse(preview.contains("https://"))
        assertFalse(preview.contains("\n"))
    }

    @Test
    fun keepsSanitizedHeadAndBodyStyleSheetsWithoutLeakingToMarkdown() {
        val source = """
            <!DOCTYPE html>
            <html>
            <head>
              <style>
                /* 注释 */
                @import url("https://evil.example/a.css");
                @font-face { font-family: Bad; src: url("https://evil.example/f.woff2"); }
                .card { color: #222; padding: 16px; background-image: url(https://evil.example/bg.png); }
                .banner { position: fixed; top: 0; font-weight: bold; }
                .sneaky { background: u\72l(https://evil.example/t.gif); width: 100%; }
                .expr { width: \65xpression(alert(1)); border-radius: 8px; }
                @media only screen and (max-width: 600px) {
                  .card > p { width: 100% !important; font-size: 14px; }
                }
              </style>
            </head>
            <body>
              <div class="card"><p>带样式正文</p></div>
            </body>
            </html>
        """.trimIndent()

        val prepared = prepareMailBody(html = source, plain = null)
        assertTrue(prepared.html.contains("<style>"))
        assertTrue(prepared.html.contains(".card{color:#222;padding:16px}"))
        assertTrue(prepared.html.contains(".banner{top:0;font-weight:bold}"))
        assertTrue(prepared.html.contains(".sneaky{width:100%}"))
        assertTrue(prepared.html.contains(".expr{border-radius:8px}"))
        assertTrue(prepared.html.contains("@media only screen and (max-width: 600px){.card > p{width:100% !important;font-size:14px}}"))
        assertFalse(prepared.html.contains("@import"))
        assertFalse(prepared.html.contains("@font-face"))
        assertFalse(prepared.html.contains("evil.example"))
        assertFalse(prepared.html.contains("position:fixed"))
        assertFalse(prepared.html.contains("expression"))
        assertFalse(prepared.html.contains("alert"))

        assertEquals("带样式正文", prepared.markdown)
        assertEquals(prepared.markdown, mailHtmlToMarkdown(prepared.html))
        assertEquals("带样式正文", prepared.preview)
    }

    @Test
    fun blocksStyleCloseEscapeAndInlineEscapedUrl() {
        val css = sanitizeStylesheet(""".a { content: "</style><script>alert(1)</script>"; color: blue; }""")
        assertEquals(".a{color:blue}", css)
        assertFalse(css.contains("</style"))
        assertFalse(css.contains("<script"))

        val source = """
            <style>.a { content: "</style><script>alert(1)</script>"; }</style>
            <p style="background: u\72l(https://evil.example/p.png); color: green">安全文本</p>
        """.trimIndent()
        val safe = sanitizeMailHtml(source)
        assertTrue(safe.contains("color:green"))
        assertTrue(safe.contains("安全文本"))
        assertFalse(safe.contains("<script"))
        assertFalse(safe.contains("alert"))
        assertFalse(safe.contains("evil.example"))
    }

    @Test
    fun blocksEscapedAndSpacedImportantPositionFixedAndHandlesUppercaseHttps() {
        val css = sanitizeStylesheet(
            """
            .a { position: fix\65 d; color: red; }
            .b { position: fixed ! important; font-weight: bold; }
            .c { position: fi\000078ed; padding: 4px; }
            """.trimIndent(),
        )
        assertEquals(".a{color:red}.b{font-weight:bold}.c{padding:4px}", css)
        assertFalse(css.contains("position:"))

        val imgHtml = """<p><img src="HTTPS://cdn.example/upper.png" alt="大图"></p>"""
        val blocked = sanitizeMailHtml(imgHtml, loadRemoteImages = false)
        assertTrue(htmlHasBlockedImages(blocked))
        val allowed = sanitizeMailHtml(imgHtml, loadRemoteImages = true)
        assertTrue(allowed.contains("HTTPS://cdn.example/upper.png"))
        assertFalse(htmlHasBlockedImages(allowed))

        val nestedHidden = """
            <div style="background-color:#ffffff">
              <div><p><span style="color:#fff">深层同色</span>可见</p></div>
            </div>
        """.trimIndent()
        val cleaned = sanitizeMailHtml(nestedHidden)
        assertFalse(cleaned.contains("深层同色"))
        assertTrue(cleaned.contains("可见"))
    }
}
