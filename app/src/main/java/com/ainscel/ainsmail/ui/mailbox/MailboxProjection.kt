package com.ainscel.ainsmail.ui.mailbox

import com.ainscel.ainsmail.model.Account
import com.ainscel.ainsmail.model.AccountBadgeStyle
import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.MailboxScope
import com.ainscel.ainsmail.model.RemoteFolder
import com.ainscel.ainsmail.model.Section
import com.ainscel.ainsmail.model.WeekDateStyle
import com.ainscel.ainsmail.model.inScope
import com.ainscel.ainsmail.model.inSection
import com.ainscel.ainsmail.model.TagCatalog
import com.ainscel.ainsmail.model.TagPool
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class MailboxProjection(
    val chrome: MailboxChrome,
    val list: MailboxList,
)

/** 条目内容没变时沿用上一份。勾选不在里面。 */
class ListReuse(
    val entries: List<MailListEntry>,
    val sectionMailIds: Set<String>,
    val tagGroups: List<TagGroupUi>,
)

/**
 * 同一分钟里，信件、目录、账号、范围、板块和筛选都没变，列表条目就可以复用。
 * 行上的时间文字和时间分隔都只跟「现在」是否还在同一分钟有关，勾选不算。
 */
fun rowsReusable(
    previous: MailboxSession,
    next: MailboxSession,
    previousMinute: Long,
    now: Long,
): Boolean {
    return previousMinute == now / 60_000L &&
        previous.mails === next.mails &&
        previous.catalog == next.catalog &&
        previous.accounts == next.accounts &&
        previous.scope == next.scope &&
        previous.section == next.section &&
        previous.readFilter == next.readFilter &&
        previous.selectedTags == next.selectedTags &&
        previous.typeFilter == next.typeFilter
}

/**
 * [previousAccounts] 的 id 和名字都没变时沿用那一份。
 * 根界面拿着同一个列表实例，账号没变就不会因为列表刷新去重组头像列。
 */
fun project(
    session: MailboxSession,
    now: Long,
    previousAccounts: List<AccountUi> = emptyList(),
    reuse: ListReuse? = null,
    badgeStyle: AccountBadgeStyle = AccountBadgeStyle.EveryRow,
    weekDate: WeekDateStyle = WeekDateStyle.Date,
    zone: ZoneId = ZoneId.systemDefault(),
    showClassifyingEnabled: Boolean = true,
    parkedClassifyingIds: Set<String> = emptySet(),
    autoClassifyLimit: Int = 0,
): MailboxProjection {
    val sectionMailIds: Set<String>
    val entries: List<MailListEntry>
    val groups: List<TagGroupUi>
    if (reuse != null) {
        sectionMailIds = reuse.sectionMailIds
        entries = reuse.entries
        groups = reuse.tagGroups
    } else {
        val built = scanRows(
            session = session,
            now = now,
            badgeStyle = badgeStyle,
            weekDate = weekDate,
            zone = zone,
            showClassifyingEnabled = showClassifyingEnabled,
            parkedClassifyingIds = parkedClassifyingIds,
            autoClassifyLimit = autoClassifyLimit,
        )
        sectionMailIds = built.sectionMailIds
        entries = built.entries
        groups = tagGroups(session)
    }
    return MailboxProjection(
        chrome = MailboxChrome(
            scope = session.scope,
            selectedAccountName = selectedAccountName(session),
            section = session.section,
            sectionMailIds = sectionMailIds,
            accounts = accountUi(session, previousAccounts),
            notice = session.notice,
        ),
        list = MailboxList(
            readFilter = session.readFilter,
            selectedTagNames = session.selectedTags,
            typeFilter = session.typeFilter,
            multiSelect = session.multiSelect,
            selectedIds = session.selectedIds,
            tagGroups = groups,
            entries = entries,
        ),
    )
}

private class ScannedRows(
    val sectionMailIds: Set<String>,
    val entries: List<MailListEntry>,
)

