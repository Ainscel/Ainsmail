package com.ainscel.ainsmail.ui.detail

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * 详情页原生标题与底层 WebView 的联动滚动状态。
 * 偏移量只在布局 placement 阶段读取，滚动时不触发 Compose 重组和 WebView 重测。
 */
internal class DetailHeaderScrollState {
    var headerHeightPx: Int by mutableIntStateOf(0)
        private set

    var headerOffsetPx: Float by mutableFloatStateOf(0f)
        private set

    fun reset() {
        headerOffsetPx = 0f
    }

    fun updateHeaderHeight(height: Int) {
        val clamped = height.coerceAtLeast(0)
        if (headerHeightPx != clamped) headerHeightPx = clamped
        if (headerOffsetPx > clamped) headerOffsetPx = clamped.toFloat()
    }

    /**
     * 吸收纵向滑动量 [dy]（向上滑阅读正文为正，向下滑回顶为负），返回实际吸收的像素数。
     * [allowCollapse] 为 false 时禁止把标题收起，避免极短邮件出现多余空滚。
     */
    fun consumeScroll(dy: Float, allowCollapse: Boolean): Float {
        val max = if (allowCollapse) headerHeightPx.toFloat() else 0f
        val before = headerOffsetPx
        val target = (before + dy).coerceIn(0f, max)
        headerOffsetPx = target
        return target - before
    }
}
