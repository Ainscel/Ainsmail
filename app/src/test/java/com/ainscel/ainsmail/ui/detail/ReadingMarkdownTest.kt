package com.ainscel.ainsmail.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingMarkdownTest {
    @Test
    fun linkShowsLabelAndKeepsUrlForTheClick() {
        val pieces = readingPieces(
            "通过[第一项设置](https://c.gle/abc)，你可以控制。通过[第二项设置](https://c.gle/def)，你可以决定。",
        )
        assertEquals(
            listOf(
                ReadingPiece.Text("通过"),
                ReadingPiece.Link("第一项设置", "https://c.gle/abc"),
                ReadingPiece.Text("，你可以控制。通过"),
                ReadingPiece.Link("第二项设置", "https://c.gle/def"),
                ReadingPiece.Text("，你可以决定。"),
            ),
            pieces,
        )
    }

    @Test
    fun plainParagraphsStayAsText() {
        val pieces = readingPieces("Ainscel，你好！\n\n我们正在更新。")
        assertEquals(listOf(ReadingPiece.Text("Ainscel，你好！\n\n我们正在更新。")), pieces)
    }

    @Test
    fun mailtoAndHttpStayLinks() {
        val pieces = readingPieces("写[信](mailto:a@b.c)或看[页](http://a.b/c)")
        assertEquals(
            listOf(
                ReadingPiece.Text("写"),
                ReadingPiece.Link("信", "mailto:a@b.c"),
                ReadingPiece.Text("或看"),
                ReadingPiece.Link("页", "http://a.b/c"),
            ),
            pieces,
        )
        assertTrue(isReadingLink("https://a.b"))
        assertTrue(isReadingLink("mailto:a@b.c"))
        assertFalse(isReadingLink("javascript:alert(1)"))
    }

    @Test
    fun unsafeLinkDropsTheAddress() {
        val pieces = readingPieces("点[这里](javascript:alert)结束")
        assertEquals(
            listOf(
                ReadingPiece.Text("点"),
                ReadingPiece.Text("这里"),
                ReadingPiece.Text("结束"),
            ),
            pieces,
        )
    }
}
