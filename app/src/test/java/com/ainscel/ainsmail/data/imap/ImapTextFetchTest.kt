package com.ainscel.ainsmail.data.imap

import java.io.Reader
import org.junit.Assert.assertEquals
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
