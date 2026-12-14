package com.ainscel.ainsmail.ui.mailbox

import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType

/** 这些意图会改已读、归档或本机删除，需要写回 mail_headers 的本机标记列。 */
fun MailboxIntent.writesLocalMail(): Boolean = when (this) {
    MailboxIntent.MarkVisibleRead,
    MailboxIntent.DeleteSelected,
    MailboxIntent.ArchiveSelected,
    MailboxIntent.Undo,
    -> true
    is MailboxIntent.MarkMailRead,
    is MailboxIntent.DeleteMail,
    -> true
    else -> false
}

/**
 * 已发起写库、库快照还没跟上的本机局部覆盖。
 * 只覆盖本次真正改过的字段，避免「标记已读」误盖后台写入的类型或标签。
 */
data class LocalFlags(
    val unread: Boolean? = null,
    val archived: Boolean? = null,
    val locallyDeleted: Boolean? = null,
    val type: MailType? = null,
    val tagNames: List<String>? = null,
) {
    val isEmpty: Boolean
        get() = unread == null &&
            archived == null &&
            locallyDeleted == null &&
            type == null &&
            tagNames == null

    fun mergedWith(other: LocalFlags): LocalFlags = LocalFlags(
        unread = other.unread ?: unread,
        archived = other.archived ?: archived,
        locallyDeleted = other.locallyDeleted ?: locallyDeleted,
        type = other.type ?: type,
        tagNames = other.tagNames ?: tagNames,
    )

    /** 去掉数据库已经追上的字段；返回空表示全部追上。 */
    fun remainingAgainst(mail: Mail): LocalFlags = LocalFlags(
        unread = unread?.takeIf { it != mail.unread },
        archived = archived?.takeIf { it != mail.archived },
        locallyDeleted = locallyDeleted?.takeIf { it != mail.locallyDeleted },
        type = type?.takeIf { it != mail.type },
        tagNames = tagNames?.takeIf { it != mail.tagNames },
    )

    /** 写库失败回滚时，仅清掉仍与失败期望值一致的字段，不误删后续新意图写入的覆盖。 */
    fun withoutMatching(failed: LocalFlags): LocalFlags = LocalFlags(
        unread = if (failed.unread != null && unread == failed.unread) null else unread,
        archived = if (failed.archived != null && archived == failed.archived) null else archived,
        locallyDeleted = if (failed.locallyDeleted != null && locallyDeleted == failed.locallyDeleted) {
            null
        } else {
            locallyDeleted
        },
        type = if (failed.type != null && type == failed.type) null else type,
        tagNames = if (failed.tagNames != null && tagNames == failed.tagNames) null else tagNames,
    )
}

fun Mail.localFlags(): LocalFlags = LocalFlags(
    unread = unread,
    archived = archived,
    locallyDeleted = locallyDeleted,
)

/**
 * 类型与标签已正式以本地库为 SSOT，不再从上一份内存会话抄写。
 * 预览仍优先以库为准；库为空时才沿用会话里的，避免旧空预览闪一下。
 */
private fun Mail.withSessionFields(from: Mail): Mail {
    val nextPreview = preview.ifEmpty { from.preview }
    if (nextPreview == preview && body == from.body) return this
    return copy(preview = nextPreview, body = from.body)
}

/**
 * 以库行为底。挂起改动还没追上时只覆盖对应的局部字段，已追上的字段立刻释放。
 * 会改 [pending]。没有任何字段需要覆盖或抄写时，返回 [fromDb] 原实例。
 */
fun mergeSnapshot(
    pending: MutableMap<String, LocalFlags>,
    fromDb: List<Mail>,
    previous: List<Mail>,
): List<Mail> {
    val dbIds = HashSet<String>(fromDb.size)
    for (mail in fromDb) dbIds.add(mail.id)
    pending.keys.retainAll(dbIds)
    if (pending.isEmpty() && previous.isEmpty()) return fromDb

    val previousById = HashMap<String, Mail>(previous.size)
    for (mail in previous) previousById.putIfAbsent(mail.id, mail)

    var unchanged = true
    val merged = ArrayList<Mail>(fromDb.size)
    for (mail in fromDb) {
        val prior = previousById[mail.id]
        val base = if (prior == null) mail else mail.withSessionFields(prior)
        if (base !== mail) unchanged = false
        val held = pending[mail.id]
        if (held == null) {
            merged.add(base)
        } else {
            val remaining = held.remainingAgainst(mail)
            if (remaining.isEmpty) {
                pending.remove(mail.id)
                merged.add(base)
            } else {
                pending[mail.id] = remaining
                unchanged = false
                merged.add(
                    base.copy(
                        unread = remaining.unread ?: base.unread,
                        archived = remaining.archived ?: base.archived,
                        locallyDeleted = remaining.locallyDeleted ?: base.locallyDeleted,
                        type = remaining.type ?: base.type,
                        tagNames = remaining.tagNames ?: base.tagNames,
                    ),
                )
            }
        }
    }
    return if (unchanged) fromDb else merged
}
