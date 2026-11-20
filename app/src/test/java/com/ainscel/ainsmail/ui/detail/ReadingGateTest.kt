package com.ainscel.ainsmail.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingGateTest {
    @Test
    fun openingBeforeEitherSlotCanShowStaysOnMarkdown() {
        val gate = ReadingGate()
        gate.onOpen("a")
        assertFalse(gate.showingHtml)
        assertEquals(ReadingGate.Action.Create(0), gate.nextAction())
        gate.onCreateSucceeded(0)
        assertFalse(gate.showingHtml)
        assertEquals(ReadingGate.Action.Create(1), gate.nextAction())
        gate.onCreateSucceeded(1)
        assertNull(gate.nextAction())
        assertFalse(gate.showingHtml)
    }

    @Test
    fun clearingCacheDropsTheVisibleHtmlWithoutForgettingTheSlots() {
        val gate = ReadingGate()
        gate.onOpen("a")
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        gate.requestOriginal()
        val load = gate.nextAction() as ReadingGate.Action.Load
        assertTrue(gate.onLoadStarted(load.slot, load.ticket))
        gate.onLoadFinished(load.slot, "a", ok = true)
        assertTrue(gate.showingHtml)
        gate.onCacheCleared()
        assertFalse(gate.showingHtml)
        assertNull(gate.nextAction())
        gate.onOpen("b")
        val next = gate.nextAction() as ReadingGate.Action.Load
        assertEquals("b", next.mailId)
    }

    @Test
    fun switchingAfterBothSlotsExistSchedulesTheNewMail() {
        val gate = ReadingGate()
        gate.onOpen("a")
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        assertFalse(gate.showingHtml)
        gate.onOpen("b")
        val load = gate.nextAction() as ReadingGate.Action.Load
        assertEquals(0, load.slot)
        assertEquals("b", load.mailId)
        assertTrue(gate.onLoadStarted(0, load.ticket))
        assertEquals(ReadingGate.LoadResult.Shown, gate.onLoadFinished(0, "b", ok = true))
        assertEquals(0, gate.frontSlot)
    }

    @Test
    fun switchingWhileHtmlDropsTheFrontAndLoadsImmediately() {
        val gate = shown("a")
        gate.onOpen("b")
        assertNull(gate.frontSlot)
        assertEquals("b", gate.pendingMailId)
        assertTrue(gate.pendingImmediateLoad())
        val load = gate.nextAction() as ReadingGate.Action.Load
        assertEquals(1, load.slot)
        assertEquals("b", load.mailId)
        assertTrue(gate.onLoadStarted(1, load.ticket))
        assertEquals(ReadingGate.LoadResult.Shown, gate.onLoadFinished(1, "b", ok = true))
        assertEquals(1, gate.frontSlot)
        assertFalse(gate.pendingImmediateLoad())
    }

    @Test
    fun switchingAgainBeforeLoadFinishesRetargetsTheHiddenSlot() {
        val gate = shown("a")
        gate.onOpen("b")
        val loadB = gate.nextAction() as ReadingGate.Action.Load
        assertTrue(gate.onLoadStarted(loadB.slot, loadB.ticket))
        gate.onOpen("c")
        assertNull(gate.frontSlot)
        assertEquals("c", gate.pendingMailId)
        assertEquals(ReadingGate.LoadResult.Ignored, gate.onLoadFinished(loadB.slot, "b", ok = true))
        assertNull(gate.frontSlot)
        val loadC = gate.nextAction() as ReadingGate.Action.Load
        assertEquals(loadB.slot, loadC.slot)
        assertEquals("c", loadC.mailId)
        assertTrue(gate.pendingImmediateLoad())
    }

    @Test
    fun originalLayoutLoadWaitsForAnIdleWindow() {
        val gate = ReadingGate()
        gate.onOpen("a")
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        assertEquals(ReadingGate.Original.Busy, gate.requestOriginal())
        assertFalse(gate.pendingImmediateLoad())
    }

    @Test
    fun slotThatAlreadyHasTheMailSwitchesWithoutLoading() {
        val gate = shown("a")
        val loadB = gate.nextActionAfterOpen("b")
        assertTrue(gate.onLoadStarted(loadB.slot, loadB.ticket))
        gate.onLoadFinished(loadB.slot, "b", ok = true)
        gate.onOpen("a")
        assertEquals(0, gate.frontSlot)
        assertNull(gate.nextAction())
    }

    @Test
    fun originalLayoutShowsAfterTheIdleLoad() {
        val gate = ReadingGate()
        gate.onOpen("a")
        assertEquals(ReadingGate.Original.Busy, gate.requestOriginal())
        assertEquals(ReadingGate.Original.Ignored, gate.requestOriginal())
        assertTrue(gate.isOriginalBusy)
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        val load = gate.nextAction() as ReadingGate.Action.Load
        assertEquals(0, load.slot)
        assertTrue(gate.onLoadStarted(0, load.ticket))
        assertEquals(ReadingGate.LoadResult.Shown, gate.onLoadFinished(0, "a", ok = true))
        assertEquals(0, gate.frontSlot)
        assertFalse(gate.isOriginalBusy)
    }

    @Test
    fun originalLayoutFailureStaysOnMarkdown() {
        val gate = ReadingGate()
        gate.onOpen("a")
        gate.requestOriginal()
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        val load = gate.nextAction() as ReadingGate.Action.Load
        assertTrue(gate.onLoadStarted(0, load.ticket))
        assertEquals(ReadingGate.LoadResult.OriginalFailed, gate.onLoadFinished(0, "a", ok = false))
        assertNull(gate.frontSlot)
        assertFalse(gate.isOriginalBusy)
        assertNull(gate.nextAction())
    }

    @Test
    fun releasePinsTheOpenMailBackToMarkdown() {
        val gate = shown("a")
        gate.onReleased()
        assertNull(gate.frontSlot)
        assertFalse(gate.isOriginalBusy)
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        assertNull(gate.nextAction())
        assertFalse(gate.showingHtml)
    }

    private fun shown(id: String): ReadingGate {
        val gate = ReadingGate()
        gate.onOpen(id)
        gate.requestOriginal()
        gate.onCreateSucceeded(0)
        gate.onCreateSucceeded(1)
        val load = gate.nextAction() as ReadingGate.Action.Load
        check(gate.onLoadStarted(load.slot, load.ticket))
        check(gate.onLoadFinished(load.slot, id, ok = true) == ReadingGate.LoadResult.Shown)
        return gate
    }

    private fun ReadingGate.nextActionAfterOpen(id: String): ReadingGate.Action.Load {
        onOpen(id)
        return nextAction() as ReadingGate.Action.Load
    }
}
