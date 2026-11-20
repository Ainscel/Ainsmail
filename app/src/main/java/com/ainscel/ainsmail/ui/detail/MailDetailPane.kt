package com.ainscel.ainsmail.ui.detail

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.ui.mailbox.DetailReading
import com.ainscel.ainsmail.ui.mailbox.MailDetailUi
import com.ainscel.ainsmail.ui.shell.LocalDetailFullscreen
import com.ainscel.ainsmail.ui.shell.MailCapsuleHeight
import com.ainscel.ainsmail.ui.shell.MailChromeInset
import com.ainscel.ainsmail.ui.shell.MailRoundButton
import com.ainscel.ainsmail.ui.shell.SplitFullscreenButton

private val DetailActionGap = 8.dp

@Composable
fun MailDetailPane(
    mailId: String,
    detail: MailDetailUi?,
    webHost: MailWebHost,
    webRevision: Int,
    onOriginalLayout: () -> Unit,
    onImages: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fullscreen = LocalDetailFullscreen.current
    Box(modifier.fillMaxSize()) {
        if (detail == null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Text(
                    text = stringResource(R.string.detail_missing),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            return@Box
        }
        val showHtml = detail.reading is DetailReading.Html
        Column(Modifier.fillMaxSize()) {
            SelectionContainer(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(
                        start = 20.dp,
                        end = 20.dp + if (fullscreen != null) MailCapsuleHeight else 0.dp,
                        top = 16.dp,
                    ),
                ) {
                    Text(text = detail.subject, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = detail.fromName,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = detail.metaLine,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 16.dp),
            ) {
                // 两份都按正文区的尺寸测量。原版式时叠在一起，当前这份盖住正在载的那份。
                // 底部让出圆形按钮，WebView 不再盖住它们。
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(bottom = if (showHtml) actionClearance(detail) else 0.dp),
                ) {
                    WebSlots(
                        webHost = webHost,
                        webRevision = webRevision,
                        frontSlot = detail.frontSlot,
                        visible = showHtml,
                    )
                }
                if (!showHtml) {
                    val scroll = remember(mailId) { ScrollState(0) }
                    SelectionContainer(Modifier.fillMaxSize()) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(scroll)
                                .padding(horizontal = 20.dp),
                        ) {
                            when (val reading = detail.reading) {
                                DetailReading.Waiting -> Text(
                                    text = stringResource(R.string.detail_body_waiting),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                DetailReading.Failed -> Text(
                                    text = stringResource(R.string.detail_body_failed),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                is DetailReading.Markdown -> ReadingMarkdownText(reading.text)
                                DetailReading.Html -> Unit
                            }
                            Spacer(Modifier.height(actionClearance(detail)))
                        }
                    }
                }
            }
        }
        SplitFullscreenButton(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = MailChromeInset, end = MailChromeInset),
        )
        // 从下往上是编辑、删除、按原版式查看，图片在原版式之上。最底下那颗和列表分类胶囊处于同一高度。
        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = MailChromeInset, bottom = MailChromeInset),
            verticalArrangement = Arrangement.spacedBy(DetailActionGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (detail.showImages) {
                MailRoundButton(
                    icon = MailIcons.Image,
                    description = stringResource(R.string.detail_images),
                    onClick = onImages,
                    busy = detail.imagesBusy,
                )
            }
            if (detail.reading is DetailReading.Markdown) {
                MailRoundButton(
                    icon = MailIcons.OpenInNew,
                    description = stringResource(R.string.detail_original),
                    onClick = onOriginalLayout,
                    busy = detail.originalBusy,
                )
            }
            MailRoundButton(
                icon = Icons.Filled.Delete,
                description = stringResource(R.string.list_delete),
                onClick = onDelete,
            )
            MailRoundButton(
                icon = Icons.Filled.Edit,
                description = stringResource(R.string.detail_edit),
                onClick = onEdit,
            )
        }
    }
}

@Composable
private fun WebSlots(
    webHost: MailWebHost,
    webRevision: Int,
    frontSlot: Int?,
    visible: Boolean,
) {
    // 创建发生在组合外。修订号变了才重新看哪一槽已经有实例。
    val present = remember(webRevision) {
        (0..1).filter { webHost.viewOrNull(it) != null }
    }
    for (slot in present) {
        val web = webHost.viewOrNull(slot) ?: continue
        val onTop = visible && slot == frontSlot
        key(slot) {
            AndroidView(
                factory = { context ->
                    val frame = FrameLayout(context).apply {
                        clipChildren = true
                        clipToPadding = true
                    }
                    (web.parent as? ViewGroup)?.removeView(web)
                    frame.addView(
                        web,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    frame
                },
                update = { frame ->
                    val shown = if (visible) View.VISIBLE else View.INVISIBLE
                    frame.visibility = shown
                    frame.getChildAt(0)?.visibility = shown
                    if (onTop) frame.bringToFront()
                },
                onRelease = { frame ->
                    frame.removeAllViews()
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun actionClearance(detail: MailDetailUi): Dp {
    var count = 2
    if (detail.reading is DetailReading.Markdown) count++
    if (detail.showImages) count++
    return MailCapsuleHeight * count + DetailActionGap * (count - 1) + MailChromeInset + 8.dp
}

@Composable
fun ComposePlaceholder(
    replySubject: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        androidx.compose.material3.TextButton(onClick = onBack) {
            Text(stringResource(R.string.settings_back))
        }
        Text(text = stringResource(R.string.compose_title), style = MaterialTheme.typography.headlineSmall)
        Text(
            text = stringResource(R.string.compose_pending),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (replySubject != null) {
            Text(text = stringResource(R.string.compose_reply, replySubject))
        }
    }
}
