package com.ainscel.ainsmail.security

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface GmailTokenRefreshResult {
    data class Refreshed(val credentials: ProviderCredentials.Gmail) : GmailTokenRefreshResult
    data object NeedsReauth : GmailTokenRefreshResult
    data class TransientFailure(val reason: String) : GmailTokenRefreshResult
}

/**
 * Gmail 访问令牌静默续期协调器：
 * - 按账号加锁，避免首拉、实时同步、正文管道并发触发多次 Play 授权；
 * - 锁内二次检查最新凭证，已被并发请求刷新的直接复用；
 * - 若 Play 返回与刚被 IMAP 拒签相同的旧令牌，不再死循环重试，直接上报需重登。
 */
class GmailTokenRefresher(
    private val readCredentials: (String) -> ProviderCredentials?,
    private val saveAccessToken: (id: String, accessToken: String, expiresAtEpochMs: Long) -> AccountWrite,
    private val requestToken: suspend (email: String) -> GmailSilentRefresh,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val onWarn: (step: String, detail: String) -> Unit = LoginLog::w,
) {
    constructor(context: Context, book: AccountBook) : this(
        readCredentials = book::credentialsFor,
        saveAccessToken = book::updateGmailAccess,
        requestToken = { email -> authorizeGmailSilently(context.applicationContext, email) },
    )

    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun refresh(
        accountId: String,
        rejectedToken: String? = null,
    ): GmailTokenRefreshResult {
        val mutex = locks.computeIfAbsent(accountId) { Mutex() }
        return mutex.withLock {
            val current = readCredentials(accountId) as? ProviderCredentials.Gmail
                ?: return@withLock GmailTokenRefreshResult.TransientFailure("missing_credentials")
            if (!gmailAccessExpired(current.expiresAtEpochMs, nowEpochMs()) &&
                current.accessToken != rejectedToken
            ) {
                return@withLock GmailTokenRefreshResult.Refreshed(current)
            }
            when (val silent = requestToken(current.address)) {
                GmailSilentRefresh.NeedsInteraction -> GmailTokenRefreshResult.NeedsReauth
                is GmailSilentRefresh.TransientFailure ->
                    GmailTokenRefreshResult.TransientFailure(silent.reason)
                is GmailSilentRefresh.Ok -> {
                    if (rejectedToken != null && silent.accessToken == rejectedToken) {
                        onWarn("silent_refresh", "unchanged_rejected_token")
                        return@withLock GmailTokenRefreshResult.NeedsReauth
                    }
                    val written = saveAccessToken(accountId, silent.accessToken, silent.expiresAtEpochMs)
                    if (written !is AccountWrite.Saved) {
                        onWarn("silent_refresh", "save_failed=${written::class.simpleName}")
                        return@withLock GmailTokenRefreshResult.TransientFailure("save_failed")
                    }
                    GmailTokenRefreshResult.Refreshed(
                        ProviderCredentials.Gmail(
                            address = current.address,
                            accessToken = silent.accessToken,
                            expiresAtEpochMs = silent.expiresAtEpochMs,
                        ),
                    )
                }
            }
        }
    }
}
