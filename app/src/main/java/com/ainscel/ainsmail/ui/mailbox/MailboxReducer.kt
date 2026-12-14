package com.ainscel.ainsmail.ui.mailbox

import com.ainscel.ainsmail.model.Account
import com.ainscel.ainsmail.model.BatchTagPlan
import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.MailboxScope
import com.ainscel.ainsmail.model.ReadFilter
import com.ainscel.ainsmail.model.Section
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagTargetInput
import com.ainscel.ainsmail.model.inScope
import com.ainscel.ainsmail.model.inSection
import com.ainscel.ainsmail.model.normalizeTagKey
import com.ainscel.ainsmail.model.planBatchTagAddition

/** 意图的唯一入口。调用方负责在返回之后发布一次投影。 */
fun reduce(
    session: MailboxSession,
    intent: MailboxIntent,
    noticeId: Long,
    nowMillis: Long = System.currentTimeMillis(),
): ReduceOutcome {
    return when (intent) {
        is MailboxIntent.SelectScope -> {
            if (session.scope == intent.scope) {
                ReduceOutcome(session)
            } else {
                ReduceOutcome(session.copy(scope = intent.scope).clearSelection())
            }
        }
        is MailboxIntent.SelectSection -> {
            if (session.section == intent.section) {
                ReduceOutcome(session)
            } else {
                ReduceOutcome(session.copy(section = intent.section).clearSelection())
            }
        }
        is MailboxIntent.SetReadFilter -> ReduceOutcome(
            session.copy(readFilter = intent.filter).keepVisibleSelection(),
        )
        is MailboxIntent.ToggleTagFilter -> {
            val key = normalizeTagKey(intent.name)
            if (key.isEmpty()) {
                ReduceOutcome(session)
            } else {
                val existing = session.selectedTags.find { normalizeTagKey(it) == key }
                val next = if (existing != null) {
                    session.selectedTags - existing
                } else {
                    session.selectedTags + session.catalog.canonicalName(intent.name)
                }
                ReduceOutcome(session.copy(selectedTags = next).keepVisibleSelection())
            }
        }
        is MailboxIntent.SetTypeFilter -> ReduceOutcome(
            session.copy(typeFilter = intent.type).keepVisibleSelection(),
        )
        MailboxIntent.EnterMultiSelect -> {
            ReduceOutcome(session.copy(multiSelect = true, selectedIds = emptySet()))
        }
        MailboxIntent.ExitMultiSelect -> ReduceOutcome(session.clearSelection())
        is MailboxIntent.ToggleSelected -> {
            val next = if (intent.id in session.selectedIds) {
                session.selectedIds - intent.id
            } else {
                session.selectedIds + intent.id
            }
            ReduceOutcome(session.copy(selectedIds = next))
        }
        is MailboxIntent.MarkMailRead -> ReduceOutcome(session.markMailRead(intent.id))
        MailboxIntent.MarkVisibleRead -> ReduceOutcome(session.markVisibleRead())
        MailboxIntent.DeleteSelected -> ReduceOutcome(session.delete(session.selectedIds, noticeId))
        is MailboxIntent.DeleteMail -> ReduceOutcome(session.delete(setOf(intent.id), noticeId))
        MailboxIntent.ArchiveSelected -> ReduceOutcome(session.archive(session.selectedIds, noticeId))
        is MailboxIntent.SetType -> ReduceOutcome(session.setType(intent.type))
        is MailboxIntent.AddTag -> addTag(session, intent.name, nowMillis)
        is MailboxIntent.ConsumeNotice -> {
            if (session.notice?.id == intent.id) {
                ReduceOutcome(session.copy(notice = null))
            } else {
                ReduceOutcome(session)
            }
        }
        MailboxIntent.Undo -> ReduceOutcome(session.restoreUndo())
        is MailboxIntent.UseRealAccounts -> ReduceOutcome(
            session.copy(
                accounts = intent.accounts,
                mails = emptyList(),
                catalog = TagCatalog(emptyList()),
                scope = retainedScope(session.scope, intent.accounts),
                readFilter = ReadFilter.Any,
                selectedTags = emptySet(),
                typeFilter = null,
                undo = null,
                notice = null,
                reauthAccountIds = emptySet(),
            ).clearSelection(),
        )
        is MailboxIntent.ReplaceAccounts -> {
            val scope = retainedScope(session.scope, intent.accounts)
            val ids = intent.accounts.map { it.id }.toSet()
            val next = session.copy(
                accounts = intent.accounts,
                scope = scope,
                reauthAccountIds = session.reauthAccountIds.intersect(ids),
            ).let { if (it.scope == session.scope) it else it.clearSelection() }
            if (next == session) ReduceOutcome(session) else ReduceOutcome(next)
        }
        is MailboxIntent.RestoreSamples -> ReduceOutcome(
            session.copy(
                accounts = intent.accounts,
                mails = intent.mails,
                catalog = intent.catalog,
                scope = MailboxScope.All,
                undo = null,
                notice = null,
                reauthAccountIds = emptySet(),
            ).clearSelection(),
        )
        is MailboxIntent.ReplaceMails -> {
            if (session.mails == intent.mails) {
                ReduceOutcome(session)
            } else {
                val ids = HashSet<String>(intent.mails.size)
                for (mail in intent.mails) ids.add(mail.id)
                val selected = session.selectedIds.filter { it in ids }.toSet()
                val undo = session.undo?.takeIf { record ->
                    record.placements.keys.all { it in ids }
                }
                ReduceOutcome(
                    session.copy(
                        mails = intent.mails,
                        selectedIds = selected,
                        multiSelect = session.multiSelect && selected.isNotEmpty(),
                        undo = undo,
                    ),
                )
            }
        }
        is MailboxIntent.ReplaceCatalog -> {
            if (session.catalog == intent.catalog) {
                ReduceOutcome(session)
            } else {
                val keptTags = if (session.selectedTags.isEmpty()) {
                    session.selectedTags
                } else {
                    session.selectedTags.mapNotNullTo(LinkedHashSet()) { tag ->
                        intent.catalog.find(tag)?.name
                    }
                }
                ReduceOutcome(
                    session.copy(
                        catalog = intent.catalog,
                        selectedTags = keptTags,
                    ).keepVisibleSelection(),
                )
            }
        }
        is MailboxIntent.ReportNeedsReauth -> ReduceOutcome(
            session.copy(
                notice = Notice.NeedsReauth(noticeId, intent.accountId),
                reauthAccountIds = session.reauthAccountIds + intent.accountId,
            ),
        )
        is MailboxIntent.ClearReauth -> {
            if (intent.accountId !in session.reauthAccountIds) {
                ReduceOutcome(session)
            } else {
                ReduceOutcome(
                    session.copy(reauthAccountIds = session.reauthAccountIds - intent.accountId),
                )
            }
        }
        MailboxIntent.ReportSyncFailed -> ReduceOutcome(
            session.copy(notice = Notice.SyncFailed(noticeId)),
        )
        is MailboxIntent.ReportClassificationHalted -> ReduceOutcome(
            session.copy(notice = Notice.ClassificationHalted(noticeId, intent.reason)),
        )
    }
}

