package com.ainscel.ainsmail.ui.detail

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.ui.mailbox.MailDetailUi
import com.ainscel.ainsmail.ui.shell.LocalDetailFullscreen
import com.ainscel.ainsmail.ui.shell.LocalSplitResize
import com.ainscel.ainsmail.ui.shell.MailCapsuleHeight
import com.ainscel.ainsmail.ui.shell.MailChromeInset
import com.ainscel.ainsmail.ui.shell.MailRoundButton
import com.ainscel.ainsmail.ui.shell.SplitFullscreenButton
import com.ainscel.ainsmail.ui.shell.holdWidthUntilSettled
import kotlin.math.abs
import kotlin.math.roundToInt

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
    onSettledHeaderHeightChanged: (String, Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val fullscreen = LocalDetailFullscreen.current
    val splitResize = LocalSplitResize.current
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
            showFullscreen = fullscreen != null,
        )

        var fadedToken by remember(mailId) { mutableLongStateOf(-1L) }
        val handoffMarkdown = htmlReady?.handoffMarkdown?.takeIf { fadedToken != htmlReady.loadToken }
        val markdownScroll = remember(mailId) { ScrollState(0) }
        val headerScroll = remember(mailId) { DetailHeaderScrollState() }
        val showFloatingHeader = showHtml || activeBody is ReaderBodyState.LoadingHtml
        val onHeaderHeight: (Int) -> Unit = { heightPx ->
            if (heightPx > 0) {
                headerScroll.updateHeaderHeight(heightPx)
                webHost.onHeaderMetrics(mailId, heightPx)
                if (splitResize?.isResizing() != true) {
                    onSettledHeaderHeightChanged(mailId, heightPx)
                }
            }
        }
        // 非原版式态（如切信、清缓存或退回 Markdown）时复位标题偏移，防止残留旧滚动偏移。
        LaunchedEffect(mailId, showHtml) {
            if (!showHtml) headerScroll.reset()
        }
        // 后台释放并重新创建 WebView 后，重放当前邮件已测得的标题高度，避免加载一直等高度回报。
        LaunchedEffect(mailId, reader.webCreated, headerScroll.headerHeightPx) {
            if (reader.webCreated && headerScroll.headerHeightPx > 0) {
                webHost.onHeaderMetrics(mailId, headerScroll.headerHeightPx)
            }
        }

        Box(Modifier.fillMaxSize().clipToBounds()) {
            // 唯一 WebView 始终以 View.VISIBLE 占满全高度并作为唯一滚动引擎；
            // HTML 顶部自带与原生标题 1:1 等高的占位，原生标题仅在绘制阶段按 scrollY 平移。
            if (reader.webCreated && !detail.isSample) {
                SingleWebViewSlot(
                    webHost = webHost,
                    interactive = showHtml && handoffMarkdown == null,
                    headerScroll = headerScroll,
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
                        body = activeBody,
                        scroll = markdownScroll,
                        bottomClearance = clearance,
                        onHeaderHeight = onHeaderHeight,
                    )
                }
            } else if (handoffMarkdown != null) {
                val topOffset = with(LocalDensity.current) { headerScroll.headerHeightPx.toDp() }
                FadingMarkdownCover(
                    mailId = mailId,
                    loadToken = htmlReady.loadToken,
                    markdown = handoffMarkdown,
                    scroll = markdownScroll,
                    bottomClearance = clearance,
                    modifier = Modifier.padding(top = topOffset),
                    onFaded = { fadedToken = htmlReady.loadToken },
                )
            }

            if (showFloatingHeader) {
                DetailHeaderBlock(
                    mailId = mailId,
                    detail = detail,
                    onHeaderHeight = onHeaderHeight,
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopStart)
                        .graphicsLayer { translationY = -headerScroll.headerOffsetPx }
                        .background(MaterialTheme.colorScheme.background)
                        .forwardHeaderDragToWeb(
                            enabled = showHtml && handoffMarkdown == null,
                            onScrollBy = webHost::scrollBy,
                            onFlingBy = webHost::flingBy,
                        ),
                )
            }
        }

        // 从下往上是全屏（宽屏时）、编辑、删除、按原版式查看、加载图片。最底下那颗和列表分类胶囊处于同一高度。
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
            SplitFullscreenButton()
        }
    }
}

