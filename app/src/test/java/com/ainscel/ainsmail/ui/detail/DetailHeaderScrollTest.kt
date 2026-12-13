package com.ainscel.ainsmail.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailHeaderScrollTest {
    @Test
    fun syncsDirectlyWithWebViewScrollYAndClampsToHeaderHeight() {
        val state = DetailHeaderScrollState()
        state.updateHeaderHeight(180)

        state.syncToScrollY(0)
        assertEquals(0f, state.headerOffsetPx, 0.01f)

        state.syncToScrollY(95)
        assertEquals(95f, state.headerOffsetPx, 0.01f)

        // 超过标题高度时停在 headerHeightPx，不继续上移
        state.syncToScrollY(1200)
        assertEquals(180f, state.headerOffsetPx, 0.01f)

        // 惯性滚回顶部时无缝归零
        state.syncToScrollY(40)
        assertEquals(40f, state.headerOffsetPx, 0.01f)
        state.syncToScrollY(-10)
        assertEquals(0f, state.headerOffsetPx, 0.01f)
    }

    @Test
    fun clampsOnHeaderShrinkAndResetsOnMailSwitch() {
        val state = DetailHeaderScrollState()
        state.updateHeaderHeight(160)
        state.syncToScrollY(160)
        assertEquals(160f, state.headerOffsetPx, 0.01f)

        state.updateHeaderHeight(110)
        assertEquals(110f, state.headerOffsetPx, 0.01f)

        state.reset()
        assertEquals(0f, state.headerOffsetPx, 0.01f)
    }
}
