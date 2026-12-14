package com.ainscel.ainsmail.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderWebPolicyTest {
    @Test
    fun createsWebViewOnceOnIdleAndDoesNotLoopWhenCreationFails() {
        val policy = ReaderWebPolicy()
        assertEquals(ReaderWebPolicy.IdleWork.CreateWebView, policy.nextWork())

        assertFalse(policy.onCreateResult(ok = false))
        assertFalse(policy.webCreated)
        // 同一空闲窗口里失败后不循环重试
        assertNull(policy.nextWork())

        // 下一次交互从忙回到闲后，才允许再试一次
        policy.onInteractionBusy()
        assertEquals(ReaderWebPolicy.IdleWork.CreateWebView, policy.nextWork())
        assertFalse(policy.onCreateResult(ok = true))
        assertTrue(policy.webCreated)
        assertNull(policy.nextWork())
    }

    @Test
    fun loadsOpenMailAfterWebCreatedAndHidesOldMailImmediatelyOnSwitch() {
        val policy = ReaderWebPolicy()
        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)

        assertEquals(ReaderWebPolicy.IdleWork.CreateWebView, policy.nextWork())
        policy.onCreateResult(ok = true)

        assertTrue(policy.hasPendingImmediateLoad())
        val firstLoad = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m1", firstLoad.mailId)
        assertTrue(firstLoad.immediate)

        // 加载进行中不重复派发
        assertNull(policy.nextWork())

        val shown = policy.onLoadFinished(firstLoad.token, ok = true)
        assertTrue(shown is ReaderWebPolicy.LoadOutcome.Shown)
        assertTrue(policy.isShowingHtml("m1"))
        assertNull(policy.nextWork())

        // 切到 m2：当帧立即不再展示 m1，绝不把上一封残留在新标题下
        policy.onOpen("m2", isSample = false)
        assertFalse(policy.isShowingHtml("m1"))
        assertFalse(policy.isShowingHtml("m2"))
        assertNull(policy.nextWork()) // m2 HTML 还没读好

        policy.onHtmlAvailable("m2", allowsImages = false)
        val secondLoad = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m2", secondLoad.mailId)
        // 过期 token 回调被忽略
        assertEquals(
            ReaderWebPolicy.LoadOutcome.Ignored,
            policy.onLoadFinished(firstLoad.token, ok = true),
        )
        assertTrue(policy.onLoadFinished(secondLoad.token, ok = true) is ReaderWebPolicy.LoadOutcome.Shown)
        assertTrue(policy.isShowingHtml("m2"))
    }

    @Test
    fun originalLayoutButtonReportsFailureOnSampleOrFailedLoad() {
        val policy = ReaderWebPolicy()
        policy.onOpen("sample-1", isSample = true)
        assertEquals(ReaderWebPolicy.OriginalAction.Failed, policy.requestOriginal())

        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)
        assertEquals(ReaderWebPolicy.OriginalAction.Queued, policy.requestOriginal())
        assertTrue(policy.originalBusy)
        assertEquals(ReaderWebPolicy.OriginalAction.Ignored, policy.requestOriginal())

        // 创建失败应提示用户原版式失败
        assertTrue(policy.onCreateResult(ok = false))
        assertFalse(policy.originalBusy)

        // 再次点原版式允许立刻排队重试创建
        assertEquals(ReaderWebPolicy.OriginalAction.Queued, policy.requestOriginal())
        assertEquals(ReaderWebPolicy.IdleWork.CreateWebView, policy.nextWork())
        assertFalse(policy.onCreateResult(ok = true))

        val load = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals(
            ReaderWebPolicy.LoadOutcome.OriginalFailed,
            policy.onLoadFinished(load.token, ok = false),
        )
        assertFalse(policy.originalBusy)
        // 加载失败后不再死循环重试
        assertNull(policy.nextWork())
    }

    @Test
    fun imageReloadAndSettledWidthChangeTriggerReload() {
        val policy = ReaderWebPolicy(initialWebCreated = true)
        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)
        val load1 = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        policy.onLoadFinished(load1.token, ok = true)
        assertTrue(policy.isShowingHtml("m1"))

        // 图片重洗完成后触发刷新加载
        policy.onHtmlAvailable("m1", allowsImages = true)
        val load2 = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m1", load2.mailId)
        policy.onLoadFinished(load2.token, ok = true)
        assertNull(policy.nextWork())

        // 分栏停稳后宽度改变触发重适配
        policy.onSettledWidthChanged("m1")
        val load3 = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m1", load3.mailId)
        policy.onLoadFinished(load3.token, ok = true)
        assertNull(policy.nextWork())
    }

    @Test
    fun releaseAndCacheClearResetStateCleanly() {
        val policy = ReaderWebPolicy(initialWebCreated = true)
        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)
        val load1 = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        policy.onLoadFinished(load1.token, ok = true)
        assertTrue(policy.isShowingHtml("m1"))

        // 后台/低内存释放：退回 Markdown，下次空闲重建后自动重新载入
        policy.onReleased()
        assertFalse(policy.webCreated)
        assertFalse(policy.isShowingHtml("m1"))
        assertEquals(ReaderWebPolicy.IdleWork.CreateWebView, policy.nextWork())
        policy.onCreateResult(ok = true)
        val reload = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m1", reload.mailId)
        policy.onLoadFinished(reload.token, ok = true)
        assertTrue(policy.isShowingHtml("m1"))

        // 清除缓存：WebView 仍在，已显示状态撤下，等待重新拉取 HTML
        policy.onCacheCleared()
        assertTrue(policy.webCreated)
        assertFalse(policy.isShowingHtml("m1"))
        assertNull(policy.nextWork())
    }

    @Test
    fun expectsHtmlDirectlyWhenWebViewAlreadyCreatedAndFallsBackOnFailure() {
        val policy = ReaderWebPolicy(initialWebCreated = true)
        policy.onOpen("m1", isSample = false)
        assertFalse(policy.isExpectingHtml("m1"))

        policy.onHtmlAvailable("m1", allowsImages = false)
        assertTrue(policy.isExpectingHtml("m1"))

        val load = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertTrue(policy.isExpectingHtml("m1"))

        // 渲染失败后应退出期待态，允许回退显示 Markdown
        policy.onLoadFinished(load.token, ok = false)
        assertFalse(policy.isExpectingHtml("m1"))
        assertFalse(policy.isShowingHtml("m1"))

        // 切到新邮件 m2 且 HTML 就绪时，再次直接期待 HTML
        policy.onOpen("m2", isSample = false)
        policy.onHtmlAvailable("m2", allowsImages = false)
        assertTrue(policy.isExpectingHtml("m2"))
        val load2 = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        policy.onLoadFinished(load2.token, ok = true)
        assertFalse(policy.isExpectingHtml("m2"))
        assertTrue(policy.isShowingHtml("m2"))
    }

    @Test
    fun keepsMarkdownVisibleUntilFirstFrameWhenWebViewCreatedAfterOpen() {
        val policy = ReaderWebPolicy(initialWebCreated = false)
        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)
        assertFalse(policy.isExpectingHtml("m1"))

        assertEquals(ReaderWebPolicy.IdleWork.CreateWebView, policy.nextWork())
        policy.onCreateResult(ok = true)
        // 打开时 WebView 尚未建好，建好后仍应停留在 Markdown 直到首帧完成再淡出，不闪白屏。
        assertFalse(policy.isExpectingHtml("m1"))

        val load = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertFalse(policy.isExpectingHtml("m1"))
        assertTrue(policy.onLoadFinished(load.token, ok = true) is ReaderWebPolicy.LoadOutcome.Shown)
        assertTrue(policy.isShowingHtml("m1"))
    }

    @Test
    fun imageUpgradeDuringActiveLoadDoesNotSwallowReload() {
        val policy = ReaderWebPolicy(initialWebCreated = true)
        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)

        val loadWithoutImages = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertTrue(policy.hasActiveLoad("m1"))

        // 首次加载未结束前，自动加载图片完成并更新为 allowsImages = true
        policy.onHtmlAvailable("m1", allowsImages = true)
        assertNull(policy.nextWork())

        // 无图版本首帧到达后，应继续判定仍需加载带图版本
        assertTrue(policy.onLoadFinished(loadWithoutImages.token, ok = true) is ReaderWebPolicy.LoadOutcome.Shown)
        assertTrue(policy.hasPendingImmediateLoad())

        val loadWithImages = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m1", loadWithImages.mailId)
        assertTrue(policy.onLoadFinished(loadWithImages.token, ok = true) is ReaderWebPolicy.LoadOutcome.Shown)
        assertFalse(policy.hasPendingImmediateLoad())
        assertNull(policy.nextWork())
    }

    @Test
    fun cancelledLoadAndMidLoadLayoutChangeAllowCleanRetry() {
        val policy = ReaderWebPolicy(initialWebCreated = true)
        policy.onOpen("m1", isSample = false)
        policy.onHtmlAvailable("m1", allowsImages = false)

        val first = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        policy.onLoadCancelled(first.token)
        assertFalse(policy.hasActiveLoad("m1"))

        // 取消不计为失败，下一次空闲可立刻重试
        val retry = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertEquals("m1", retry.mailId)

        // 加载中途发生栏宽/标题高度变化，完成后需再续接一次重载
        policy.onSettledWidthChanged("m1")
        assertTrue(policy.onLoadFinished(retry.token, ok = true) is ReaderWebPolicy.LoadOutcome.Shown)
        assertTrue(policy.hasPendingImmediateLoad())
        val layoutReload = policy.nextWork() as ReaderWebPolicy.IdleWork.LoadHtml
        assertTrue(policy.onLoadFinished(layoutReload.token, ok = true) is ReaderWebPolicy.LoadOutcome.Shown)
        assertNull(policy.nextWork())
    }
}
