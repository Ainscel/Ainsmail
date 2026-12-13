package com.ainscel.ainsmail.data.imap

import java.io.Reader
import java.nio.charset.Charset
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImapTextFetchTest {
    @Test
    fun readsAllChunksUntilEof() {
        val content = "a".repeat(20_000) + "<p>结尾</p>"
        val reader = ChunkedReader(content, chunkSize = 1_024)
        assertEquals(content, readLimitedChars(reader, limit = 50_000))
    }

    @Test
    fun stopsAtExactLimitWithoutReadingEntireStream() {
        val content = "0123456789".repeat(1_000)
        val reader = ChunkedReader(content, chunkSize = 128)
        val result = readLimitedChars(reader, limit = 500)
        assertEquals(content.take(500), result)
        assertEquals(500, reader.charsRead)
    }

    @Test
    fun returnsEmptyForEmptyStreamOrZeroLimit() {
        assertEquals("", readLimitedChars(ChunkedReader("", chunkSize = 16), limit = 100))
        assertEquals("", readLimitedChars(ChunkedReader("abc", chunkSize = 16), limit = 0))
    }

    @Test
    fun planMimeTreePrefersHtmlOverPlainAndComputesRfcSections() {
        val singleHtml = leaf("text", "html", encoding = "base64", charset = "UTF-8")
        assertEquals(
            PartPlan.Target(SelectedTextPart("1", isHtml = true, encoding = "base64", charset = "UTF-8")),
            planMimeTree(singleHtml),
        )

        val alternative = multi(
            "alternative",
            leaf("text", "plain", encoding = "7bit", charset = "UTF-8"),
            leaf("text", "html", encoding = "quoted-printable", charset = "UTF-8"),
        )
        assertEquals(
            PartPlan.Target(SelectedTextPart("2", isHtml = true, encoding = "quoted-printable", charset = "UTF-8")),
            planMimeTree(alternative),
        )

        val mixedWithNestedAlt = multi(
            "mixed",
            alternative,
            leaf("application", "pdf", isAttachment = true),
        )
        assertEquals(
            PartPlan.Target(SelectedTextPart("1.2", isHtml = true, encoding = "quoted-printable", charset = "UTF-8")),
            planMimeTree(mixedWithNestedAlt),
        )
    }

    @Test
    fun planMimeTreeSkipsAttachmentHtmlAndHandlesNestedAndEmpty() {
        val attachmentHtmlAndPlain = multi(
            "mixed",
            leaf("text", "plain", encoding = "8bit", charset = "GB2312"),
            leaf("text", "html", isAttachment = true),
        )
        assertEquals(
            PartPlan.Target(SelectedTextPart("1", isHtml = false, encoding = "8bit", charset = "GB2312")),
            planMimeTree(attachmentHtmlAndPlain),
        )

        val nestedRfc822 = multi(
            "mixed",
            MimePartNode(
                type = "message",
                subtype = "rfc822",
                isMulti = false,
                isNested = true,
                isAttachment = false,
                encoding = null,
                charset = null,
            ),
        )
        assertEquals(PartPlan.Fallback, planMimeTree(nestedRfc822))

        val onlyAttachment = leaf("application", "zip", isAttachment = true)
        assertEquals(PartPlan.Empty, planMimeTree(onlyAttachment))
    }

    @Test
    fun decodeTransferTextHandlesBase64QpGb18030AndTruncatedBase64() {
        val sample = "<p>你好，Ainsmail 批量拉取！</p>"
        val b64 = Base64.getEncoder().encode(sample.toByteArray(Charsets.UTF_8))
        assertEquals(sample, decodeTransferText(b64, "base64", "UTF-8"))

        // 模拟 512KB 截断导致末尾 Base64 字节不完整：应平滑保留已解码前缀。
        val truncatedB64 = b64.copyOf(b64.size - 3)
        val recovered = decodeTransferText(truncatedB64, "base64", "UTF-8")
        assertTrue(recovered.startsWith("<p>你好，Ainsmail"))

        val qp = "Hello=20World=3D=E4=B8=AD=E6=96=87".toByteArray(Charsets.US_ASCII)
        assertEquals("Hello World=中文", decodeTransferText(qp, "quoted-printable", "UTF-8"))

        val gbText = "中文账单与镕字测试"
        val gbBytes = gbText.toByteArray(Charset.forName("GB18030"))
        assertEquals(gbText, decodeTransferText(gbBytes, "8bit", "gb2312"))
    }

    private fun leaf(
        type: String,
        subtype: String,
        encoding: String? = null,
        charset: String? = null,
        isAttachment: Boolean = false,
    ) = MimePartNode(
        type = type,
        subtype = subtype,
        isMulti = false,
        isNested = false,
        isAttachment = isAttachment,
        encoding = encoding,
        charset = charset,
    )

    private fun multi(subtype: String, vararg children: MimePartNode) = MimePartNode(
        type = "multipart",
        subtype = subtype,
        isMulti = true,
        isNested = false,
        isAttachment = false,
        encoding = null,
        charset = null,
        children = children.toList(),
    )

    /** 模拟网络分块流：每次 read 最多返回一小段，验证调用方不会只读第一块就截断。 */
    private class ChunkedReader(
        private val source: String,
        private val chunkSize: Int,
    ) : Reader() {
        var charsRead: Int = 0
            private set

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (charsRead >= source.length) return -1
            val count = minOf(len, chunkSize, source.length - charsRead)
            source.toCharArray(cbuf, off, charsRead, charsRead + count)
            charsRead += count
            return count
        }

        override fun close() = Unit
    }
}
