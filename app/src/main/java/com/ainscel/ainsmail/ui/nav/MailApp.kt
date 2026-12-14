package com.ainscel.ainsmail.ui.nav

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.rememberNavBackStack
import com.ainscel.ainsmail.R
import com.ainscel.ainsmail.data.AppGraph
import com.ainscel.ainsmail.data.mail.scheduleInboxSync
import com.ainscel.ainsmail.model.MailboxScope
import com.ainscel.ainsmail.model.Provider
import com.ainscel.ainsmail.ui.account.AccountLoginLayer
import com.ainscel.ainsmail.ui.account.AccountLoginViewModel
import com.ainscel.ainsmail.ui.detail.MailReaderViewModel
import com.ainscel.ainsmail.ui.detail.MailWebHost
import com.ainscel.ainsmail.ui.mailbox.MailboxIntent
import com.ainscel.ainsmail.ui.mailbox.MailboxViewModel
import com.ainscel.ainsmail.ui.shell.AccountOverlay
import com.ainscel.ainsmail.ui.shell.OverlayController
import com.ainscel.ainsmail.ui.shell.isWideWindow
import com.ainscel.ainsmail.ui.shell.rememberSplitFraction

@Composable
fun MailApp(
    modifier: Modifier = Modifier,
    debugOverlay: @Composable RowScope.() -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val graph = remember(appContext) { AppGraph.shared(appContext) }
    val secrets = graph.secrets
    val book = graph.book
    val display = graph.display
    val aiPrefs = graph.aiPrefs
    val mailStore = graph.mailStore
    val bodyWash = remember(graph) { buildBodyWash(graph) }
    val classifyPort = remember(graph) { buildClassifyPort(graph) }
    val tagPort = remember(graph) { buildTagSettingsPort(graph) }
    val mailboxFactory = remember(graph, bodyWash, classifyPort) {
        buildMailboxViewModelFactory(graph, bodyWash, classifyPort)
    }
    val mailbox = viewModel<MailboxViewModel>(factory = mailboxFactory)
    val webHost = remember { MailWebHost.shared() }
    val readerFactory = remember(graph, mailbox, webHost) {
        buildReaderViewModelFactory(graph, mailbox, webHost)
    }
    val reader = viewModel<MailReaderViewModel>(factory = readerFactory)
    val login = viewModel<AccountLoginViewModel>(factory = AccountLoginViewModel.factory(context, book))
    val chrome = mailbox.chrome
    val backStack = rememberNavBackStack(MailListRoute)
    val overlay = remember { OverlayController() }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val allAccounts = stringResource(R.string.account_all)
    var addDialog by rememberSaveable { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf<UnavailableHint?>(null) }
    val splitFraction = rememberSplitFraction()
    val tracker = remember { InteractionTracker() }

    ReaderLifecycleEffect(
        tracker = tracker,
        overlay = overlay,
        scope = scope,
        mailbox = mailbox,
        reader = reader,
        webHost = webHost,
        mailStore = mailStore,
        snackbarHostState = snackbarHostState,
    )
    LaunchedEffect(mailbox) {
        appContext.onlineNetwork().collect { mailbox.setOnline(it) }
    }
    LaunchedEffect(Unit) { scheduleInboxSync(appContext) }

    MailboxNoticeEffect(
        notice = chrome.notice,
        hostState = snackbarHostState,
        onUndo = { mailbox.perform(MailboxIntent.Undo) },
        onConsumed = { mailbox.perform(MailboxIntent.ConsumeNotice(it)) },
    )
    UnavailableHintEffect(
        hint = unavailable,
        hostState = snackbarHostState,
        onConsumed = { unavailable = null },
    )
    LaunchedEffect(login.saved.tick) {
        val saved = login.saved
        if (saved.tick == 0L) return@LaunchedEffect
        val id = saved.accountId ?: return@LaunchedEffect
        if (saved.updatedExisting) {
            mailbox.onCredentialsUpdated(id)
        } else {
            mailbox.perform(MailboxIntent.ClearReauth(id))
        }
    }
    LaunchedEffect(chrome.sectionMailIds) {
        val openId = backStack.filterIsInstance<MailDetailRoute>().lastOrNull()?.mailId ?: return@LaunchedEffect
        if (openId !in chrome.sectionMailIds) backStack.removeAll { it is MailDetailRoute }
    }
    OverlayBackHandler(overlay, scope)

    Box(modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { innerPadding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(innerPadding)) {
            val wide = isWideWindow(maxWidth)
            val strategy = rememberTwoPaneStrategy(wide, splitFraction) { tracker.resizing = it }
            val panelWidth = minOf(300.dp, maxWidth * 0.88f)
            val panelWidthPx = with(LocalDensity.current) { panelWidth.toPx() }
            Box(
                Modifier
                    .fillMaxSize()
                    .watchPress { tracker.pressed = it },
            ) {
                MailNavHost(
                    mailbox = mailbox,
                    reader = reader,
                    webHost = webHost,
                    book = book,
                    secrets = secrets,
                    display = display,
                    aiPrefs = aiPrefs,
                    tagPort = tagPort,
                    onRelogin = { account ->
                        when (account.provider) {
                            Provider.Gmail -> login.startGmail(account.address)
                            Provider.Qq -> login.openQq(account.address, account.name)
                        }
                    },
                    backStack = backStack,
                    overlay = overlay,
                    scope = scope,
                    strategy = strategy,
                    onUnavailable = { kind ->
                        unavailable = UnavailableHint(kind, System.nanoTime())
                    },
                    onExit = { (context as? Activity)?.finish() },
                    onScrollActive = { tracker.scrolling = it },
                )
                AccountOverlay(
                    progress = overlay::progress,
                    panelWidth = panelWidth,
                    panelWidthPx = panelWidthPx,
                    accounts = chrome.accounts,
                    selectedAccountId = (chrome.scope as? MailboxScope.Account)?.id,
                    currentName = chrome.selectedAccountName ?: allAccounts,
                    section = chrome.section,
                    onSelectAccount = { id ->
                        mailbox.perform(
                            MailboxIntent.SelectScope(
                                if (id == null) MailboxScope.All else MailboxScope.Account(id),
                            ),
                        )
                        overlay.close(scope)
                    },
                    onSelectSection = {
                        mailbox.perform(MailboxIntent.SelectSection(it))
                        overlay.close(scope)
                    },
                    onAdd = { addDialog = true },
                    onSettings = {
                        overlay.close(scope)
                        if (backStack.none { it is SettingsHomeRoute }) backStack.add(SettingsHomeRoute)
                    },
                    onClose = { overlay.close(scope) },
                )
            }
        }
        }
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
                .zIndex(100f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TemporaryRefreshPill(mailbox = mailbox)
            debugOverlay()
        }
    }

    if (addDialog) {
        AddAccountDialog(
            onDismiss = { addDialog = false },
            onLogin = {
                addDialog = false
                login.openProviders()
            },
            onGroup = {
                addDialog = false
                unavailable = UnavailableHint(UnavailableKind.Group, System.nanoTime())
            },
        )
    }
    AccountLoginLayer(
        login = login,
        snackbarHostState = snackbarHostState,
    )
}

/** 临时手动刷新按钮，放在「记帧」旁边；只在叶子内读 refreshing，不触发根部重组。 */
@Composable
private fun TemporaryRefreshPill(mailbox: MailboxViewModel) {
    val refreshing = mailbox.refreshing
    Surface(
        onClick = mailbox::refresh,
        enabled = !refreshing,
        shape = CircleShape,
        color = if (refreshing) Color(0xCC455A64) else Color(0xCC1B3A4B),
    ) {
        Text(
            text = if (refreshing) "刷新中" else "刷新",
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            color = Color.White,
        )
    }
}
