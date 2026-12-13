package com.ainscel.ainsmail.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailHeaderScrollTest {
    @Test
    fun consumesAndClampsHeaderScrollOffset() {
        val state = DetailHeaderScrollState()
        state.updateHeaderHeight(180)

        // 向上滑动收起标题，超出部分不吸收（留给 WebView）
        assertEquals(100f, state.consumeScroll(100f, allowCollapse = true), 0.01f)
        assertEquals(100f, state.headerOffsetPx, 0.01f)

        assertEquals(80f, state.consumeScroll(150f, allowCollapse = true), 0.01f)
        assertEquals(180f, state.headerOffsetPx, 0.01f)

        // 向下滑动展开标题，到顶归零
        assertEquals(-60f, state.consumeScroll(-60f, allowCollapse = true), 0.01f)
        assertEquals(120f, state.headerOffsetPx, 0.01f)

        assertEquals(-120f, state.consumeScroll(-200f, allowCollapse = true), 0.01f)
        assertEquals(0f, state.headerOffsetPx, 0.01f)
    }

    @Test
    fun blocksCollapseForShortMailAndClampsOnHeaderShrink() {
        val state = DetailHeaderScrollState()
        state.updateHeaderHeight(160)

        assertEquals(0f, state.consumeScroll(80f, allowCollapse = false), 0.01f)
        assertEquals(0f, state.headerOffsetPx, 0.01f)

        // 允许收起后再因宽屏缩放变矮，偏移量自动夹紧到新高度
        state.consumeScroll(160f, allowCollapse = true)
        state.updateHeaderHeight(120)
        assertEquals(120f, state.headerOffsetPx, 0.01f)

        state.reset()
        assertEquals(0f, state.headerOffsetPx, 0.01f)
    }
}