private fun retainedScope(scope: MailboxScope, accounts: List<Account>): MailboxScope = when (scope) {
    MailboxScope.All -> scope
    is MailboxScope.Account -> if (accounts.any { it.id == scope.id }) scope else MailboxScope.All
}

/** 当前范围和板块里的信，不含已读、类型、标签筛选。 */
fun MailboxSession.mailsInSection(): List<Mail> =
    mails.filter { it.inScope(scope) && it.inSection(section) }

internal fun MailboxSession.selectedTagKeys(): Set<String> {
    if (selectedTags.isEmpty()) return emptySet()
    val keys = HashSet<String>(selectedTags.size * 2)
    for (tag in selectedTags) {
        val key = normalizeTagKey(tag)
        if (key.isNotEmpty()) keys.add(key)
    }
    return keys
}

fun MailboxSession.visibleMails(): List<Mail> {
    val tagKeys = selectedTagKeys()
    val visible = ArrayList<Mail>()
    for (mail in mails) {
        if (mail.inScope(scope) && mail.inSection(section) && matchesFilters(mail, tagKeys)) visible.add(mail)
    }
    return visible
}

internal fun MailboxSession.matchesFilters(
    mail: Mail,
    selectedTagKeys: Set<String> = selectedTagKeys(),
): Boolean {
    val readOk = when (readFilter) {
        ReadFilter.Any -> true
        ReadFilter.Read -> !mail.unread
        ReadFilter.Unread -> mail.unread
    }
    val typeOk = section != Section.Inbox || typeFilter == null || mail.type == typeFilter
    val tagOk = selectedTagKeys.isEmpty() || mail.tagNames.any { normalizeTagKey(it) in selectedTagKeys }
    return readOk && typeOk && tagOk
}

