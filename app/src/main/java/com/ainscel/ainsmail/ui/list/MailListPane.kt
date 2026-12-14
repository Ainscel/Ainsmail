package com.ainscel.ainsmail.ui.list

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.model.Section
import com.ainscel.ainsmail.ui.mailbox.AddTagResult
import com.ainscel.ainsmail.ui.mailbox.MailListEntry
import com.ainscel.ainsmail.ui.mailbox.MailboxIntent
import com.ainscel.ainsmail.ui.mailbox.MailboxList
import com.ainscel.ainsmail.ui.mailbox.MailboxPlace
import com.ainscel.ainsmail.ui.mailbox.label
import com.ainscel.ainsmail.ui.mailbox.listKey
import com.ainscel.ainsmail.ui.shell.MailChromeInset
import com.ainscel.ainsmail.ui.title

/**
 * 列表入口共用这一份回调。行组件按邮件 id 调用它，不再各自收一个新 lambda。
 */
@Stable
class MailListActions(
    val onIntent: (MailboxIntent) -> AddTagResult?,
    val onOpenMail: (String) -> Unit,
    val onCompose: () -> Unit,
    val onOpenOverlay: () -> Unit,
)

private const val RowReading = "reading"
private const val RowSelecting = "selecting"
private const val TimeDividerKind = "time"

@Composable
fun MailListPane(
    place: MailboxPlace,
    list: MailboxList,
    openMailId: String?,
    actions: MailListActions,
    onScrollActive: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var filterOpen by rememberSaveable { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var typeDialog by rememberSaveable { mutableStateOf(false) }
    var tagDialog by rememberSaveable { mutableStateOf(false) }
    var draftTag by rememberSaveable { mutableStateOf("") }
    var tagError by rememberSaveable { mutableStateOf<AddTagResult?>(null) }
    var capsuleExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(list.multiSelect) {
        if (!list.multiSelect) {
            typeDialog = false
            tagDialog = false
            draftTag = ""
            tagError = null
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (list.multiSelect) {
                MultiSelectBar(
                    count = list.selectedCount,
                    enabled = list.selectedCount > 0,
                    onDelete = { actions.onIntent(MailboxIntent.DeleteSelected) },
                    onChangeType = { typeDialog = true },
                    onAddTag = {
                        tagError = null
                        tagDialog = true
                    },
                    onArchive = { actions.onIntent(MailboxIntent.ArchiveSelected) },
                    onCancel = { actions.onIntent(MailboxIntent.ExitMultiSelect) },
                )
            } else {
                ListTopBar(
                    title = stringResource(place.section.title()),
                    onTitleClick = actions.onOpenOverlay,
                    menuOpen = menuOpen,
                    onMenuOpen = { menuOpen = true },
                    onMenuDismiss = { menuOpen = false },
                    onFilter = { filterOpen = true },
                    onMarkRead = { actions.onIntent(MailboxIntent.MarkVisibleRead) },
                    onMultiSelect = {
                        menuOpen = false
                        actions.onIntent(MailboxIntent.EnterMultiSelect)
                    },
                    onSearch = {
                        menuOpen = false
                        searchOpen = true
                    },
                    onCompose = {
                        menuOpen = false
                        actions.onCompose()
                    },
                )
            }
            MailRows(
                place = place,
                list = list,
                openMailId = openMailId,
                actions = actions,
                onScrollActive = onScrollActive,
            )
        }
        if (place.section == Section.Inbox) {
            TypeCapsule(
                expanded = capsuleExpanded,
                selected = list.typeFilter,
                onExpand = { capsuleExpanded = true },
                onCollapse = {
                    actions.onIntent(MailboxIntent.SetTypeFilter(null))
                    capsuleExpanded = false
                },
                onSelect = { actions.onIntent(MailboxIntent.SetTypeFilter(it)) },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(MailChromeInset)
                    .then(
                        if (capsuleExpanded) Modifier.fillMaxWidth() else Modifier,
                    ),
            )
        }
    }

    MultiSelectActions(
        showType = typeDialog,
        showTag = tagDialog,
        draftTag = draftTag,
        tagError = tagError,
        tagGroups = list.tagGroups,
        onDraftTag = {
            draftTag = it
            if (tagError != null) tagError = null
        },
        onDismissType = { typeDialog = false },
        onDismissTag = {
            tagDialog = false
            tagError = null
        },
        onPickType = {
            actions.onIntent(MailboxIntent.SetType(it))
            typeDialog = false
        },
        onPickExistingTag = { picked ->
            val result = actions.onIntent(MailboxIntent.AddTag(picked))
            if (result == AddTagResult.Added) {
                draftTag = ""
                tagError = null
                tagDialog = false
            } else {
                tagError = result
            }
        },
        onConfirmTag = {
            val result = actions.onIntent(MailboxIntent.AddTag(draftTag))
            if (result == AddTagResult.Added) {
                draftTag = ""
                tagError = null
                tagDialog = false
            } else {
                tagError = result
            }
        },
    )
    if (filterOpen) {
        FilterDialog(
            readFilter = list.readFilter,
            selectedTags = list.selectedTagNames,
            groups = list.tagGroups,
            onReadFilter = { actions.onIntent(MailboxIntent.SetReadFilter(it)) },
            onToggleTag = { actions.onIntent(MailboxIntent.ToggleTagFilter(it)) },
            onDismiss = { filterOpen = false },
        )
    }
    if (searchOpen) {
        SearchPendingDialog(onDismiss = { searchOpen = false })
    }
}

/**
 * 行列表单独一个组合。对话框草稿和菜单开关不进这里，打字不会把可见行重新组合一遍。
 */
@Composable
private fun MailRows(
    place: MailboxPlace,
    list: MailboxList,
    openMailId: String?,
    actions: MailListActions,
    onScrollActive: (Boolean) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { onScrollActive(it) }
    }
    DisposableEffect(Unit) {
        onDispose { onScrollActive(false) }
    }
    LaunchedEffect(place.scope, place.section) {
        listState.scrollToItem(0)
    }
    if (list.entries.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.list_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                bottom = if (place.section == Section.Inbox) 88.dp else 16.dp,
            ),
        ) {
            items(
                items = list.entries,
                key = { entry ->
                    when (entry) {
                        is MailListEntry.Row -> entry.row.id
                        is MailListEntry.TimeDivider -> entry.bucket.listKey()
                    }
                },
                contentType = { entry ->
                    when (entry) {
                        is MailListEntry.TimeDivider -> TimeDividerKind
                        is MailListEntry.Row -> if (list.multiSelect) RowSelecting else RowReading
                    }
                },
            ) { entry ->
                when (entry) {
                    is MailListEntry.TimeDivider -> TimeDividerLine(entry.bucket.label())
                    is MailListEntry.Row -> MailRow(
                        row = entry.row,
                        selected = entry.row.id == openMailId,
                        multiSelect = list.multiSelect,
                        checked = entry.row.id in list.selectedIds,
                        actions = actions,
                    )
                }
            }
        }
    }
}

/** 线在上，档位名在线下靠左。不吸顶，也不参与邮件行的测量和淡出。 */
@Composable
private fun TimeDividerLine(label: String) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            text = label,
            modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 2.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
