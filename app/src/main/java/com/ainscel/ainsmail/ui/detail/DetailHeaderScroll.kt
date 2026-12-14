package com.ainscel.ainsmail.ui.detail

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * 详情页原生标题与底层 WebView 的单引擎同步状态（Gmail 思路）。
 * WebView 是全页唯一的滚动引擎，标题仅在绘制阶段通过 graphicsLayer 跟随 scrollY 平移。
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

    /** 直接与 WebView 的真实 scrollY 对齐，无二次惯性接力。 */
    fun syncToScrollY(scrollY: Int) {
        val max = headerHeightPx.toFloat()
        headerOffsetPx = scrollY.toFloat().coerceIn(0f, max)
    }
}