private fun MailboxSession.clearSelection(): MailboxSession =
    copy(multiSelect = false, selectedIds = emptySet())

/** 筛选变了之后，多选只留下还看得到的信。多选模式本身保留。 */
private fun MailboxSession.keepVisibleSelection(): MailboxSession {
    if (!multiSelect || selectedIds.isEmpty()) return this
    val visibleIds = HashSet<String>()
    for (mail in visibleMails()) visibleIds.add(mail.id)
    val next = selectedIds.intersect(visibleIds)
    return if (next == selectedIds) this else copy(selectedIds = next)
}

private fun MailboxSession.markMailRead(id: String): MailboxSession {
    val index = mails.indexOfFirst { it.id == id }
    if (index < 0 || !mails[index].unread) return this
    val updated = mails.toMutableList()
    updated[index] = mails[index].copy(unread = false)
    return copy(mails = updated)
}

private fun MailboxSession.markVisibleRead(): MailboxSession {
    val unreadIds = visibleMails().filter { it.unread }.map { it.id }.toSet()
    if (unreadIds.isEmpty()) return this
    return copy(mails = mails.map { if (it.id in unreadIds) it.copy(unread = false) else it })
}

private fun MailboxSession.setType(type: MailType): MailboxSession {
    return copy(
        mails = mails.map { if (it.id in selectedIds) it.copy(type = type) else it },
    ).clearSelection()
}

private fun MailboxSession.delete(ids: Set<String>, noticeId: Long): MailboxSession {
    return relocate(ids, Notice.Deleted(noticeId)) { mail ->
        mail.copy(locallyDeleted = true, archived = false)
    }
}

private fun MailboxSession.archive(ids: Set<String>, noticeId: Long): MailboxSession {
    return relocate(ids, Notice.Archived(noticeId)) { mail ->
        mail.copy(archived = true)
    }
}

private fun MailboxSession.relocate(
    ids: Set<String>,
    notice: Notice,
    transform: (Mail) -> Mail,
): MailboxSession {
    if (ids.isEmpty()) return this
    val previous = linkedMapOf<String, MailPlacement>()
    val updated = mails.map { mail ->
        if (mail.id !in ids) {
            mail
        } else {
            previous[mail.id] = MailPlacement(mail.remoteFolder, mail.archived, mail.locallyDeleted)
            transform(mail)
        }
    }
    if (previous.isEmpty()) return this
    return copy(
        mails = updated,
        undo = UndoRecord(previous.toMap()),
        notice = notice,
    ).clearSelection()
}

private fun MailboxSession.restoreUndo(): MailboxSession {
    val record = undo ?: return this
    val restored = mails.map { mail ->
        val placement = record.placements[mail.id] ?: return@map mail
        mail.copy(
            remoteFolder = placement.remoteFolder,
            archived = placement.archived,
            locallyDeleted = placement.locallyDeleted,
        )
    }
    return copy(mails = restored, undo = null, notice = null)
}

private fun addTag(
    session: MailboxSession,
    name: String,
    nowMillis: Long,
): ReduceOutcome {
    val targets = session.mails.mapNotNull { mail ->
        if (mail.id !in session.selectedIds) {
            null
        } else {
            TagTargetInput(id = mail.id, type = mail.type, tagNames = mail.tagNames)
        }
    }
    return when (val plan = planBatchTagAddition(session.catalog, targets, name, nowMillis)) {
        BatchTagPlan.Blank -> ReduceOutcome(session, AddTagResult.Blank)
        BatchTagPlan.EmptyTargets -> ReduceOutcome(session.clearSelection(), AddTagResult.Added)
        BatchTagPlan.NeedsType -> ReduceOutcome(session, AddTagResult.NeedsType)
        BatchTagPlan.AtLimit -> ReduceOutcome(session, AddTagResult.AtLimit)
        BatchTagPlan.MixedTypes -> ReduceOutcome(session, AddTagResult.MixedTypes)
        BatchTagPlan.AlreadyTagged -> ReduceOutcome(session.clearSelection(), AddTagResult.Added)
        is BatchTagPlan.Ready -> {
            val updated = session.mails.map { mail ->
                val nextTags = plan.updatedTagsById[mail.id] ?: return@map mail
                mail.copy(tagNames = nextTags)
            }
            ReduceOutcome(
                session.copy(mails = updated, catalog = plan.catalog).clearSelection(),
                AddTagResult.Added,
            )
        }
    }
}