@Composable
private fun DetailHeaderContent(
    mailId: String,
    detail: MailDetailUi,
    onHeaderHeight: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentHeightCallback = rememberUpdatedState(onHeaderHeight)
    var measuredHeight by remember { mutableIntStateOf(0) }
    // 宽屏切信若两封信标题完全一致或等高，onGloballyPositioned 可能不重触发；
    // 通过 LaunchedEffect(mailId, measuredHeight) 确保每封信必回报一次已测高度。
    LaunchedEffect(mailId, measuredHeight) {
        if (measuredHeight > 0) currentHeightCallback.value(measuredHeight)
    }
    Column(
        modifier
            .fillMaxWidth()
            .clipToBounds()
            .holdWidthUntilSettled()
            .onGloballyPositioned { coords ->
                val height = coords.size.height
                if (height > 0 && measuredHeight != height) {
                    measuredHeight = height
                }
            }
            .padding(horizontal = 20.dp, vertical = 16.dp),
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
    mailId: String,
    detail: MailDetailUi,
    onHeaderHeight: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    SelectionContainer(modifier) {
        DetailHeaderContent(
            mailId = mailId,
            detail = detail,
            onHeaderHeight = onHeaderHeight,
        )
    }
}

/**
 * 在原生标题区直接上下滑动时，按窗口坐标计算稳定增量并交给 WebView 唯一滚动引擎，
 * 避免节点自身随 graphicsLayer 平移导致的坐标反馈抖动；长按选词不受影响。
 */
@Composable
private fun Modifier.forwardHeaderDragToWeb(
    enabled: Boolean,
    onScrollBy: (Int) -> Unit,
    onFlingBy: (Int) -> Unit,
): Modifier {
    val coordsRef = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val currentScroll = rememberUpdatedState(onScrollBy)
    val currentFling = rememberUpdatedState(onFlingBy)
    return this
        .onGloballyPositioned { coordsRef[0] = it }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.isConsumed) return@awaitEachGesture
                val startPos = coordsRef[0]?.localToWindow(down.position) ?: down.position
                var lastY = startPos.y
                var dragging = false
                val velocity = VelocityTracker()
                velocity.addPosition(down.uptimeMillis, Offset(0f, startPos.y))
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    // 子级 SelectionContainer 选词拖动已消费手势时立即停止转发，避免带着底层正文一起滚。
                    if (change.isConsumed) break
                    if (!change.pressed) {
                        if (dragging) {
                            val vy = -velocity.calculateVelocity().y
                            currentFling.value(vy.roundToInt())
                        }
                        break
                    }
                    val currentPos = coordsRef[0]?.localToWindow(change.position) ?: change.position
                    val dyTotal = currentPos.y - startPos.y
                    val dxTotal = currentPos.x - startPos.x
                    if (!dragging && abs(dyTotal) > slop && abs(dyTotal) > abs(dxTotal)) {
                        dragging = true
                    }
                    if (dragging) {
                        val deltaY = lastY - currentPos.y
                        velocity.addPosition(change.uptimeMillis, Offset(0f, currentPos.y))
                        change.consume()
                        if (deltaY != 0f) currentScroll.value(deltaY.roundToInt())
                    }
                    lastY = currentPos.y
                }
            }
        }
}

@Composable
private fun SingleWebViewSlot(
    webHost: MailWebHost,
    interactive: Boolean,
    headerScroll: DetailHeaderScrollState,
    onSettledWidthChanged: (Int) -> Unit,
) {
    val splitResize = LocalSplitResize.current
    val currentWidthCallback = rememberUpdatedState(onSettledWidthChanged)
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
            }
        },
        update = { frame ->
            frame.headerScroll = headerScroll
            webHost.attachTo(frame, frame.context, interactive = interactive)
        },
        onRelease = { frame ->
            frame.onWidthChanged = null
            frame.headerScroll = null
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
    body: ReaderBodyState,
    scroll: ScrollState,
    bottomClearance: Dp,
    onHeaderHeight: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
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
                DetailHeaderContent(
                    mailId = mailId,
                    detail = detail,
                    onHeaderHeight = onHeaderHeight,
                )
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
    scroll: ScrollState,
    bottomClearance: Dp,
    onFaded: () -> Unit,
    modifier: Modifier = Modifier,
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
        body = ReaderBodyState.Markdown(markdown),
        scroll = scroll,
        bottomClearance = bottomClearance,
        onHeaderHeight = {},
        modifier = modifier.graphicsLayer { this.alpha = alpha.value },
    )
}

private fun actionClearance(
    showOriginal: Boolean,
    showImages: Boolean,
    showFullscreen: Boolean,
): Dp {
    var count = 2
    if (showOriginal) count++
    if (showImages) count++
    if (showFullscreen) count++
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
