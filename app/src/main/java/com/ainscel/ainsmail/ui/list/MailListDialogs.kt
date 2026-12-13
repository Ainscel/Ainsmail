package com.ainscel.ainsmail.ui.list

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.ReadFilter
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.normalizeTagKey
import com.ainscel.ainsmail.ui.mailbox.AddTagResult
import com.ainscel.ainsmail.ui.mailbox.TagGroupUi
import com.ainscel.ainsmail.ui.title

@Composable
internal fun FilterDialog(
    readFilter: ReadFilter,
    selectedTags: Set<String>,
    groups: List<TagGroupUi>,
    onReadFilter: (ReadFilter) -> Unit,
    onToggleTag: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.filter_done)) }
        },
        title = { Text(stringResource(R.string.filter_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.filter_read_state), style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ReadFilter.entries.forEach { filter ->
                        FilterChip(
                            selected = readFilter == filter,
                            onClick = { onReadFilter(filter) },
                            label = { Text(stringResource(filter.title())) },
                        )
                    }
                }
                Text(stringResource(R.string.filter_tags), style = MaterialTheme.typography.titleSmall)
                if (groups.isEmpty()) {
                    Text(stringResource(R.string.filter_no_tags))
                } else {
                    val selectedKeys = remember(selectedTags) {
                        selectedTags.mapTo(HashSet(selectedTags.size * 2)) { normalizeTagKey(it) }
                    }
                    TagPoolGroupSection(
                        groups = groups,
                        typeColor = MaterialTheme.colorScheme.onSurface,
                    ) { name ->
                        FilterChip(
                            selected = normalizeTagKey(name) in selectedKeys,
                            onClick = { onToggleTag(name) },
                            label = { Text(name) },
                        )
                    }
                }
            }
        },
    )
}

@Composable
internal fun MultiSelectActions(
    showType: Boolean,
    showTag: Boolean,
    draftTag: String,
    tagError: AddTagResult?,
    tagGroups: List<TagGroupUi>,
    onDraftTag: (String) -> Unit,
    onDismissType: () -> Unit,
    onDismissTag: () -> Unit,
    onPickType: (MailType) -> Unit,
    onPickExistingTag: (String) -> Unit,
    onConfirmTag: () -> Unit,
) {
    if (showType) {
        AlertDialog(
            onDismissRequest = onDismissType,
            confirmButton = {
                TextButton(onClick = onDismissType) { Text(stringResource(R.string.list_cancel)) }
            },
            title = { Text(stringResource(R.string.list_change_type)) },
            text = {
                Column {
                    MailType.entries.forEach { type ->
                        TextButton(onClick = { onPickType(type) }) {
                            Text(stringResource(type.title()))
                        }
                    }
                }
            },
        )
    }
    if (showTag) {
        val errorText = tagError?.let { tagErrorMessage(it) }
        AlertDialog(
            onDismissRequest = onDismissTag,
            confirmButton = {
                TextButton(onClick = onConfirmTag) { Text(stringResource(R.string.list_tag_add)) }
            },
            dismissButton = {
                TextButton(onClick = onDismissTag) { Text(stringResource(R.string.list_cancel)) }
            },
            title = { Text(stringResource(R.string.list_add_tag)) },
            text = {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = draftTag,
                        onValueChange = onDraftTag,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.list_tag_hint)) },
                        isError = errorText != null,
                        supportingText = errorText?.let { message -> { Text(message) } },
                        singleLine = true,
                    )
                    if (tagGroups.isNotEmpty()) {
                        ExistingTagsPicker(
                            groups = tagGroups,
                            onPick = onPickExistingTag,
                        )
                    }
                }
            },
        )
    }
}

/** 独立子树隔离已有标签芯片，避免输入草稿字时触发全量芯片重组。 */
@Composable
private fun ExistingTagsPicker(
    groups: List<TagGroupUi>,
    onPick: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.list_tag_pick_existing),
            style = MaterialTheme.typography.titleSmall,
        )
        TagPoolGroupSection(
            groups = groups,
            typeColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) { name ->
            SuggestionChip(
                onClick = { onPick(name) },
                label = { Text(name) },
            )
        }
    }
}

/** 复用的标签池分组渲染组件；[groups] 已按 (pool, type) 排好序，单遍分段零过滤分配。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagPoolGroupSection(
    groups: List<TagGroupUi>,
    typeColor: Color,
    chip: @Composable (String) -> Unit,
) {
    var currentPool: TagPool? = null
    groups.forEach { group ->
        if (group.pool != currentPool) {
            currentPool = group.pool
            Text(stringResource(group.pool.title()), style = MaterialTheme.typography.labelLarge)
        }
        Text(
            text = stringResource(group.type.title()),
            style = MaterialTheme.typography.labelMedium,
            color = typeColor,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            group.names.forEach { name -> chip(name) }
        }
    }
}

@Composable
private fun tagErrorMessage(result: AddTagResult): String? = when (result) {
    AddTagResult.Added -> null
    AddTagResult.Blank -> stringResource(R.string.settings_tags_blank)
    AddTagResult.NeedsType -> stringResource(R.string.list_tag_needs_type)
    AddTagResult.AtLimit -> stringResource(R.string.list_tag_limit)
    AddTagResult.MixedTypes -> stringResource(R.string.list_tag_mixed_types)
}

@Composable
internal fun SearchPendingDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.search_ok))
            }
        },
        title = { Text(stringResource(R.string.search_title)) },
        text = { Text(stringResource(R.string.search_disabled)) },
    )
}
