package com.ainscel.ainsmail.data.imap

import com.ainscel.ainsmail.security.AccountBook
import com.ainscel.ainsmail.security.GmailTokenRefreshResult
import com.ainscel.ainsmail.security.GmailTokenRefresher
import com.ainscel.ainsmail.security.ProviderCredentials
import com.ainscel.ainsmail.security.gmailAccessExpired

/**
 * 统一的 IMAP 连接入口，自动衔接 Gmail Play 静默续期：
 * 1. Gmail 令牌本地已过期时，先静默续期再建连；
 * 2. 本地未过期但服务器拒签时，强制静默续期并重连一次；
 * 3. 网络/超时类续期故障返回 [ImapConnectResult.Failed]，不误报登录失效。
 */
class ImapConnector(
    private val readCredentials: (String) -> ProviderCredentials?,
    private val refreshGmail: suspend (accountId: String, rejectedToken: String?) -> GmailTokenRefreshResult,
    private val openStore: (ProviderCredentials) -> ImapConnectResult = ::openImapStore,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        book: AccountBook,
        gmailRefresher: GmailTokenRefresher,
    ) : this(
        readCredentials = book::credentialsFor,
        refreshGmail = gmailRefresher::refresh,
    )

    suspend fun open(accountId: String): ImapConnectResult {
        val initial = readCredentials(accountId)
            ?: return ImapConnectResult.Failed("missing_credentials")
        if (initial !is ProviderCredentials.Gmail) {
            return openStore(initial)
        }
        val active = if (gmailAccessExpired(initial.expiresAtEpochMs, nowEpochMs())) {
            when (val refreshed = refreshGmail(accountId, null)) {
                is GmailTokenRefreshResult.Refreshed -> refreshed.credentials
                GmailTokenRefreshResult.NeedsReauth -> return ImapConnectResult.NeedsReauth
                is GmailTokenRefreshResult.TransientFailure ->
                    return ImapConnectResult.Failed("gmail_refresh_${refreshed.reason}")
            }
        } else {
            initial
        }
        val first = openStore(active)
        if (first !is ImapConnectResult.NeedsReauth) return first
        if (active !== initial) return ImapConnectResult.NeedsReauth
        return when (val refreshed = refreshGmail(accountId, active.accessToken)) {
            is GmailTokenRefreshResult.Refreshed -> openStore(refreshed.credentials)
            GmailTokenRefreshResult.NeedsReauth -> ImapConnectResult.NeedsReauth
            is GmailTokenRefreshResult.TransientFailure ->
                ImapConnectResult.Failed("gmail_refresh_${refreshed.reason}")
        }
    }
}
