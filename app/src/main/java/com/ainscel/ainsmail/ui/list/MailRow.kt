package com.ainscel.ainsmail.ui.list

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.ui.mailbox.MailboxIntent
import com.ainscel.ainsmail.ui.mailbox.MailRowUi

/** 标题比预览更早收束的右间距。 */
private val SubjectFadeInset = 40.dp

/** 发件人与右侧时间之间的间隙。 */
private val MetaGap = 8.dp

/** 发件人、标题与预览之间的行距。 */
private val LineGap = 2.dp

/** 预览与第四行标签之间的间距。 */
private val TagRowTopGap = 4.dp

/** 同一行内相邻标签之间的间距。 */
private val TagGap = 6.dp

/** 标签行超出栏宽时的右缘淡出宽度。 */
private val TagFadeWidth = 20.dp

/**
 * 点击走同一份 [actions]，参数里不放新 lambda。
 * 勾选或当前信没落到这一行时，整行可以跳过重组。
 */
@Composable
fun MailRow(
    row: MailRowUi,
    selected: Boolean,
    multiSelect: Boolean,
    checked: Boolean,
    actions: MailListActions,
    modifier: Modifier = Modifier,
) {
    val background = if (selected) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surface
    }
    val nameWeight = if (row.unread) FontWeight.SemiBold else FontWeight.Normal
    // 外框宽度严格等于当前分界线宽度，以后横滑快捷操作从边缘立刻露出。
    Box(
        modifier
            .fillMaxWidth()
            .clipToBounds()
            .background(background)
            .clickable {
                if (multiSelect) {
                    actions.onIntent(MailboxIntent.ToggleSelected(row.id))
                } else {
                    actions.onOpenMail(row.id)
                }
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            AnimatedVisibility(
                visible = multiSelect,
                enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally(),
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { actions.onIntent(MailboxIntent.ToggleSelected(row.id)) },
                    modifier = Modifier.padding(end = 4.dp),
                )
            }
            SenderAvatar(
                label = row.senderLabel,
                hue = row.senderHue,
                accountName = row.accountName,
                accountLabel = row.accountLabel,
                accountHue = row.accountHue,
                accountAvatar = row.accountAvatar,
            )
            MailRowTextBlock(
                row = row,
                nameWeight = nameWeight,
                modifier = Modifier
                    .padding(start = 10.dp)
                    .weight(1f),
            )
        }
    }
}

/**
 * 三至四行正文：子项用与 actualWidth 无关的固定约束测量；
 * 第一行仅在摆放阶段把时间贴到当前右缘，发件人只在时间前淡出；
 * 第四行在有标签或「分类中」时左对齐显示于预览下方。
 */
@Composable
private fun MailRowTextBlock(
    row: MailRowUi,
    nameWeight: FontWeight,
    modifier: Modifier = Modifier,
) {
    val showClassifyingLabel = row.showClassifying && row.tags.isEmpty()
    val hasTagRow = row.tags.isNotEmpty() || showClassifyingLabel
    Layout(
        content = {
            // [0] 发件人：仅被右侧时间戳挤压并在其左侧淡出
            Text(
                text = row.fromName,
                modifier = Modifier.zeroReflowFadeText(fadeWidth = 24.dp),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = nameWeight,
            )
            // [1] 时间戳
            Text(
                text = row.timeLabel,
                maxLines = 1,
                softWrap = false,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // [2] 标题：比预览更早淡出
            Text(
                text = row.subject,
                modifier = Modifier.zeroReflowFadeText(
                    rightInset = SubjectFadeInset,
                    fadeWidth = MailTextFadeWidth,
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = nameWeight,
            )
            // [3] 预览
            Text(
                text = row.preview,
                modifier = Modifier.zeroReflowFadeText(fadeWidth = 28.dp),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // [4] 未读圆点（与发件人同一行靠左）
            Box(
                Modifier
                    .padding(end = 6.dp)
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(
                        if (row.unread) MaterialTheme.colorScheme.primary else Color.Transparent,
                    ),
            )
            // [5] 标签行（可选第四行，左对齐，位于预览下方）
            if (hasTagRow) {
                Row(
                    modifier = Modifier.zeroReflowFadeText(fadeWidth = TagFadeWidth),
                    horizontalArrangement = Arrangement.spacedBy(TagGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showClassifyingLabel) {
                        Text(
                            text = stringResource(R.string.list_classifying),
                            maxLines = 1,
                            softWrap = false,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        row.tags.forEach { tag ->
                            TagChip(tag)
                        }
                    }
                }
            }
        },
        modifier = modifier.clipToBounds(),
    ) { measurables, constraints ->
        val actualWidth = constraints.maxWidth
        val fixedLoose = Constraints(minWidth = 0, maxWidth = TextMeasureWidth.roundToPx())
        val gap = MetaGap.roundToPx()
        val lineGap = LineGap.roundToPx()
        val tagTopGap = TagRowTopGap.roundToPx()

        // 时间戳与未读点用固定约束测量，拖动时命中缓存。
        val timePlaceable = measurables[1].measure(fixedLoose)
        val dotPlaceable = measurables[4].measure(fixedLoose)

        // 发件人可见槽 = 当前行宽 − 时间戳 − 间隙 − 圆点；仅时间戳对其产生右侧淡出。
        val senderSlot = (actualWidth - timePlaceable.width - gap - dotPlaceable.width)
            .coerceAtLeast(0)
        val senderPlaceable = measurables[0].measure(
            Constraints(minWidth = 0, maxWidth = senderSlot),
        )
        // 标题/预览/标签行的布局宽度跟 actualWidth 走，内部仍锁在常量宽度上避免拖动重排。
        val rowWidthConstraint = Constraints(minWidth = 0, maxWidth = actualWidth.coerceAtLeast(0))
        val subjectPlaceable = measurables[2].measure(rowWidthConstraint)
        val previewPlaceable = measurables[3].measure(rowWidthConstraint)
        val tagPlaceable = measurables.getOrNull(5)?.measure(rowWidthConstraint)

        val line1Height = maxOf(senderPlaceable.height, timePlaceable.height, dotPlaceable.height)
        val line2Y = line1Height + lineGap
        val line3Y = line2Y + subjectPlaceable.height + lineGap
        val line3Bottom = line3Y + previewPlaceable.height
        val line4Y = line3Bottom + tagTopGap
        val height = if (tagPlaceable != null) line4Y + tagPlaceable.height else line3Bottom

        layout(actualWidth, height) {
            val dotY = (line1Height - dotPlaceable.height) / 2
            dotPlaceable.placeRelative(0, dotY)
            senderPlaceable.placeRelative(
                x = dotPlaceable.width,
                y = (line1Height - senderPlaceable.height) / 2,
            )
            timePlaceable.placeRelative(
                x = (actualWidth - timePlaceable.width).coerceAtLeast(0),
                y = (line1Height - timePlaceable.height) / 2,
            )
            subjectPlaceable.placeRelative(0, line2Y)
            previewPlaceable.placeRelative(0, line3Y)
            tagPlaceable?.placeRelative(0, line4Y)
        }
    }
}
