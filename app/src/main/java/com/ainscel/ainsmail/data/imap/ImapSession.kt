package com.ainscel.ainsmail.data.imap

import android.util.Log
import com.ainscel.ainsmail.model.Provider
import com.ainscel.ainsmail.security.ProviderCredentials
import com.ainscel.ainsmail.security.gmailAccessExpired
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Session
import jakarta.mail.Store
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.Properties
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

sealed interface ImapConnectResult {
    data class Ok(val store: Store) : ImapConnectResult
    data object NeedsReauth : ImapConnectResult
    data class Failed(val reason: String) : ImapConnectResult
}

/**
 * 打开一条 IMAP TLS 连接。调用方负责 [Store.close]。
 * Gmail 令牌已过期时返回 [ImapConnectResult.NeedsReauth]，不在这里弹授权页。
 * 双栈网络（如仅代理 IPv4 的路由器环境）下优先尝试 IPv4，失败再回退默认主机解析，
 * 避免 Angus Mail 只取首条 AAAA 记录卡死在不可达的 IPv6 上。
 */
fun openImapStore(credentials: ProviderCredentials): ImapConnectResult {
    return try {
        when (credentials) {
            is ProviderCredentials.Qq -> {
                val endpoint = imapEndpoint(Provider.Qq)
                val store = connectWithDualStackFallback(
                    endpoint = endpoint,
                    user = credentials.address,
                    secret = credentials.authCode,
                    oauth = false,
                )
                ImapConnectResult.Ok(store)
            }
            is ProviderCredentials.Gmail -> {
                if (gmailAccessExpired(credentials.expiresAtEpochMs)) {
                    return ImapConnectResult.NeedsReauth
                }
                val endpoint = imapEndpoint(Provider.Gmail)
                val store = connectWithDualStackFallback(
                    endpoint = endpoint,
                    user = credentials.address,
                    secret = credentials.accessToken,
                    oauth = true,
                )
                ImapConnectResult.Ok(store)
            }
        }
    } catch (error: Exception) {
        val message = error.message.orEmpty()
        if (credentials is ProviderCredentials.Gmail && isAuthFailure(error)) {
            ImapConnectResult.NeedsReauth
        } else {
            ImapConnectResult.Failed(error.javaClass.simpleName + ": " + message.take(120))
        }
    }
}

private fun connectWithDualStackFallback(
    endpoint: ImapEndpoint,
    user: String,
    secret: String,
    oauth: Boolean,
): Store {
    val ipv4 = resolveFirstIpv4(endpoint.host)
    if (ipv4 != null) {
        try {
            val store = createStore(
                oauth = oauth,
                sniHost = endpoint.host,
                connectTimeoutMs = IPV4_CONNECT_TIMEOUT_MS,
            )
            store.connect(ipv4.hostAddress, endpoint.port, user, secret)
            return store
        } catch (error: Exception) {
            // 鉴权失败直接向上抛，不必再用默认解析重复撞一次服务器。
            if (isAuthFailure(error)) throw error
            Log.w(
                "AinsmailSync",
                "imap_ipv4_fallback host=${endpoint.host} ${error.javaClass.simpleName}: ${error.message}",
            )
        }
    }
    val fallback = createStore(oauth = oauth, sniHost = null, connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS)
    fallback.connect(endpoint.host, endpoint.port, user, secret)
    return fallback
}

private fun resolveFirstIpv4(host: String): Inet4Address? = runCatching {
    InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } as? Inet4Address
}.getOrNull()

private fun createStore(
    oauth: Boolean,
    sniHost: String?,
    connectTimeoutMs: Int,
): Store {
    val props = Properties()
    props["mail.store.protocol"] = "imaps"
    props["mail.imaps.port"] = "993"
    props["mail.imaps.ssl.enable"] = "true"
    props["mail.imaps.connectiontimeout"] = connectTimeoutMs.toString()
    props["mail.imaps.timeout"] = "60000"
    // 按大块取正文：单封常见 HTML 一次往返拉完，同时仍支持读到上限即停。
    props["mail.imaps.partialfetch"] = "true"
    props["mail.imaps.fetchsize"] = "262144"
    if (sniHost != null) {
        // 用直连 IPv4 时仍对原始域名做 SNI 与系统证书主机名校验。
        props["mail.imaps.ssl.socketFactory"] = SniVerifiedSslSocketFactory(sniHost)
        props["mail.imaps.ssl.checkserveridentity"] = "false"
    }
    if (oauth) {
        props["mail.imaps.auth.mechanisms"] = "XOAUTH2"
        props["mail.imaps.auth.login.disable"] = "true"
        props["mail.imaps.auth.plain.disable"] = "true"
    }
    val session = Session.getInstance(props)
    return session.getStore("imaps")
}

/**
 * 连接到指定 IP（如 IPv4）时，强制对真实域名 [expectedHost] 发送 TLS SNI，
 * 并在握手完成后使用系统默认 HostnameVerifier 校验服务器证书主机名。
 */
private class SniVerifiedSslSocketFactory(
    private val expectedHost: String,
    private val delegate: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(): Socket = (delegate.createSocket() as SSLSocket).also { ssl ->
        prepareSni(ssl)
        val params = ssl.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
    }

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        val ssl = delegate.createSocket(s, expectedHost, port, autoClose) as SSLSocket
        verifyHost(ssl)
        return ssl
    }

    override fun createSocket(host: String, port: Int): Socket =
        (delegate.createSocket(host, port) as SSLSocket).also(::verifyHost)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        (delegate.createSocket(host, port, localHost, localPort) as SSLSocket).also(::verifyHost)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        (delegate.createSocket(host, port) as SSLSocket).also(::verifyHost)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = (delegate.createSocket(address, port, localAddress, localPort) as SSLSocket).also(::verifyHost)

    private fun prepareSni(ssl: SSLSocket) {
        val params = ssl.sslParameters
        params.serverNames = listOf(SNIHostName(expectedHost))
        ssl.sslParameters = params
    }

    private fun verifyHost(ssl: SSLSocket) {
        try {
            prepareSni(ssl)
            ssl.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(expectedHost, ssl.session)) {
                throw SSLPeerUnverifiedException("Hostname $expectedHost not verified")
            }
        } catch (error: IOException) {
            runCatching { ssl.close() }
            throw error
        }
    }
}

private const val IPV4_CONNECT_TIMEOUT_MS = 8_000
private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000

internal fun isAuthFailure(error: Throwable): Boolean =
    error is AuthenticationFailedException || looksLikeAuthFailure(error.message.orEmpty())

internal fun looksLikeAuthFailure(message: String): Boolean {
    val lower = message.lowercase()
    return "auth" in lower || "login" in lower || "credential" in lower || "oauth" in lower ||
        "invalid credentials" in lower || "authenticationfailed" in lower
}
