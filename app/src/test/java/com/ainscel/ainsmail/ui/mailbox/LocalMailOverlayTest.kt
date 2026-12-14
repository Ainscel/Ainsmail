package com.ainscel.ainsmail.ui.mailbox

import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.RemoteFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMailOverlayTest {
    @Test
    fun pendingFlagsDoNotCoverEnvelopeOrDatabaseClassification() {
        val pending = linkedMapOf(
            "a" to LocalFlags(unread = false, archived = true, locallyDeleted = true),
        )
        val merged = mergeSnapshot(
            pending,
            listOf(
                mail(
                    id = "a",
                    unread = true,
                    subject = "新主题",
                    type = MailType.Important,
                    tagNames = listOf("AI"),
                ),
            ),
            emptyList(),
        )
        val row = merged.single()
        assertFalse(row.unread)
        assertTrue(row.archived)
        assertTrue(row.locallyDeleted)
        assertEquals("新主题", row.subject)
        // 未改类型与标签时，数据库里的分类与标签不被旧标记覆盖。
        assertEquals(MailType.Important, row.type)
        assertEquals(listOf("AI"), row.tagNames)
        assertEquals(setOf("a"), pending.keys)
    }

    @Test
    fun databaseTypeAndTagsOverrideOldSessionFields() {
        val previous = listOf(
            mail(
                id = "a",
                subject = "旧",
                type = MailType.Notice,
                tagNames = listOf("课程"),
                preview = "预览",
                body = "正文",
            ),
        )
        val merged = mergeSnapshot(
            linkedMapOf(),
            listOf(
                mail(
                    id = "a",
                    subject = "新主题",
                    type = MailType.Important,
                    tagNames = listOf("AI"),
                ),
            ),
            previous,
        )
        val row = merged.single()
        assertEquals("新主题", row.subject)
        assertEquals(MailType.Important, row.type)
        assertEquals(listOf("AI"), row.tagNames)
        assertEquals("预览", row.preview)
        assertEquals("正文", row.body)
    }

    @Test
    fun deletedTagInDatabaseIsNotRestoredFromPreviousSession() {
        val previous = listOf(mail(id = "a", type = MailType.Important, tagNames = listOf("AI", "同事")))
        val merged = mergeSnapshot(
            linkedMapOf(),
            listOf(mail(id = "a", type = MailType.Important, tagNames = listOf("同事"))),
            previous,
        )
        assertEquals(listOf("同事"), merged.single().tagNames)
    }

    @Test
    fun pendingTypeAndTagOverridesHoldUntilDatabaseCatchesUp() {
        val pending = linkedMapOf(
            "a" to LocalFlags(type = MailType.Notice, tagNames = listOf("账单")),
        )
        val waiting = mergeSnapshot(
            pending,
            listOf(mail(id = "a", type = null, tagNames = emptyList())),
            emptyList(),
        )
        assertEquals(MailType.Notice, waiting.single().type)
        assertEquals(listOf("账单"), waiting.single().tagNames)
        assertTrue("a" in pending)

        val caughtUp = mergeSnapshot(
            pending,
            listOf(mail(id = "a", type = MailType.Notice, tagNames = listOf("账单"))),
            waiting,
        )
        assertEquals(MailType.Notice, caughtUp.single().type)
        assertEquals(listOf("账单"), caughtUp.single().tagNames)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun failedRollbackClearsOnlyMatchingPendingFields() {
        val current = LocalFlags(type = MailType.Notice, tagNames = listOf("AI"))
        val afterStaleFailure = current.withoutMatching(LocalFlags(type = MailType.Important))
        assertEquals(MailType.Notice, afterStaleFailure.type)
        assertEquals(listOf("AI"), afterStaleFailure.tagNames)

        val afterExactFailure = current.withoutMatching(LocalFlags(type = MailType.Notice))
        assertNull(afterExactFailure.type)
        assertEquals(listOf("AI"), afterExactFailure.tagNames)
    }

    @Test
    fun databasePreviewOverridesSessionPreview() {
        val previous = listOf(mail(id = "a", preview = "旧预览", type = MailType.Notice))
        val merged = mergeSnapshot(
            linkedMapOf(),
            listOf(mail(id = "a", preview = "库里的预览", type = null, bodyReady = true)),
            previous,
        )
        val row = merged.single()
        assertEquals("库里的预览", row.preview)
        assertNull(row.type)
        assertTrue(row.bodyReady)
    }

    @Test
    fun dropsPendingMissingFromDatabase() {
        val pending = linkedMapOf(
            "gone" to LocalFlags(unread = true, archived = false, locallyDeleted = true),
        )
        val merged = mergeSnapshot(pending, listOf(mail(id = "a")), emptyList())
        assertEquals(listOf("a"), merged.map { it.id })
        assertTrue(pending.isEmpty())
    }

    @Test
    fun emptyPendingWithoutPreviousReturnsTheDatabaseList() {
        val fromDb = listOf(mail(id = "a"))
        assertSame(fromDb, mergeSnapshot(linkedMapOf(), fromDb, emptyList()))
    }

    @Test
    fun matchingSessionFieldsKeepTheDatabaseList() {
        val fromDb = listOf(mail(id = "a", type = MailType.Notice, tagNames = listOf("课程")))
        val previous = listOf(mail(id = "a", type = MailType.Notice, tagNames = listOf("课程")))
        assertSame(fromDb, mergeSnapshot(linkedMapOf(), fromDb, previous))
    }

    @Test
    fun localWriteClassificationStaysExplicit() {
        assertFalse(MailboxIntent.SetType(MailType.Notice).writesLocalMail())
        assertFalse(MailboxIntent.AddTag("课程").writesLocalMail())
        assertTrue(MailboxIntent.DeleteMail("a").writesLocalMail())
        assertTrue(MailboxIntent.ArchiveSelected.writesLocalMail())
    }
}

private fun mail(
    id: String,
    unread: Boolean = true,
    archived: Boolean = false,
    locallyDeleted: Boolean = false,
    subject: String = id,
    type: MailType? = null,
    tagNames: List<String> = emptyList(),
    preview: String = "",
    body: String = "",
    bodyReady: Boolean = false,
): Mail = Mail(
    id = id,
    accountId = "a1",
    remoteFolder = RemoteFolder.Inbox,
    archived = archived,
    locallyDeleted = locallyDeleted,
    fromName = "发件人",
    subject = subject,
    preview = preview,
    body = body,
    timeMillis = 0L,
    unread = unread,
    type = type,
    tagNames = tagNames,
    bodyReady = bodyReady,
)
