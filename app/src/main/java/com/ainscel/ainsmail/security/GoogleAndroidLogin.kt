package com.ainscel.ainsmail.security

import android.accounts.Account as SystemAccount
import android.app.Activity
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.AccountPicker
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface GoogleSignIn {
    class Ok(
        val email: String,
        val name: String,
        val accessToken: String,
        val expiresAtEpochMs: Long,
        val picture: ByteArray?,
    ) : GoogleSignIn {
        override fun toString(): String = "GoogleSignIn.Ok"
    }

    data class Failed(val reason: GoogleSignInFailure) : GoogleSignIn
}

enum class GoogleSignInFailure {
    TimedOut,
    Denied,
    Rejected,
}

/**
 * 仅用 Android 客户端 + Play [AuthorizationClient]。
 * 不申请 offline access，不换刷新令牌；访问令牌过期后再静默 authorize。
 * Android 客户端 ID 只在 Cloud Console 登记包名与 SHA-1，不传入授权请求。
 */
class GoogleAndroidLogin(
    private val io: CoroutineDispatcher,
) {
    /** 始终展示 Google 账号选择器，支持在多账号间切换或新增 Google 账号。 */
    fun accountPickerIntent(): Intent =
        AccountPicker.newChooseAccountIntent(
            AccountPicker.AccountChooserOptions.Builder()
                .setAllowableAccountsTypes(listOf(GOOGLE_ACCOUNT_TYPE))
                .setAlwaysShowAccountPicker(true)
                .build(),
        )

    fun authorizationRequest(account: SystemAccount? = null): AuthorizationRequest =
        gmailAuthorizationRequest(account)

    suspend fun begin(activity: Activity, account: SystemAccount? = null): AuthorizationResult =
        Identity.getAuthorizationClient(activity).authorize(authorizationRequest(account)).await()

    fun resultFromIntent(activity: Activity, data: Intent?): AuthorizationResult =
        Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)

    suspend fun complete(result: AuthorizationResult): GoogleSignIn = withContext(io) {
        try {
            val granted = result.grantedScopes.map { it.toString() }
            if (granted.none { it.contains("mail.google.com") }) {
                LoginLog.w("gmail_scope", "mail.google.com missing granted=$granted")
                return@withContext GoogleSignIn.Failed(GoogleSignInFailure.Denied)
            }
            val accessToken = result.accessToken?.trim().orEmpty()
            if (accessToken.isEmpty()) {
                LoginLog.w("access_token", "empty after authorize")
                return@withContext GoogleSignIn.Failed(GoogleSignInFailure.Rejected)
            }
            val profileRaw = try {
                getAuthorized(GOOGLE_USERINFO, accessToken)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LoginLog.e(
                    "userinfo",
                    "${error.javaClass.simpleName}: ${error.message}",
                    error,
                )
                return@withContext GoogleSignIn.Failed(GoogleSignInFailure.Rejected)
            }
            val profile = parseGoogleProfile(profileRaw)
            if (profile == null) {
                LoginLog.w("userinfo", "profile parse failed length=${profileRaw.length}")
                return@withContext GoogleSignIn.Failed(GoogleSignInFailure.Rejected)
            }
            val picture = profile.pictureUrl?.let { download(it) }
            if (profile.pictureUrl != null && picture == null) {
                LoginLog.w("avatar", "download skipped or failed")
            }
            GoogleSignIn.Ok(
                email = profile.email,
                name = profile.name,
                accessToken = accessToken,
                expiresAtEpochMs = System.currentTimeMillis() + GOOGLE_ACCESS_TOKEN_TTL_MS,
                picture = picture,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (api: ApiException) {
            val reason = api.toGoogleSignInFailure()
            LoginLog.e(
                "complete_api",
                "status=${api.statusCode} message=${api.status.statusMessage} -> $reason",
                api,
            )
            GoogleSignIn.Failed(reason)
        } catch (error: Exception) {
            LoginLog.e("complete", "${error.javaClass.simpleName}: ${error.message}", error)
            GoogleSignIn.Failed(GoogleSignInFailure.Rejected)
        }
    }

    private fun getAuthorized(url: String, accessToken: String): String {
        val connection = open(url, "GET")
        try {
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            return readText(connection, "userinfo_http") ?: throw AuthHttp()
        } finally {
            connection.disconnect()
        }
    }

    private fun download(url: String): ByteArray? {
        if (!url.startsWith("https://")) return null
        val connection = open(url, "GET")
        return try {
            if (connection.responseCode !in 200..299) {
                LoginLog.w("avatar_http", "status=${connection.responseCode}")
                return null
            }
            connection.inputStream?.use { readCap(it, MAX_PICTURE) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LoginLog.e("avatar_http", "${error.javaClass.simpleName}: ${error.message}", error)
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String, method: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        connection.connectTimeout = HTTP_MILLIS
        connection.readTimeout = HTTP_MILLIS
        return connection
    }

    private fun readText(connection: HttpURLConnection, step: String): String? {
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.use { readCap(it, MAX_TEXT) }
        if (bytes == null) {
            LoginLog.w(step, "status=$code empty_body")
            return null
        }
        val text = bytes.toString(Charsets.UTF_8)
        if (code !in 200..299) {
            LoginLog.w(step, "status=$code bodyLength=${text.length}")
            return null
        }
        return text
    }

    private fun readCap(input: InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > max) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    companion object {
        const val GOOGLE_ACCOUNT_TYPE = "com.google"
        private const val HTTP_MILLIS = 20_000
        private const val MAX_TEXT = 256 * 1024
        private const val MAX_PICTURE = 2 * 1024 * 1024
    }
}

private class AuthHttp : Exception()

/** Play 静默续期结果。不暴露访问令牌原文到 [toString]。 */
sealed interface GmailSilentRefresh {
    class Ok(
        val accessToken: String,
        val expiresAtEpochMs: Long,
    ) : GmailSilentRefresh {
        override fun toString(): String = "GmailSilentRefresh.Ok"
    }

    /** Play 要求用户交互（如撤权、改密或缺少权限），需提示重新登录。 */
    data object NeedsInteraction : GmailSilentRefresh

    /** 网络、超时或 Play 临时故障，不得误判为登录失效。 */
    data class TransientFailure(val reason: String) : GmailSilentRefresh
}

internal fun gmailAuthorizationRequest(account: SystemAccount? = null): AuthorizationRequest =
    AuthorizationRequest.builder()
        .setRequestedScopes(
            listOf(
                Scope("openid"),
                Scope("email"),
                Scope("profile"),
                Scope(GMAIL_MAIL_SCOPE),
            ),
        )
        .apply { if (account != null) setAccount(account) }
        .build()

/**
 * 向 Google Play 服务发起一次无弹窗静默授权，换取新的短期访问令牌。
 * 支持传 Application Context，前台同步与后台定时任务均可复用。
 */
suspend fun authorizeGmailSilently(
    context: Context,
    email: String,
    nowEpochMs: () -> Long = System::currentTimeMillis,
): GmailSilentRefresh {
    val request = gmailAuthorizationRequest(SystemAccount(email, GoogleAndroidLogin.GOOGLE_ACCOUNT_TYPE))
    return try {
        val result = withTimeoutOrNull(SILENT_AUTH_TIMEOUT_MS) {
            Identity.getAuthorizationClient(context.applicationContext)
                .authorize(request)
                .await()
        } ?: run {
            LoginLog.w("silent_refresh", "timeout")
            return GmailSilentRefresh.TransientFailure("timeout")
        }
        if (result.hasResolution()) {
            LoginLog.w("silent_refresh", "needs_resolution")
            return GmailSilentRefresh.NeedsInteraction
        }
        val granted = result.grantedScopes.map { it.toString() }
        if (granted.none { it.contains("mail.google.com") }) {
            LoginLog.w("silent_refresh", "scope_missing")
            return GmailSilentRefresh.NeedsInteraction
        }
        val token = result.accessToken?.trim().orEmpty()
        if (token.isEmpty()) {
            LoginLog.w("silent_refresh", "empty_token")
            return GmailSilentRefresh.NeedsInteraction
        }
        GmailSilentRefresh.Ok(
            accessToken = token,
            expiresAtEpochMs = nowEpochMs() + GOOGLE_ACCESS_TOKEN_TTL_MS,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (api: ApiException) {
        LoginLog.w("silent_refresh", "api_status=${api.statusCode}")
        if (api.isReauthRequiredStatus()) {
            GmailSilentRefresh.NeedsInteraction
        } else {
            GmailSilentRefresh.TransientFailure("api_${api.statusCode}")
        }
    } catch (_: GoogleTaskCanceled) {
        LoginLog.w("silent_refresh", "task_canceled")
        GmailSilentRefresh.TransientFailure("task_canceled")
    } catch (error: Exception) {
        LoginLog.w("silent_refresh", error.javaClass.simpleName)
        GmailSilentRefresh.TransientFailure(error.javaClass.simpleName)
    }
}

private fun ApiException.isReauthRequiredStatus(): Boolean = when (statusCode) {
    CommonStatusCodes.SIGN_IN_REQUIRED,
    CommonStatusCodes.INVALID_ACCOUNT,
    CommonStatusCodes.RESOLUTION_REQUIRED,
    CommonStatusCodes.CANCELED,
    -> true
    else -> false
}

private const val SILENT_AUTH_TIMEOUT_MS = 15_000L

/** Play / GMS 取消与超时统一映射；登录 VM 与 complete 共用。 */
fun ApiException.toGoogleSignInFailure(): GoogleSignInFailure = when (statusCode) {
    CommonStatusCodes.CANCELED -> GoogleSignInFailure.Denied
    CommonStatusCodes.TIMEOUT -> GoogleSignInFailure.TimedOut
    else -> GoogleSignInFailure.Rejected
}

private class GoogleTaskCanceled : Exception("google task cancelled")

/**
 * 把 Google Task 挂到协程上。
 * Play Services 的 Task 不能摘掉已注册的监听。协程已经取消时丢掉回调。
 * 任务自己被取消时用普通异常抛出，避免和协程取消混在一起。
 */
suspend fun <T> com.google.android.gms.tasks.Task<T>.await(): T =
    suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.resumeWithException(GoogleTaskCanceled())
        }
    }
