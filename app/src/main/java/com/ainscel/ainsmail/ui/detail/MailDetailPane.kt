package com.ainscel.ainsmail.ui.detail

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.ui.mailbox.MailDetailUi
import com.ainscel.ainsmail.ui.shell.LocalDetailFullscreen
import com.ainscel.ainsmail.ui.shell.LocalSplitResize
import com.ainscel.ainsmail.ui.shell.MailCapsuleHeight
import com.ainscel.ainsmail.ui.shell.MailChromeInset
import com.ainscel.ainsmail.ui.shell.MailRoundButton
import com.ainscel.ainsmail.ui.shell.SplitFullscreenButton
import com.ainscel.ainsmail.ui.shell.holdWidthUntilSettled

private val DetailActionGap = 8.dp
private const val MarkdownHandoffMs = 220

@Composable
fun MailDetailPane(
    mailId: String,
    detail: MailDetailUi?,
    reader: ReaderUiState,
    webHost: MailWebHost,
    onOriginalLayout: () -> Unit,
    onLoadImages: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSettledWidthChanged: (Int) -> Unit,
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

        // 切信首帧在 LaunchedEffect 之前先用安全占位，杜绝上一封的 HtmlReady 漏出一帧。
        val activeBody = when {
            detail.isSample -> ReaderBodyState.Markdown(detail.sampleBody.orEmpty())
            reader.mailId != mailId -> if (reader.webCreated) ReaderBodyState.LoadingHtml else ReaderBodyState.Waiting
            else -> reader.body
        }
        val htmlReady = activeBody as? ReaderBodyState.HtmlReady
        val showHtml = htmlReady != null
        val canLoadImages = !detail.isSample && reader.mailId == mailId && reader.canLoadImages
        val imagesBusy = !detail.isSample && reader.mailId == mailId && reader.imagesBusy
        val originalBusy = !detail.isSample && reader.mailId == mailId && reader.originalBusy
        val clearance = actionClearance(
            showOriginal = activeBody is ReaderBodyState.Markdown,
            showImages = canLoadImages,
        )

        var fadedToken by remember(mailId) { mutableLongStateOf(-1L) }
        val handoffMarkdown = htmlReady?.handoffMarkdown?.takeIf { fadedToken != htmlReady.loadToken }
        val headerScroll = remember(mailId) { DetailHeaderScrollState() }
        val scrollHostRef = remember { arrayOfNulls<TouchGatedFrameLayout>(1) }
        val useLinkedHeader = showHtml || activeBody is ReaderBodyState.LoadingHtml

        LinkedHeaderBodyLayout(
            scrollState = headerScroll,
            enabled = useLinkedHeader,
            header = {
                if (useLinkedHeader) {
                    val dragState = rememberDraggableState { delta ->
                        scrollHostRef[0]?.dragFromHeader(-delta)
                    }
                    DetailHeaderBlock(
                        detail = detail,
                        hasFullscreenButton = fullscreen != null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.background)
                            .draggable(
                                state = dragState,
                                orientation = Orientation.Vertical,
                                enabled = showHtml && handoffMarkdown == null,
                                onDragStopped = { velocity ->
                                    scrollHostRef[0]?.flingFromHeader(-velocity)
                                },
                            ),
                    )
                }
            },
            body = {
                Box(Modifier.fillMaxSize().clipToBounds()) {
                    // 唯一 WebView 始终以 View.VISIBLE 位于底层；占满全高度，与原生标题联动滚动。
                    if (reader.webCreated && !detail.isSample) {
                        SingleWebViewSlot(
                            webHost = webHost,
                            interactive = showHtml && handoffMarkdown == null,
                            headerScroll = headerScroll,
                            onHostChanged = { scrollHostRef[0] = it },
                            onSettledWidthChanged = onSettledWidthChanged,
                        )
                    }
                    if (htmlReady == null) {
                        if (activeBody is ReaderBodyState.LoadingHtml) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background),
                            )
                        } else {
                            MarkdownOrStatusCover(
                                mailId = mailId,
                                detail = detail,
                                hasFullscreenButton = fullscreen != null,
                                body = activeBody,
                                bottomClearance = clearance,
                            )
                        }
                    } else if (handoffMarkdown != null) {
                        FadingMarkdownCover(
                            mailId = mailId,
                            loadToken = htmlReady.loadToken,
                            markdown = handoffMarkdown,
                            bottomClearance = clearance,
                            onFaded = { fadedToken = htmlReady.loadToken },
                        )
                    }
                }
            },
        )

        SplitFullscreenButton(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = MailChromeInset, end = MailChromeInset),
        )
        // 从下往上是编辑、删除、按原版式查看、加载图片。最底下那颗和列表分类胶囊处于同一高度。
        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = MailChromeInset, bottom = MailChromeInset),
            verticalArrangement = Arrangement.spacedBy(DetailActionGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (canLoadImages) {
                MailRoundButton(
                    icon = MailIcons.Image,
                    description = stringResource(R.string.detail_images),
                    onClick = onLoadImages,
                    busy = imagesBusy,
                )
            }
            if (activeBody is ReaderBodyState.Markdown) {
                MailRoundButton(
                    icon = MailIcons.OpenInNew,
                    description = stringResource(R.string.detail_original),
                    onClick = onOriginalLayout,
                    busy = originalBusy,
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

/**
 * 标题与正文的联动布局：
 * - [enabled] 为 true（原版式 / 加载态）时，Body 始终按全高度 H 测量一次，
 *   滚动过程只在 placement 阶段按 headerOffsetPx 平移，绝不重测 WebView；
 * - [enabled] 为 false（Markdown / 等待 / 失败态）时，标题直接随 Markdown 在同一 Scroll 中滚动。
 */
@Composable
private fun LinkedHeaderBodyLayout(
    scrollState: DetailHeaderScrollState,
    enabled: Boolean,
    header: @Composable () -> Unit,
    body: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Layout(
        contents = listOf(header, body),
        modifier = modifier
            .fillMaxSize()
            .clipToBounds(),
    ) { (headerMeasurables, bodyMeasurables), constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val headerPlaceables = headerMeasurables.map {
            it.measure(constraints.copy(minWidth = width, maxWidth = width, minHeight = 0))
        }
        val headerHeight = if (enabled) headerPlaceables.maxOfOrNull { it.height } ?: 0 else 0
        scrollState.updateHeaderHeight(headerHeight)
        val bodyPlaceables = bodyMeasurables.map {
            it.measure(
                constraints.copy(
                    minWidth = width,
                    maxWidth = width,
                    minHeight = height,
                    maxHeight = height,
                ),
            )
        }
        layout(width, height) {
            val offset = if (enabled) scrollState.headerOffsetPx.roundToInt() else 0
            bodyPlaceables.forEach { it.placeRelative(0, headerHeight - offset) }
            headerPlaceables.forEach { it.placeRelative(0, -offset) }
        }
    }
}

@Composable
private fun DetailHeaderContent(
    detail: MailDetailUi,
    hasFullscreenButton: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.padding(
            start = 20.dp,
            end = 20.dp + if (hasFullscreenButton) MailCapsuleHeight else 0.dp,
            top = 16.dp,
            bottom = 16.dp,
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

@Composable
private fun DetailHeaderBlock(
    detail: MailDetailUi,
    hasFullscreenButton: Boolean,
    modifier: Modifier = Modifier,
) {
    SelectionContainer(modifier) {
        DetailHeaderContent(detail = detail, hasFullscreenButton = hasFullscreenButton)
    }
}

@Composable
private fun SingleWebViewSlot(
    webHost: MailWebHost,
    interactive: Boolean,
    headerScroll: DetailHeaderScrollState,
    onHostChanged: (TouchGatedFrameLayout?) -> Unit,
    onSettledWidthChanged: (Int) -> Unit,
) {
    val splitResize = LocalSplitResize.current
    val currentWidthCallback = rememberUpdatedState(onSettledWidthChanged)
    val currentHostCallback = rememberUpdatedState(onHostChanged)
    AndroidView(
        factory = { context ->
            TouchGatedFrameLayout(context).apply {
                this.headerScroll = headerScroll
                onWidthChanged = { widthPx ->
                    webHost.onContainerWidth(this, widthPx)
                    if (splitResize?.isResizing() != true) {
                        currentWidthCallback.value(widthPx)
                    }
                }
                webHost.attachTo(this, context, interactive = interactive)
                currentHostCallback.value(this)
            }
        },
        update = { frame ->
            frame.headerScroll = headerScroll
            webHost.attachTo(frame, frame.context, interactive = interactive)
            currentHostCallback.value(frame)
        },
        onRelease = { frame ->
            frame.onWidthChanged = null
            frame.headerScroll = null
            currentHostCallback.value(null)
            webHost.detachFrom(frame)
        },
        modifier = Modifier
            .fillMaxSize()
            .holdWidthUntilSettled(),
    )
}

@Composable
private fun MarkdownOrStatusCover(
    mailId: String,
    detail: MailDetailUi?,
    hasFullscreenButton: Boolean,
    body: ReaderBodyState,
    bottomClearance: Dp,
    modifier: Modifier = Modifier,
) {
    val scroll = remember(mailId) { ScrollState(0) }
    SelectionContainer(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll),
        ) {
            if (detail != null) {
                DetailHeaderContent(detail = detail, hasFullscreenButton = hasFullscreenButton)
            }
            Column(Modifier.padding(horizontal = 20.dp)) {
                when (body) {
                    ReaderBodyState.Waiting -> Text(
                        text = stringResource(R.string.detail_body_waiting),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ReaderBodyState.Failed -> Text(
                        text = stringResource(R.string.detail_body_failed),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    is ReaderBodyState.Markdown -> ReadingMarkdownText(body.text)
                    ReaderBodyState.LoadingHtml,
                    is ReaderBodyState.HtmlReady,
                    -> Unit
                }
                Spacer(Modifier.height(bottomClearance))
            }
        }
    }
}

/** 仅淡出上层 Markdown 遮罩，底层 WebView 不做透明或缩放变换。 */
@Composable
private fun FadingMarkdownCover(
    mailId: String,
    loadToken: Long,
    markdown: String,
    bottomClearance: Dp,
    onFaded: () -> Unit,
) {
    val alpha = remember(mailId, loadToken) { Animatable(1f) }
    val currentOnFaded = rememberUpdatedState(onFaded)
    LaunchedEffect(mailId, loadToken) {
        alpha.animateTo(0f, tween(durationMillis = MarkdownHandoffMs))
        currentOnFaded.value()
    }
    MarkdownOrStatusCover(
        mailId = mailId,
        detail = null,
        hasFullscreenButton = false,
        body = ReaderBodyState.Markdown(markdown),
        bottomClearance = bottomClearance,
        modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
    )
}

private fun actionClearance(showOriginal: Boolean, showImages: Boolean): Dp {
    var count = 2
    if (showOriginal) count++
    if (showImages) count++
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
