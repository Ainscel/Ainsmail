package com.ainscel.ainsmail.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TAG_PENDING_PROMOTE_COUNT
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.ui.mailbox.title

/** 设置 -> 标签栏目：按类型管理活跃、待定、陈旧三个池。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagSettings(
    state: TagSettingsUiState,
    onSelectType: (MailType) -> Unit,
    onAddWord: (rawName: String, pool: TagPool, onAdded: () -> Unit) -> Unit,
    onDeleteWord: (TagWord) -> Unit,
    claimNotice: (Long) -> Boolean,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var addingPool by rememberSaveable { mutableStateOf<TagPool?>(null) }
    var draftName by rememberSaveable { mutableStateOf("") }
    var deletingWord by remember { mutableStateOf<TagWord?>(null) }

    val noticeText = state.notice?.let { noticeMessage(it) }
    LaunchedEffect(state.notice?.tick) {
        val notice = state.notice ?: return@LaunchedEffect
        val message = noticeText ?: return@LaunchedEffect
        if (!claimNotice(notice.tick)) return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
    }

    SettingsSectionFrame(title = title, onBack = onBack, modifier = modifier) {
        Box(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MailType.entries.forEach { type ->
                        FilterChip(
                            selected = state.selectedType == type,
                            onClick = { onSelectType(type) },
                            label = { Text(stringResource(type.title())) },
                        )
                    }
                }

                TagPoolSection(
                    title = stringResource(R.string.settings_tags_active_title),
                    hint = stringResource(R.string.settings_tags_active_hint),
                    words = state.activeWords,
                    showPendingCount = false,
                    onAdd = {
                        draftName = ""
                        addingPool = TagPool.Active
                    },
                    onDelete = { deletingWord = it },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                TagPoolSection(
                    title = stringResource(R.string.settings_tags_pending_title),
                    hint = stringResource(R.string.settings_tags_pending_hint),
                    words = state.pendingWords,
                    showPendingCount = true,
                    onAdd = {
                        draftName = ""
                        addingPool = TagPool.Pending
                    },
                    onDelete = { deletingWord = it },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                TagPoolSection(
                    title = stringResource(R.string.settings_tags_stale_title),
                    hint = stringResource(R.string.settings_tags_stale_hint),
                    words = state.staleWords,
                    showPendingCount = false,
                    onAdd = null,
                    onDelete = { deletingWord = it },
                )
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    val targetPool = addingPool
    if (targetPool != null) {
        AddTagWordDialog(
            type = state.selectedType,
            pool = targetPool,
            draft = draftName,
            onDraft = { draftName = it },
            onDismiss = { addingPool = null },
            onConfirm = {
                onAddWord(draftName, targetPool) {
                    draftName = ""
                    addingPool = null
                }
            },
        )
    }

    val toDelete = deletingWord
    if (toDelete != null) {
        DeleteTagWordDialog(
            word = toDelete,
            onDismiss = { deletingWord = null },
            onConfirm = {
                deletingWord = null
                onDeleteWord(toDelete)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagPoolSection(
    title: String,
    hint: String,
    words: List<TagWord>,
    showPendingCount: Boolean,
    onAdd: (() -> Unit)?,
    onDelete: (TagWord) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (onAdd != null) {
                TextButton(onClick = onAdd) {
                    Text(stringResource(R.string.settings_tags_add_button))
                }
            }
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (words.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_tags_pool_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                words.forEach { word ->
                    val label = if (showPendingCount) {
                        val count = word.pendingCount.coerceAtLeast(1)
                        stringResource(
                            R.string.settings_tags_pending_chip,
                            word.name,
                            count,
                            TAG_PENDING_PROMOTE_COUNT,
                        )
                    } else {
                        word.name
                    }
                    InputChip(
                        selected = false,
                        onClick = { onDelete(word) },
                        label = { Text(label) },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.settings_tags_delete_cd, word.name),
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AddTagWordDialog(
    type: MailType,
    pool: TagPool,
    draft: String,
    onDraft: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val typeLabel = stringResource(type.title())
    val poolLabel = stringResource(pool.title())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_tags_add_title, typeLabel, poolLabel)) },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.list_tag_hint)) },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.list_tag_add)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.list_cancel)) }
        },
    )
}

@Composable
private fun DeleteTagWordDialog(
    word: TagWord,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_tags_delete_title, word.name)) },
        text = { Text(stringResource(R.string.settings_tags_delete_body)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.list_delete)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.list_cancel)) }
        },
    )
}

@Composable
private fun noticeMessage(notice: TagSettingsNotice): String = when (notice) {
    is TagSettingsNotice.Added -> stringResource(R.string.settings_tags_added, notice.name)
    is TagSettingsNotice.Blank -> stringResource(R.string.settings_tags_blank)
    is TagSettingsNotice.Duplicate -> stringResource(
        R.string.settings_tags_duplicate,
        notice.existingName,
        stringResource(notice.existingType.title()),
        stringResource(notice.existingPool.title()),
    )
    is TagSettingsNotice.Deleted -> stringResource(R.string.settings_tags_deleted, notice.name)
    is TagSettingsNotice.Failed -> stringResource(R.string.settings_tags_failed)
}