/** 全部邮件只扫一遍：板块 id、时间分隔和可见行一起收齐。 */
private fun scanRows(
    session: MailboxSession,
    now: Long,
    badgeStyle: AccountBadgeStyle,
    weekDate: WeekDateStyle,
    zone: ZoneId,
    showClassifyingEnabled: Boolean,
    parkedClassifyingIds: Set<String>,
    autoClassifyLimit: Int,
): ScannedRows {
    val showAccount = session.scope is MailboxScope.All
    val sectionMailIds = HashSet<String>()
    val visible = ArrayList<Mail>()
    val tagKeys = session.selectedTagKeys()
    val needClassifyingWindow = showClassifyingEnabled &&
        session.section == Section.Inbox &&
        session.typeFilter == null &&
        autoClassifyLimit > 0
    val inboxWindowCandidates = if (needClassifyingWindow) ArrayList<Mail>() else null
    var inboxSortedDesc = true
    var prevInboxTime = Long.MAX_VALUE
    for (mail in session.mails) {
        if (inboxWindowCandidates != null &&
            mail.remoteFolder == RemoteFolder.Inbox &&
            !mail.locallyDeleted
        ) {
            if (mail.timeMillis > prevInboxTime) inboxSortedDesc = false
            prevInboxTime = mail.timeMillis
            inboxWindowCandidates.add(mail)
        }
        if (!mail.inScope(session.scope) || !mail.inSection(session.section)) continue
        sectionMailIds.add(mail.id)
        if (session.matchesFilters(mail, tagKeys)) visible.add(mail)
    }
    if (visible.size > 1) visible.sortByDescending { it.timeMillis }
    val classifyingWindowIds = buildClassifyingWindowIds(
        inboxAll = inboxWindowCandidates,
        alreadySortedDesc = inboxSortedDesc,
        autoClassifyLimit = autoClassifyLimit,
    )
    val accountsById = HashMap<String, Account>(session.accounts.size)
    for (account in session.accounts) accountsById.putIfAbsent(account.id, account)
    val entries = ArrayList<MailListEntry>(visible.size * 2)
    var previousBucket: TimeBucket? = null
    var previousAccountId: String? = null
    var previousFromName: String? = null
    for (mail in visible) {
        val bucket = timeBucket(mail.timeMillis, now, zone)
        if (bucket != previousBucket) {
            if (bucket != null) entries.add(MailListEntry.TimeDivider(bucket))
            previousBucket = bucket
        }
        val showBadge = showAccount && when (badgeStyle) {
            AccountBadgeStyle.EveryRow -> true
            AccountBadgeStyle.FirstOfRun -> mail.accountId != previousAccountId
            AccountBadgeStyle.SameSender ->
                mail.accountId != previousAccountId || mail.fromName != previousFromName
        }
        entries.add(
            MailListEntry.Row(
                toRow(
                    session = session,
                    mail = mail,
                    now = now,
                    zone = zone,
                    weekDate = weekDate,
                    showAccountBadge = showBadge,
                    accountsById = accountsById,
                    showClassifyingEnabled = showClassifyingEnabled,
                    parkedClassifyingIds = parkedClassifyingIds,
                    classifyingWindowIds = classifyingWindowIds,
                ),
            ),
        )
        previousAccountId = mail.accountId
        previousFromName = mail.fromName
    }
    return ScannedRows(sectionMailIds, entries)
}

/**
 * 与数据库 `unclassifiedInboxHeadersInWindow` 同口径：
 * 若设置了最新 N 封自动解析上限且当前收件箱（含已归档）未删邮件超过 N 封，仅前 N 封允许显示「分类中」。
 * 源列表已降序时直接取前 N 个 id，跳过 O(N log N) 排序；返回 null 表示不限制窗口。
 */
private fun buildClassifyingWindowIds(
    inboxAll: ArrayList<Mail>?,
    alreadySortedDesc: Boolean,
    autoClassifyLimit: Int,
): Set<String>? {
    if (inboxAll == null || autoClassifyLimit <= 0 || inboxAll.size <= autoClassifyLimit) return null
    if (!alreadySortedDesc) {
        inboxAll.sortByDescending { it.timeMillis }
    }
    val allowed = HashSet<String>(autoClassifyLimit * 2)
    for (i in 0 until autoClassifyLimit) {
        allowed.add(inboxAll[i].id)
    }
    return allowed
}

/** 按导航给出的 id 取正文信头展示。打开哪封信不写进会话，这里也不读列表行。 */
fun MailboxSession.detailOf(
    id: String,
    now: Long,
    weekDate: WeekDateStyle = WeekDateStyle.Date,
    isSample: Boolean = false,
): MailDetailUi? {
    val mail = mails.find { it.id == id } ?: return null
    val accountName = accounts.find { it.id == mail.accountId }?.name.orEmpty()
    return MailDetailUi(
        subject = mail.subject,
        fromName = mail.fromName,
        metaLine = "$accountName · ${formatMailTime(mail.timeMillis, now, weekDate = weekDate)}",
        isSample = isSample,
        sampleBody = if (isSample) mail.body else null,
    )
}

fun MailboxSession.subjectOf(id: String): String? = mails.find { it.id == id }?.subject

