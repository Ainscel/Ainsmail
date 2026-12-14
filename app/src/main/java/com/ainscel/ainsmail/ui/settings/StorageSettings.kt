package com.ainscel.ainsmail.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ainscel.ainsmail.R
import kotlinx.coroutines.launch

/** 存储栏目。只清已下载的正文，不动账号和信头。 */
@Composable
fun StorageSettings(
    title: String,
    onClear: suspend () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val done = stringResource(R.string.settings_clear_mail_cache_done)
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    SettingsSectionFrame(title = title, onBack = onBack, modifier = modifier) {
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_clear_mail_cache),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.settings_clear_mail_cache_hint),
                    modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { confirm = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_clear_mail_cache))
                }
            }
            SnackbarHost(hostState = snackbarHostState)
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirm = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = false
                        busy = true
                        scope.launch {
                            try {
                                onClear()
                                snackbarHostState.showSnackbar(done)
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.settings_clear_mail_cache))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }, enabled = !busy) {
                    Text(stringResource(R.string.list_cancel))
                }
            },
            title = { Text(stringResource(R.string.settings_clear_mail_cache)) },
            text = { Text(stringResource(R.string.settings_clear_mail_cache_body)) },
        )
    }
}
