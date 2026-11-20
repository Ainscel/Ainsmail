package com.ainscel.ainsmail.ui.detail

/**
 * 两份正文槽谁在前面、下一次空闲该做哪一件。
 * 这里没有 WebView。创建和载入由界面在空闲窗口里各做一次。
 */
class ReadingGate {
    data class Slot(
        val created: Boolean = false,
        val mailId: String? = null,
        val loading: Boolean = false,
    )

    data class Pending(
        val mailId: String,
        val force: Boolean,
        val ticket: Int,
        val immediate: Boolean = false,
    )

    sealed interface Action {
        data class Create(val slot: Int) : Action
        data class Load(val slot: Int, val mailId: String, val ticket: Int) : Action
    }

    enum class Original { Shown, Busy, Ignored }
    enum class LoadResult { Shown, OriginalFailed, Ignored }

    private val slots = arrayOf(Slot(), Slot())
    private val startedTicket = intArrayOf(-1, -1)
    private var openId: String? = null
    private var front: Int? = null
    private var pinned = false
    private var originalBusy = false
    private var pending: Pending? = null
    private var tickets = 0
    /** 当前没有网页在前时，下一封载进这一槽，避免盖掉刚撤下的那一份。 */
    private var loadSlot = 0

    val frontSlot: Int? get() = front
    val isOriginalBusy: Boolean get() = originalBusy
    val showingHtml: Boolean get() = front != null
    val pendingMailId: String? get() = pending?.mailId

    /**
     * 用户刚打开的这一封，两个槽都已经在，下一件就是载入。
     * 创建槽、原版式和图片的预载不走这条，那些仍等空闲窗口。
     */
    fun pendingImmediateLoad(): Boolean {
        val target = pending ?: return false
        return target.immediate && bothCreated()
    }

    /**
     * 打开一封。槽里已经有它就直接换上。
     * 还没有时先撤下当前网页，这封的文字马上出来，网页等隐藏槽载完再换。
     * 两份都还没建好才钉在 Markdown。
     */
    fun onOpen(id: String) {
        if (openId == id) return
        openId = id
        val ready = readySlot(id)
        if (ready != null) {
            show(ready)
            return
        }
        if (front != null || bothCreated()) {
            pinned = false
            originalBusy = false
            front?.let { loadSlot = 1 - it }
            front = null
            pending = Pending(id, force = false, ticket = ++tickets, immediate = true)
        } else {
            pinned = true
            originalBusy = false
            pending = null
        }
    }

    /**
     * 点了原版式。能显示就立刻换上。
     * 否则只记进行中，创建和载入仍等空闲窗口。
     */
    fun requestOriginal(): Original {
        val id = openId ?: return Original.Ignored
        if (originalBusy) return Original.Ignored
        val ready = readySlot(id)
        if (ready != null) {
            show(ready)
            return Original.Shown
        }
        originalBusy = true
        pending = Pending(id, force = false, ticket = ++tickets)
        return Original.Busy
    }

    /** 这封的文件已经带上图片。正在看 WebView，或原版式还在进行时，等空闲再载隐藏槽。 */
    fun onImagesReady(id: String) {
        if (openId != id) return
        if (front == null && !originalBusy) return
        pending = Pending(id, force = true, ticket = ++tickets)
    }

    /** 每个空闲窗口调用一次。还没建满两个时只新建，建满才载隐藏的那份。 */
    fun nextAction(): Action? {
        val missing = slots.indexOfFirst { !it.created }
        if (missing >= 0) return Action.Create(missing)
        val target = pending ?: return null
        val slot = hiddenSlot()
        if (slots[slot].loading) return null
        if (!target.force && slots[slot].mailId == target.mailId) {
            show(slot)
            return null
        }
        return Action.Load(slot, target.mailId, target.ticket)
    }

    fun onCreateSucceeded(slot: Int) {
        if (slots[slot].created) return
        slots[slot] = slots[slot].copy(created = true)
    }

    /** 票号已经过期就不要再载，调用方等下一次空闲。 */
    fun onLoadStarted(slot: Int, ticket: Int): Boolean {
        val target = pending
        if (!slots[slot].created || target == null || target.ticket != ticket) return false
        startedTicket[slot] = ticket
        slots[slot] = slots[slot].copy(loading = true)
        return true
    }

    fun onLoadFinished(slot: Int, mailId: String, ok: Boolean): LoadResult {
        if (!slots[slot].created) return LoadResult.Ignored
        val ticket = startedTicket[slot]
        startedTicket[slot] = -1
        slots[slot] = slots[slot].copy(
            loading = false,
            mailId = if (ok) mailId else slots[slot].mailId,
        )
        val target = pending
        if (target == null || target.ticket != ticket || target.mailId != mailId) {
            return LoadResult.Ignored
        }
        if (!ok) {
            if (originalBusy) {
                originalBusy = false
                pending = null
                return LoadResult.OriginalFailed
            }
            return LoadResult.Ignored
        }
        if (pinned && !originalBusy) return LoadResult.Ignored
        show(slot)
        return LoadResult.Shown
    }

    /**
     * 正文文件已经删掉。两份实例还在，但槽里记的那封作废。
     * 正显示的原版式先撤下，避免继续画已经删除的内容。
     */
    fun onCacheCleared() {
        slots[0] = slots[0].copy(mailId = null, loading = false)
        slots[1] = slots[1].copy(mailId = null, loading = false)
        startedTicket[0] = -1
        startedTicket[1] = -1
        front = null
        pending = null
        originalBusy = false
        loadSlot = 0
    }

    /** 两份一起丢掉。正开着的那封回到 Markdown，空闲重建也不会自动换上。 */
    fun onReleased() {
        slots[0] = Slot()
        slots[1] = Slot()
        startedTicket[0] = -1
        startedTicket[1] = -1
        front = null
        pending = null
        originalBusy = false
        loadSlot = 0
        if (openId != null) pinned = true
    }

    private fun bothCreated(): Boolean = slots.all { it.created }

    private fun readySlot(id: String): Int? {
        val index = slots.indexOfFirst { it.created && !it.loading && it.mailId == id }
        return index.takeIf { it >= 0 }
    }

    private fun hiddenSlot(): Int = front?.let { 1 - it } ?: loadSlot

    private fun show(slot: Int) {
        front = slot
        pinned = false
        originalBusy = false
        pending = null
    }
}