private fun accountUi(session: MailboxSession, previous: List<AccountUi>): List<AccountUi> {
    val accounts = session.accounts
    val unchanged = previous.size == accounts.size && previous.indices.all { index ->
        val account = accounts[index]
        val ui = previous[index]
        ui.id == account.id && ui.name == account.name && ui.avatarFile == account.avatarFile
    }
    if (unchanged) return previous
    return accounts.map { account ->
        AccountUi(
            id = account.id,
            name = account.name,
            label = avatarLabel(account.name),
            hue = avatarHue(account.name),
            avatarFile = account.avatarFile,
        )
    }
}

private fun selectedAccountName(session: MailboxSession): String? = when (val scope = session.scope) {
    MailboxScope.All -> null
    is MailboxScope.Account -> session.accounts.find { it.id == scope.id }?.name
}

private fun toRow(
    session: MailboxSession,
    mail: Mail,
    now: Long,
    zone: ZoneId,
    weekDate: WeekDateStyle,
    showAccountBadge: Boolean,
    accountsById: Map<String, Account>,
    showClassifyingEnabled: Boolean,
    parkedClassifyingIds: Set<String>,
    classifyingWindowIds: Set<String>?,
): MailRowUi {
    val account = accountsById[mail.accountId]
    return MailRowUi(
        id = mail.id,
        fromName = mail.fromName,
        subject = mail.subject,
        preview = mail.preview,
        timeLabel = formatMailTime(mail.timeMillis, now, zone, weekDate),
        unread = mail.unread,
        accountName = if (showAccountBadge) account?.name else null,
        senderLabel = avatarLabel(mail.fromName),
        senderHue = avatarHue(mail.fromName),
        accountLabel = account?.let { avatarLabel(it.name) }.orEmpty(),
        accountHue = account?.let { avatarHue(it.name) } ?: 0f,
        accountAvatar = if (showAccountBadge) account?.avatarFile else null,
        tags = projectRowTags(mail.tagNames, session.catalog),
        showClassifying = showClassifyingEnabled &&
            session.section == Section.Inbox &&
            session.typeFilter == null &&
            mail.type == null &&
            mail.id !in parkedClassifyingIds &&
            (classifyingWindowIds == null || mail.id in classifyingWindowIds),
    )
}

/**
 * 左对齐标签行按池优先级从左到右排列：活跃 → 陈旧 → 待定；
 * 同池内保持原顺序。
 */
private fun projectRowTags(tagNames: List<String>, catalog: TagCatalog): List<TagChipUi> {
    if (tagNames.isEmpty()) return emptyList()
    if (tagNames.size == 1) {
        val name = tagNames[0]
        return listOf(TagChipUi(name, catalog.poolOf(name) ?: TagPool.Pending))
    }
    return tagNames
        .map { name -> TagChipUi(name, catalog.poolOf(name) ?: TagPool.Pending) }
        .sortedBy { it.pool.ordinal }
}

private fun tagGroups(session: MailboxSession): List<TagGroupUi> {
    val grouped = linkedMapOf<Pair<TagPool, MailType>, MutableList<String>>()
    session.catalog.words.forEach { word ->
        grouped.getOrPut(word.pool to word.type) { mutableListOf() }.add(word.name)
    }
    return grouped.map { (key, names) ->
        TagGroupUi(pool = key.first, type = key.second, names = names.toList())
    }.sortedWith(compareBy({ it.pool.ordinal }, { it.type.ordinal }))
}

/** 名称哈希映射到稳重的色相，避免每一行都是荧光色。 */
fun avatarHue(name: String): Float = ((name.hashCode() and 0x7fffffff) % 360).toFloat()

/** 中文取前两个字，拉丁字母取前两个字母。空白不算。 */
fun avatarLabel(name: String): String = name.filter { !it.isWhitespace() }.take(2)

/** 把绝对时刻格式化成设备时区里的本地时间。今天只显示时分，相对模式下昨天、前天显示称呼，更早显示月日。 */
fun formatMailTime(
    epochMillis: Long,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    weekDate: WeekDateStyle = WeekDateStyle.Date,
): String {
    val moment = Instant.ofEpochMilli(epochMillis).atZone(zone)
    val mailDate = moment.toLocalDate()
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    if (mailDate == today) return "%02d:%02d".format(moment.hour, moment.minute)
    if (weekDate == WeekDateStyle.Relative) {
        relativeDateLabel(mailDate, today)?.let { return it }
    }
    return "${moment.monthValue}月${moment.dayOfMonth}日"
}

/** 昨天与前天显示相对称呼（即使跨月或跨年），其余日期显示月日。 */
private fun relativeDateLabel(mailDate: LocalDate, today: LocalDate): String? = when (mailDate) {
    today.minusDays(1) -> "昨天"
    today.minusDays(2) -> "前天"
    else -> null
}
