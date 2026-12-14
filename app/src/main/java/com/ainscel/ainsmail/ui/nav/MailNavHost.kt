package com.ainscel.ainsmail.ui.nav

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.ui.NavDisplay
import com.ainscel.ainsmail.data.prefs.AiPreferences
import com.ainscel.ainsmail.data.prefs.DisplayPreferences
import com.ainscel.ainsmail.model.Account
import com.ainscel.ainsmail.security.AccountBook
import com.ainscel.ainsmail.security.SecretStore
import com.ainscel.ainsmail.ui.detail.ComposePlaceholder
import com.ainscel.ainsmail.ui.detail.MailDetailPane
import com.ainscel.ainsmail.ui.detail.MailReaderViewModel
import com.ainscel.ainsmail.ui.detail.MailWebHost
import com.ainscel.ainsmail.ui.list.MailListActions
import com.ainscel.ainsmail.ui.list.MailListPane
import com.ainscel.ainsmail.ui.mailbox.MailboxIntent
import com.ainscel.ainsmail.ui.mailbox.MailboxViewModel
import com.ainscel.ainsmail.ui.settings.SettingsHomePane
import com.ainscel.ainsmail.ui.settings.SettingsSection
import com.ainscel.ainsmail.ui.settings.SettingsSectionPane
import com.ainscel.ainsmail.ui.settings.TagSettingsPort
import com.ainscel.ainsmail.ui.shell.OverlayController
import com.ainscel.ainsmail.ui.shell.PageSurface
import kotlinx.coroutines.CoroutineScope

@Composable
internal fun MailNavHost(
    mailbox: MailboxViewModel,
    reader: MailReaderViewModel,
    webHost: MailWebHost,
    book: AccountBook,
    secrets: SecretStore,
    display: DisplayPreferences,
    aiPrefs: AiPreferences,
    tagPort: TagSettingsPort,
    onRelogin: (Account) -> Unit,
    backStack: NavBackStack<NavKey>,
    overlay: OverlayController,
    scope: CoroutineScope,
    strategy: SceneStrategy<NavKey>,
    onUnavailable: (UnavailableKind) -> Unit,
    onExit: () -> Unit,
    onScrollActive: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    NavDisplay(
        backStack = backStack,
        modifier = modifier.fillMaxSize(),
        onBack = {
            if (backStack.size > 1) {
                backStack.removeLastOrNull()
            } else {
                onExit()
            }
        },
        sceneStrategies = listOf(strategy),
        entryProvider = entryProvider {
            entry<MailListRoute>(
                metadata = TwoPaneStrategy.primaryPane(PrimaryEmpty.Detail),
            ) {
                PageSurface {
                    val actions = remember(mailbox, backStack, overlay, scope) {
                        MailListActions(
                            onIntent = mailbox::onIntent,
                            onOpenMail = { id ->
                                mailbox.perform(MailboxIntent.MarkMailRead(id))
                                openMail(backStack, id)
                            },
                            onCompose = { backStack.add(ComposeRoute()) },
                            onOpenOverlay = { overlay.open(scope) },
                        )
                    }
                    MailListPane(
                        place = mailbox.place,
                        list = mailbox.list,
                        openMailId = backStack.filterIsInstance<MailDetailRoute>().lastOrNull()?.mailId,
                        actions = actions,
                        onScrollActive = onScrollActive,
                    )
                }
            }
            entry<MailDetailRoute>(
                clazzContentKey = { _ -> DETAIL_CONTENT_KEY },
                metadata = TwoPaneStrategy.secondaryPane(),
            ) { route ->
                PageSurface {
                    val detail = mailbox.detail(route.mailId)
                    LaunchedEffect(route.mailId, detail?.isSample) {
                        if (detail != null) {
                            mailbox.perform(MailboxIntent.MarkMailRead(route.mailId))
                            reader.openMail(
                                id = route.mailId,
                                sample = detail.isSample,
                                sampleBody = detail.sampleBody,
                            )
                        }
                    }
                    DisposableEffect(Unit) {
                        onDispose {
                            reader.closeMail()
                            webHost.clearDocument()
                        }
                    }
                    MailDetailPane(
                        mailId = route.mailId,
                        detail = detail,
                        reader = reader.uiState,
                        webHost = webHost,
                        onOriginalLayout = reader::requestOriginalLayout,
                        onLoadImages = reader::requestLoadImages,
                        onEdit = { onUnavailable(UnavailableKind.Edit) },
                        onDelete = {
                            mailbox.perform(MailboxIntent.DeleteMail(route.mailId))
                            backStack.removeAll { it is MailDetailRoute }
                        },
                        onSettledWidthChanged = reader::onSettledWidthChanged,
                        onSettledHeaderHeightChanged = reader::onSettledHeaderHeightChanged,
                    )
                }
            }
            entry<SettingsHomeRoute>(
                metadata = TwoPaneStrategy.primaryPane(PrimaryEmpty.Settings),
            ) {
                PageSurface {
                    SettingsHomePane(
                        selected = backStack.filterIsInstance<SettingsSectionRoute>().lastOrNull()?.section,
                        onBack = {
                            backStack.removeAll {
                                it is SettingsHomeRoute || it is SettingsSectionRoute
                            }
                        },
                        onOpen = { section -> openSettingsSection(backStack, section) },
                    )
                }
            }
            entry<SettingsSectionRoute>(metadata = TwoPaneStrategy.secondaryPane()) { route ->
                PageSurface {
                    SettingsSectionPane(
                        section = route.section,
                        book = book,
                        secrets = secrets,
                        display = display,
                        aiPrefs = aiPrefs,
                        tagPort = tagPort,
                        accounts = mailbox.savedAccounts,
                        reauthAccountIds = mailbox.reauthAccountIds,
                        onRelogin = onRelogin,
                        onClearMailCache = {
                            mailbox.clearMailCache()
                            webHost.clearDocument()
                            reader.onCacheCleared()
                        },
                        onBack = { backStack.removeLastOrNull() },
                    )
                }
            }
            entry<ComposeRoute> { route ->
                PageSurface {
                    ComposePlaceholder(
                        replySubject = route.mailId?.let(mailbox::subjectOf),
                        onBack = { backStack.removeLastOrNull() },
                    )
                }
            }
        },
    )
}

private fun openSettingsSection(
    backStack: NavBackStack<NavKey>,
    section: SettingsSection,
) {
    val current = backStack.lastOrNull()
    if (current is SettingsSectionRoute && current.section == section) return
    backStack.removeAll { it is SettingsSectionRoute }
    backStack.add(SettingsSectionRoute(section))
}

private const val DETAIL_CONTENT_KEY = "mail-detail"

/** 栈里只留一条正文。换信就地替换，组合不跟着邮件 id 拆掉。 */
private fun openMail(backStack: NavBackStack<NavKey>, id: String) {
    val index = backStack.indexOfLast { it is MailDetailRoute }
    if (index < 0) {
        backStack.add(MailDetailRoute(id))
        return
    }
    if ((backStack[index] as MailDetailRoute).mailId == id) return
    backStack[index] = MailDetailRoute(id)
}
