package com.ainscel.ainsmail.data.imap

import com.ainscel.ainsmail.security.GmailTokenRefreshResult
import com.ainscel.ainsmail.security.ProviderCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImapConnectorTest {
    @Test
    fun qqConnectsDirectlyWithoutRefresh() = runBlocking {
        var refreshCalled = false
        val openedTokens = mutableListOf<String>()
        val connector = ImapConnector(
            readCredentials = { ProviderCredentials.Qq("a@qq.com", "code") },
            refreshGmail = { _, _ ->
                refreshCalled = true
                GmailTokenRefreshResult.NeedsReauth
            },
            openStore = { creds ->
                openedTokens += (creds as ProviderCredentials.Qq).authCode
                ImapConnectResult.Failed("stub")
            },
        )

        val result = connector.open("qq-1")
        assertEquals(ImapConnectResult.Failed("stub"), result)
        assertEquals(listOf("code"), openedTokens)
        assertTrue(!refreshCalled)
    }

    @Test
    fun expiredGmailRefreshesBeforeOpeningStore() = runBlocking {
        val openedTokens = mutableListOf<String>()
        val connector = ImapConnector(
            readCredentials = { ProviderCredentials.Gmail("u@gmail.com", "expired", 1_000L) },
            refreshGmail = { _, rejected ->
                assertEquals(null, rejected)
                GmailTokenRefreshResult.Refreshed(
                    ProviderCredentials.Gmail("u@gmail.com", "fresh", 9_000L),
                )
            },
            openStore = { creds ->
                openedTokens += (creds as ProviderCredentials.Gmail).accessToken
                ImapConnectResult.Failed("connected_with_fresh")
            },
            nowEpochMs = { 2_000L },
        )

        val result = connector.open("g-1")
        assertEquals(ImapConnectResult.Failed("connected_with_fresh"), result)
        assertEquals(listOf("fresh"), openedTokens)
    }

    @Test
    fun transientRefreshFailureReturnsFailedNotNeedsReauth() = runBlocking {
        var openCalls = 0
        val connector = ImapConnector(
            readCredentials = { ProviderCredentials.Gmail("u@gmail.com", "expired", 1_000L) },
            refreshGmail = { _, _ -> GmailTokenRefreshResult.TransientFailure("timeout") },
            openStore = {
                openCalls++
                ImapConnectResult.NeedsReauth
            },
            nowEpochMs = { 2_000L },
        )

        val result = connector.open("g-1")
        assertEquals(ImapConnectResult.Failed("gmail_refresh_timeout"), result)
        assertEquals(0, openCalls)
    }

    @Test
    fun serverRejectedUnexpiredGmailRefreshesOnceAndRetries() = runBlocking {
        val openedTokens = mutableListOf<String>()
        var refreshCount = 0
        val connector = ImapConnector(
            readCredentials = { ProviderCredentials.Gmail("u@gmail.com", "revoked", 9_000L) },
            refreshGmail = { _, rejected ->
                refreshCount++
                assertEquals("revoked", rejected)
                GmailTokenRefreshResult.Refreshed(
                    ProviderCredentials.Gmail("u@gmail.com", "reissued", 20_000L),
                )
            },
            openStore = { creds ->
                val token = (creds as ProviderCredentials.Gmail).accessToken
                openedTokens += token
                if (token == "revoked") {
                    ImapConnectResult.NeedsReauth
                } else {
                    ImapConnectResult.Failed("reached_server_with_reissued")
                }
            },
            nowEpochMs = { 2_000L },
        )

        val result = connector.open("g-1")
        assertEquals(ImapConnectResult.Failed("reached_server_with_reissued"), result)
        assertEquals(1, refreshCount)
        assertEquals(listOf("revoked", "reissued"), openedTokens)
    }

    @Test
    fun freshlyRefreshedTokenRejectedByServerDoesNotLoop() = runBlocking {
        var refreshCount = 0
        var openCount = 0
        val connector = ImapConnector(
            readCredentials = { ProviderCredentials.Gmail("u@gmail.com", "expired", 1_000L) },
            refreshGmail = { _, _ ->
                refreshCount++
                GmailTokenRefreshResult.Refreshed(
                    ProviderCredentials.Gmail("u@gmail.com", "fresh-but-rejected", 9_000L),
                )
            },
            openStore = {
                openCount++
                ImapConnectResult.NeedsReauth
            },
            nowEpochMs = { 2_000L },
        )

        val result = connector.open("g-1")
        assertEquals(ImapConnectResult.NeedsReauth, result)
        assertEquals(1, refreshCount)
        assertEquals(1, openCount)
    }
}
