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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import com.ainscel.ainsmail.model.AI_MODE_A_AUTO_CLOSE_THRESHOLD
import com.ainscel.ainsmail.model.HaltReason
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.TAG_PENDING_PROMOTE_COUNT
import com.ainscel.ainsmail.model.TagCollectionConfig
import com.ainscel.ainsmail.model.TagCollectionScheme
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.ui.title

/** 设置 -> 标签栏目：待定标签收集（独立开关 + 方案 A/B 互斥）、AI 重打标与近义词整理，以及五类三池管理。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagSettings(
    state: TagSettingsUiState,
    onSelectType: (MailType) -> Unit,
    onSetCollectionEnabled: (Boolean) -> Unit,
    onSelectCollectionScheme: (TagCollectionScheme) -> Unit,
    onRunBootstrap: () -> Unit,
    onRunBackfill: () -> Unit,
    onRunRetag: () -> Unit,
    onRunOrganize: () -> Unit,
    onOpenAddDialog: (TagPool) -> Unit,
    onDismissAddDialog: () -> Unit,
    onConfirmAddWord: (String) -> Unit,
    onClearAddError: () -> Unit,
    onDeleteWord: (String) -> Unit,
    claimNotice: (Long) -> Boolean,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var deletingWordName by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmRetag by rememberSaveable { mutableStateOf(false) }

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
                TagAiToolsSection(
                    collection = state.collection,
                    activeAndPendingCount = state.activeAndPendingCount,
                    busyAction = state.activeBusyAction,
                    lastOutcome = state.lastAiOutcome,
                    onSetEnabled = onSetCollectionEnabled,
                    onSelectScheme = onSelectCollectionScheme,
                    onRunBootstrap = onRunBootstrap,
                    onRunBackfill = onRunBackfill,
                    onRequestRetag = { confirmRetag = true },
                    onRunOrganize = onRunOrganize,
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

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

                val manualEditEnabled = !state.saving && state.activeBusyAction == null
                TagPoolSection(
                    title = stringResource(R.string.settings_tags_active_title),
                    hint = stringResource(R.string.settings_tags_active_hint),
                    words = state.activeWords,
                    showPendingCount = false,
                    enabled = manualEditEnabled,
                    onAdd = { onOpenAddDialog(TagPool.Active) },
                    onDelete = { deletingWordName = it.name },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                TagPoolSection(
                    title = stringResource(R.string.settings_tags_pending_title),
                    hint = stringResource(R.string.settings_tags_pending_hint),
                    words = state.pendingWords,
                    showPendingCount = true,
                    enabled = manualEditEnabled,
                    onAdd = { onOpenAddDialog(TagPool.Pending) },
                    onDelete = { deletingWordName = it.name },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                TagPoolSection(
                    title = stringResource(R.string.settings_tags_stale_title),
                    hint = stringResource(R.string.settings_tags_stale_hint),
                    words = state.staleWords,
                    showPendingCount = false,
                    enabled = manualEditEnabled,
                    onAdd = null,
                    onDelete = { deletingWordName = it.name },
                )
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    val targetPool = state.addingPool
    if (targetPool != null) {
        AddTagWordDialog(
            type = state.selectedType,
            pool = targetPool,
            saving = state.saving || state.activeBusyAction != null,
            error = state.addError,
            onClearError = onClearAddError,
            onDismiss = onDismissAddDialog,
            onConfirm = onConfirmAddWord,
        )
    }

    val toDelete = deletingWordName
    if (toDelete != null) {
        DeleteTagWordDialog(
            wordName = toDelete,
            saving = state.saving || state.activeBusyAction != null,
            onDismiss = { deletingWordName = null },
            onConfirm = {
                deletingWordName = null
                onDeleteWord(toDelete)
            },
        )
    }

    if (confirmRetag) {
        AlertDialog(
            onDismissRequest = { confirmRetag = false },
            title = { Text(stringResource(R.string.settings_tags_retag_title)) },
            text = {
                Text(stringResource(R.string.settings_tags_retag_body, state.effectiveSampleLimit))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRetag = false
                        onRunRetag()
                    },
                    enabled = state.activeBusyAction == null,
                ) {
                    Text(stringResource(R.string.settings_tags_retag_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRetag = false }) {
                    Text(stringResource(R.string.list_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagAiToolsSection(
    collection: TagCollectionConfig,
    activeAndPendingCount: Int,
    busyAction: TagAiBusyAction?,
    lastOutcome: TagAiOutcome?,
    onSetEnabled: (Boolean) -> Unit,
    onSelectScheme: (TagCollectionScheme) -> Unit,
    onRunBootstrap: () -> Unit,
    onRunBackfill: () -> Unit,
    onRequestRetag: () -> Unit,
    onRunOrganize: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_tags_ai_section),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = collection.enabled,
                    onCheckedChange = onSetEnabled,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = collection.scheme == TagCollectionScheme.AggressivePerMail,
                    onClick = { onSelectScheme(TagCollectionScheme.AggressivePerMail) },
                    label = { Text(stringResource(R.string.settings_tags_mode_a)) },
                )
                FilterChip(
                    selected = collection.scheme == TagCollectionScheme.BatchBootstrap,
                    onClick = { onSelectScheme(TagCollectionScheme.BatchBootstrap) },
                    label = { Text(stringResource(R.string.settings_tags_mode_b)) },
                )
            }
            val schemeLabel = when (collection.scheme) {
                TagCollectionScheme.AggressivePerMail -> stringResource(R.string.settings_tags_mode_a)
                TagCollectionScheme.BatchBootstrap -> stringResource(R.string.settings_tags_mode_b)
            }
            val modeHint = when {
                !collection.enabled -> stringResource(R.string.settings_tags_mode_off_hint, schemeLabel)
                collection.scheme == TagCollectionScheme.AggressivePerMail -> stringResource(
                    R.string.settings_tags_mode_a_hint,
                    activeAndPendingCount,
                    AI_MODE_A_AUTO_CLOSE_THRESHOLD,
                )
                else -> stringResource(R.string.settings_tags_mode_b_hint)
            }
            Text(
                text = modeHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (collection.scheme == TagCollectionScheme.BatchBootstrap) {
                    FilledTonalButton(
                        onClick = onRunBootstrap,
                        enabled = busyAction == null,
                    ) {
                        Text(
                            stringResource(
                                if (busyAction == TagAiBusyAction.Bootstrap) {
                                    R.string.settings_tags_action_bootstrap_busy
                                } else {
                                    R.string.settings_tags_action_bootstrap
                                },
                            ),
                        )
                    }
                }
                FilledTonalButton(
                    onClick = onRunBackfill,
                    enabled = busyAction == null,
                ) {
                    Text(
                        stringResource(
                            if (busyAction == TagAiBusyAction.Backfill) {
                                R.string.settings_tags_action_backfill_busy
                            } else {
                                R.string.settings_tags_action_backfill
                            },
                        ),
                    )
                }
                OutlinedButton(
                    onClick = onRequestRetag,
                    enabled = busyAction == null,
                ) {
                    Text(
                        stringResource(
                            if (busyAction == TagAiBusyAction.Retag) {
                                R.string.settings_tags_action_retag_busy
                            } else {
                                R.string.settings_tags_action_retag
                            },
                        ),
                    )
                }
                OutlinedButton(
                    onClick = onRunOrganize,
                    enabled = busyAction == null,
                ) {
                    Text(
                        stringResource(
                            if (busyAction == TagAiBusyAction.Organize) {
                                R.string.settings_tags_action_organize_busy
                            } else {
                                R.string.settings_tags_action_organize
                            },
                        ),
                    )
                }
            }

            if (lastOutcome != null) {
                Text(
                    text = aiOutcomeMessage(lastOutcome),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagPoolSection(
    title: String,
    hint: String,
    words: List<TagWord>,
    showPendingCount: Boolean,
    enabled: Boolean,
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
                TextButton(onClick = onAdd, enabled = enabled) {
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
                        enabled = enabled,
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
    saving: Boolean,
    error: TagAddError?,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by rememberSaveable(type, pool) { mutableStateOf("") }
    val typeLabel = stringResource(type.title())
    val poolLabel = stringResource(pool.title())
    val errorText = error?.let { addErrorMessage(it) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_tags_add_title, typeLabel, poolLabel)) },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    onClearError()
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.list_tag_hint)) },
                isError = errorText != null,
                supportingText = errorText?.let { message -> { Text(message) } },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(draft) },
                enabled = !saving,
            ) {
                Text(stringResource(R.string.list_tag_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.list_cancel)) }
        },
    )
}

@Composable
private fun DeleteTagWordDialog(
    wordName: String,
    saving: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_tags_delete_title, wordName)) },
        text = { Text(stringResource(R.string.settings_tags_delete_body)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !saving,
            ) {
                Text(stringResource(R.string.list_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.list_cancel)) }
        },
    )
}

@Composable
private fun addErrorMessage(error: TagAddError): String = when (error) {
    TagAddError.Blank -> stringResource(R.string.settings_tags_blank)
    is TagAddError.Duplicate -> stringResource(
        R.string.settings_tags_duplicate,
        error.existingName,
        stringResource(error.existingType.title()),
        stringResource(error.existingPool.title()),
    )
    TagAddError.Failed -> stringResource(R.string.settings_tags_failed)
}

@Composable
private fun noticeMessage(notice: TagSettingsNotice): String = when (notice) {
    is TagSettingsNotice.Added -> stringResource(R.string.settings_tags_added, notice.name)
    is TagSettingsNotice.Deleted -> stringResource(R.string.settings_tags_deleted, notice.name)
    is TagSettingsNotice.Failed -> stringResource(R.string.settings_tags_failed)
    is TagSettingsNotice.AiResult -> aiOutcomeMessage(notice.outcome)
}

@Composable
private fun aiOutcomeMessage(outcome: TagAiOutcome): String = when (outcome) {
    is TagAiOutcome.Bootstrapped -> if (outcome.addedNames.isEmpty()) {
        stringResource(R.string.settings_tags_ai_bootstrap_empty)
    } else {
        stringResource(
            R.string.settings_tags_ai_bootstrap_done,
            outcome.addedNames.size,
            outcome.addedNames.joinToString("、"),
        )
    }
    is TagAiOutcome.Backfilled -> {
        val base = stringResource(
            R.string.settings_tags_ai_backfill_done,
            outcome.taggedCount,
            outcome.scannedCount,
        )
        val halt = outcome.haltReason
        if (halt == null) base else stringResource(R.string.settings_tags_ai_partial_halt, base, haltMessage(halt))
    }
    is TagAiOutcome.Retagged -> {
        val base = stringResource(
            R.string.settings_tags_ai_retag_done,
            outcome.updatedCount,
            outcome.scannedCount,
        )
        val halt = outcome.haltReason
        if (halt == null) base else stringResource(R.string.settings_tags_ai_partial_halt, base, haltMessage(halt))
    }
    is TagAiOutcome.Organized -> if (outcome.merges.isEmpty()) {
        stringResource(R.string.settings_tags_ai_organize_clean)
    } else {
        val summary = outcome.merges.joinToString("；") { merge ->
            "${merge.removed.joinToString("/")} → ${merge.keep}"
        }
        stringResource(R.string.settings_tags_ai_organize_done, outcome.merges.size, summary)
    }
    TagAiOutcome.NothingToProcess -> stringResource(R.string.settings_tags_ai_nothing)
    TagAiOutcome.MissingApiKey -> haltMessage(HaltReason.MissingApiKey)
    TagAiOutcome.AuthInvalid -> haltMessage(HaltReason.AuthInvalid)
    TagAiOutcome.InsufficientBalance -> haltMessage(HaltReason.InsufficientBalance)
    TagAiOutcome.BadModel -> haltMessage(HaltReason.BadModel)
    TagAiOutcome.Failed -> stringResource(R.string.settings_tags_ai_failed)
}

@Composable
private fun haltMessage(reason: HaltReason): String = when (reason) {
    HaltReason.MissingApiKey -> stringResource(R.string.settings_tags_ai_no_key)
    HaltReason.AuthInvalid -> stringResource(R.string.classify_halt_auth)
    HaltReason.InsufficientBalance -> stringResource(R.string.classify_halt_balance)
    HaltReason.BadModel -> stringResource(R.string.classify_halt_model)
}
