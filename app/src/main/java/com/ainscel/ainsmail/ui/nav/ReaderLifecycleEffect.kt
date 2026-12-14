package com.ainscel.ainsmail.ui.nav

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.data.mail.MailLocalStore
import com.ainscel.ainsmail.data.mail.MailSyncGate
import com.ainscel.ainsmail.ui.detail.MailReaderViewModel
import com.ainscel.ainsmail.ui.detail.MailWebHost
import com.ainscel.ainsmail.ui.detail.ReaderHint
import com.ainscel.ainsmail.ui.detail.ReaderHintKind
import com.ainscel.ainsmail.ui.detail.ReaderWebPolicy
import com.ainscel.ainsmail.ui.mailbox.MailboxViewModel
import com.ainscel.ainsmail.ui.shell.OverlayController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 隔离交互活跃状态的轻量容器。
 * 只在叶子级的 [ReaderLifecycleEffect] 内读取，避免按压、滚动、拖分界线触发 [MailApp] 根部重组。
 */
internal class InteractionTracker {
    var scrolling by mutableStateOf(false)
    var resizing by mutableStateOf(false)
    var pressed by mutableStateOf(false)
}

/**
 * 统一托管前台保活、快照暂停、单 WebView 空闲创建/加载、后台超时与低内存释放，以及阅读器提示。
 * 作为无 UI 子树的叶子 Composable 挂载，高频交互不会波及页面树重组。
 */
@Composable
internal fun ReaderLifecycleEffect(
    tracker: InteractionTracker,
    overlay: OverlayController,
    scope: CoroutineScope,
    mailbox: MailboxViewModel,
    reader: MailReaderViewModel,
    webHost: MailWebHost,
    mailStore: MailLocalStore,
    snackbarHostState: SnackbarHostState,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val processLifecycle = remember { ProcessLifecycleOwner.get().lifecycle }
    var appForeground by remember {
        mutableStateOf(processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    // 供生命周期/内存回调同步读取最新前后台态，后台释放不依赖暂停中的 Compose 重组。
    val foregroundRef = remember { booleanArrayOf(appForeground) }

    fun releaseWebView(inForeground: Boolean) {
        if (!webHost.isCreated) return
        reader.onWebReleased()
        if (!inForeground) {
            webHost.destroy()
            return
        }
        scope.launch {
            withFrameNanos { }
            if (!reader.uiState.webCreated) {
                webHost.destroy()
            }
        }
    }

    val listOrLayoutBusy = tracker.scrolling || tracker.resizing || overlay.animating
    LaunchedEffect(listOrLayoutBusy) {
        mailbox.setSnapshotPaused(listOrLayoutBusy)
    }

    val interactionBusy = listOrLayoutBusy || tracker.pressed
    LaunchedEffect(appForeground, interactionBusy, reader.idleTick) {
        // 息屏/后台期间不创建也不加载 WebView，避免后台释放后又立刻重建或与 destroy 竞态。
        if (!appForeground) return@LaunchedEffect
        if (interactionBusy) {
            reader.onInteractionBusy()
            return@LaunchedEffect
        }
        if (!reader.hasImmediateWebWork()) {
            delay(MailWebHost.IDLE_CREATE_MS)
            if (!appForeground || tracker.scrolling || tracker.resizing || overlay.animating || tracker.pressed) {
                reader.onInteractionBusy()
                return@LaunchedEffect
            }
        }
        when (val work = reader.nextIdleWork()) {
            null -> Unit
            ReaderWebPolicy.IdleWork.CreateWebView -> {
                reader.onWebCreated(webHost.create(context))
            }
            is ReaderWebPolicy.IdleWork.LoadHtml -> {
                // 防御性对齐：若底层实例已被释放，先同步状态机触发重建，避免永久卡在失败态。
                if (!webHost.isCreated) {
                    reader.onWebReleased()
                    return@LaunchedEffect
                }
                val html = reader.cachedHtmlFor(work.mailId) ?: try {
                    withContext(Dispatchers.IO) {
                        mailStore.readHtml(work.mailId)
                    }
                } catch (cancelled: CancellationException) {
                    reader.cancelPendingWebLoad(work.token)
                    throw cancelled
                }
                if (html == null || html.html.isBlank()) {
                    reader.onWebFirstFrame(work.token, ok = false, loadedWidthPx = 0)
                    return@LaunchedEffect
                }
                webHost.load(
                    mailId = work.mailId,
                    html = html.html,
                    allowsImages = html.allowsImages,
                    loadToken = work.token,
                ) { token, ok ->
                    reader.onWebFirstFrame(
                        token = token,
                        ok = ok,
                        loadedWidthPx = webHost.loadedWidthPx,
                        loadedHeaderHeightPx = webHost.loadedHeaderHeightPx,
                    )
                }
            }
        }
    }

    DisposableEffect(processLifecycle, mailbox) {
        var releaseJob: Job? = null
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    releaseJob?.cancel()
                    foregroundRef[0] = true
                    appForeground = true
                    MailSyncGate.foreground = true
                    mailbox.setForeground(true)
                }
                Lifecycle.Event.ON_STOP -> {
                    foregroundRef[0] = false
                    appForeground = false
                    MailSyncGate.foreground = false
                    mailbox.setForeground(false)
                    releaseJob?.cancel()
                    releaseJob = scope.launch {
                        delay(MailWebHost.BACKGROUND_RELEASE_MS)
                        releaseWebView(inForeground = foregroundRef[0])
                    }
                }
                else -> Unit
            }
        }
        processLifecycle.addObserver(observer)
        if (processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            foregroundRef[0] = true
            appForeground = true
            MailSyncGate.foreground = true
            mailbox.setForeground(true)
        }
        onDispose {
            releaseJob?.cancel()
            processLifecycle.removeObserver(observer)
            foregroundRef[0] = false
            appForeground = false
            MailSyncGate.foreground = false
            mailbox.setForeground(false)
        }
    }

    DisposableEffect(appContext) {
        val callbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() {
                releaseWebView(inForeground = foregroundRef[0])
            }
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                    level == ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                    level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                ) {
                    releaseWebView(inForeground = foregroundRef[0])
                }
            }
        }
        appContext.registerComponentCallbacks(callbacks)
        onDispose { appContext.unregisterComponentCallbacks(callbacks) }
    }

    ReaderHintEffect(
        hint = reader.uiState.hint,
        hostState = snackbarHostState,
        onConsumed = reader::consumeHint,
    )
}

/** 只观察按下，不消费事件。列表滑动和按钮点击照常发生。 */
@Composable
internal fun Modifier.watchPress(onPressed: (Boolean) -> Unit): Modifier {
    val current = rememberUpdatedState(onPressed)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                current.value(event.changes.any { it.pressed })
            }
        }
    }
}

@Composable
private fun ReaderHintEffect(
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
