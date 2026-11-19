package com.ainscel.ainsmail.ui.nav

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.ui.mailbox.Notice
import com.ainscel.ainsmail.ui.mailbox.ReaderHint
import com.ainscel.ainsmail.ui.mailbox.ReaderHintKind

/** 本期还没有行为的入口。只在界面上说明，不进邮箱归约。 */
enum class UnavailableKind {
    Group,
    Edit,
}

data class UnavailableHint(
    val kind: UnavailableKind,
    val id: Long,
)

@Composable
internal fun MailboxNoticeEffect(
    notice: Notice?,
    hostState: SnackbarHostState,
    onUndo: () -> Unit,
    onConsumed: (Long) -> Unit,
) {
    val message = notice?.text()
    val undoLabel = stringResource(R.string.undo)
    LaunchedEffect(notice?.id) {
        val current = notice ?: return@LaunchedEffect
        val text = message ?: return@LaunchedEffect
        val result = hostState.showSnackbar(
            message = text,
            actionLabel = if (current.canUndo) undoLabel else null,
        )
        if (result == SnackbarResult.ActionPerformed) onUndo()
        onConsumed(current.id)
    }
}

@Composable
private fun Notice.text(): String = when (this) {
    is Notice.Deleted -> stringResource(R.string.list_deleted)
    is Notice.Archived -> stringResource(R.string.list_archived)
    is Notice.TagLimit -> stringResource(R.string.list_tag_limit)
    is Notice.TagNeedsType -> stringResource(R.string.list_tag_needs_type)
    is Notice.TagMixedTypes -> stringResource(R.string.list_tag_mixed_types)
    is Notice.NeedsReauth -> stringResource(R.string.sync_needs_reauth)
    is Notice.SyncFailed -> stringResource(R.string.sync_failed)
}

@Composable
internal fun UnavailableHintEffect(
    hint: UnavailableHint?,
    hostState: SnackbarHostState,
    onConsumed: () -> Unit,
) {
    val message = hint?.text()
    LaunchedEffect(hint?.id) {
        val text = message ?: return@LaunchedEffect
        hostState.showSnackbar(text)
        onConsumed()
    }
}

@Composable
private fun UnavailableHint.text(): String = when (kind) {
    UnavailableKind.Group -> stringResource(R.string.account_add_group_pending)
    UnavailableKind.Edit -> stringResource(R.string.detail_edit_pending)
}

@Composable
internal fun ReaderHintEffect(
    hint: ReaderHint?,
    hostState: SnackbarHostState,
    onConsumed: () -> Unit,
) {
    val message = hint?.text()
    LaunchedEffect(hint?.id) {
        val text = message ?: return@LaunchedEffect
        hostState.showSnackbar(text)
        onConsumed()
    }
}

@Composable
private fun ReaderHint.text(): String = when (kind) {
    ReaderHintKind.OriginalFailed -> stringResource(R.string.detail_original_failed)
    ReaderHintKind.ImagesFailed -> stringResource(R.string.detail_images_failed)
}
