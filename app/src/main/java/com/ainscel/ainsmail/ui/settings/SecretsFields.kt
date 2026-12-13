package com.ainscel.ainsmail.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.model.AI_AUTO_CLASSIFY_LIMIT_OPTIONS
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MAX
import com.ainscel.ainsmail.model.AI_CONCURRENCY_MIN
import com.ainscel.ainsmail.model.TokenUsageStats
import com.ainscel.ainsmail.ui.SecretVisibilityToggle
import com.ainscel.ainsmail.ui.secretVisual
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 密钥可以长按粘贴。
 * Password 键盘类型会关掉文字选区，系统的粘贴菜单不会出现。
 * 隐藏字符仍由 PasswordVisualTransformation 负责。
 */
internal val SecretKeyboard = KeyboardOptions(
    keyboardType = KeyboardType.Ascii,
    autoCorrectEnabled = false,
)

@Composable
internal fun DeepSeekFields(
    state: SecretsUiState,
    onEdit: (SecretsEdit) -> Unit,
) {
    SectionTitle(stringResource(R.string.settings_deepseek_section))
    OutlinedTextField(
        value = state.apiKey,
        onValueChange = { onEdit(SecretsEdit.ApiKey(it)) },
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        label = { Text(stringResource(R.string.settings_deepseek_key)) },
        singleLine = true,
        visualTransformation = secretVisual(state.revealKey),
        keyboardOptions = SecretKeyboard,
        trailingIcon = { SecretVisibilityToggle(revealed = state.revealKey, onToggle = { onEdit(SecretsEdit.ToggleKey) }) },
    )
    OutlinedTextField(
        value = state.model,
        onValueChange = { onEdit(SecretsEdit.Model(it)) },
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        label = { Text(stringResource(R.string.settings_deepseek_model)) },
        supportingText = { Text(stringResource(R.string.settings_deepseek_model_hint)) },
        singleLine = true,
    )
}

@Composable
internal fun GoogleFields(
    state: SecretsUiState,
    onEdit: (SecretsEdit) -> Unit,
) {
    SectionTitle(stringResource(R.string.settings_google_section))
    OutlinedTextField(
        value = state.clientId,
        onValueChange = { onEdit(SecretsEdit.ClientId(it)) },
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        label = { Text(stringResource(R.string.settings_client_id)) },
        supportingText = { Text(stringResource(R.string.settings_client_id_hint)) },
        singleLine = true,
    )
    Text(
        text = stringResource(R.string.settings_google_help),
        modifier = Modifier.padding(top = 12.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeepSeekTuningAndUsage(
    concurrency: Int,
    onConcurrencyChange: (Int) -> Unit,
    autoClassifyLimit: Int,
    onAutoClassifyLimitChange: (Int) -> Unit,
    tokenUsage: TokenUsageStats,
    onResetTokenUsage: () -> Unit,
) {
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(concurrency.toFloat()) }
    LaunchedEffect(concurrency) {
        sliderValue = concurrency.toFloat()
    }
    val tokenFormatter = remember { NumberFormat.getIntegerInstance(Locale.US) }

    HorizontalDivider(
        modifier = Modifier.padding(top = 20.dp, bottom = 12.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val displayConcurrency = sliderValue.roundToInt().coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)
        Text(
            text = stringResource(R.string.settings_ai_concurrency_title, displayConcurrency),
            style = MaterialTheme.typography.titleSmall,
        )
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = {
                val target = sliderValue.roundToInt().coerceIn(AI_CONCURRENCY_MIN, AI_CONCURRENCY_MAX)
                sliderValue = target.toFloat()
                if (target != concurrency) onConcurrencyChange(target)
            },
            valueRange = AI_CONCURRENCY_MIN.toFloat()..AI_CONCURRENCY_MAX.toFloat(),
            steps = AI_CONCURRENCY_MAX - AI_CONCURRENCY_MIN - 1,
        )
        Text(
            text = stringResource(R.string.settings_ai_concurrency_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(
            text = stringResource(R.string.settings_ai_limit_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 8.dp),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AI_AUTO_CLASSIFY_LIMIT_OPTIONS.forEach { option ->
                val label = if (option == 0) {
                    stringResource(R.string.settings_ai_limit_all)
                } else {
                    stringResource(R.string.settings_ai_limit_count, option)
                }
                FilterChip(
                    selected = autoClassifyLimit == option,
                    onClick = { onAutoClassifyLimitChange(option) },
                    label = { Text(label) },
                )
            }
        }
        Text(
            text = stringResource(R.string.settings_ai_limit_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            shape = RoundedCornerShape(12.dp),
            tonalElevation = 1.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_ai_usage_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { confirmReset = true },
                        enabled = tokenUsage.requestCount > 0L,
                    ) {
                        Text(stringResource(R.string.settings_ai_usage_reset))
                    }
                }
                Text(
                    text = stringResource(R.string.settings_ai_usage_requests, tokenUsage.requestCount),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(
                        R.string.settings_ai_usage_input,
                        tokenFormatter.format(tokenUsage.promptTokens),
                        tokenFormatter.format(tokenUsage.cacheHitTokens),
                        tokenFormatter.format(tokenUsage.cacheMissTokens),
                        tokenUsage.cacheHitPercent,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.settings_ai_usage_output,
                        tokenFormatter.format(tokenUsage.completionTokens),
                        tokenFormatter.format(tokenUsage.totalTokens),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.settings_ai_usage_reset_title)) },
            text = { Text(stringResource(R.string.settings_ai_usage_reset_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        onResetTokenUsage()
                    },
                ) {
                    Text(stringResource(R.string.settings_ai_usage_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text(stringResource(R.string.list_cancel))
                }
            },
        )
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 8.dp),
    )
}
