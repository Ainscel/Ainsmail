package com.ainscel.ainsmail.security

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GmailTokenRefresherTest {
    @Test
    fun expiredTokenRefreshesAndPersists() = runBlocking {
        var stored = ProviderCredentials.Gmail("u@gmail.com", "old-token", expiresAtEpochMs = 1_000L)
        val savedCalls = AtomicInteger(0)
        val refresher = GmailTokenRefresher(
            readCredentials = { stored },
            saveAccessToken = { id, token, exp ->
                savedCalls.incrementAndGet()
                stored = stored.copy(accessToken = token, expiresAtEpochMs = exp)
                AccountWrite.Saved(id)
            },
            requestToken = { GmailSilentRefresh.Ok("new-token", 9_000L) },
            nowEpochMs = { 2_000L },
        )

        val result = refresher.refresh("acc-1")
        assertTrue(result is GmailTokenRefreshResult.Refreshed)
        val refreshed = (result as GmailTokenRefreshResult.Refreshed).credentials
        assertEquals("new-token", refreshed.accessToken)
        assertEquals(9_000L, refreshed.expiresAtEpochMs)
        assertEquals(1, savedCalls.get())
    }

    @Test
    fun concurrentRefreshesCoalesceIntoSinglePlayCall() = runBlocking {
        var stored = ProviderCredentials.Gmail("u@gmail.com", "old-token", expiresAtEpochMs = 1_000L)
        val playCalls = AtomicInteger(0)
        val refresher = GmailTokenRefresher(
            readCredentials = { stored },
            saveAccessToken = { id, token, exp ->
                stored = stored.copy(accessToken = token, expiresAtEpochMs = exp)
                AccountWrite.Saved(id)
            },
            requestToken = {
                playCalls.incrementAndGet()
                delay(40)
                GmailSilentRefresh.Ok("fresh-token", 10_000L)
            },
            nowEpochMs = { 2_000L },
        )

        val results = listOf(
            async { refresher.refresh("acc-1") },
            async { refresher.refresh("acc-1") },
            async { refresher.refresh("acc-1") },
        ).awaitAll()

        assertEquals(1, playCalls.get())
        results.forEach { res ->
            assertTrue(res is GmailTokenRefreshResult.Refreshed)
            assertEquals("fresh-token", (res as GmailTokenRefreshResult.Refreshed).credentials.accessToken)
        }
    }

    @Test
    fun rejectedTokenReturningSameCachedTokenRequiresReauth() = runBlocking {
        val stored = ProviderCredentials.Gmail("u@gmail.com", "bad-token", expiresAtEpochMs = 9_000L)
        var saved = false
        val refresher = GmailTokenRefresher(
            readCredentials = { stored },
            saveAccessToken = { id, _, _ ->
                saved = true
                AccountWrite.Saved(id)
            },
            requestToken = { GmailSilentRefresh.Ok("bad-token", 20_000L) },
            nowEpochMs = { 2_000L },
            onWarn = { _, _ -> },
        )

        val result = refresher.refresh("acc-1", rejectedToken = "bad-token")
        assertEquals(GmailTokenRefreshResult.NeedsReauth, result)
        assertFalse(saved)
    }

    @Test
    fun transientFailureDoesNotReportNeedsReauth() = runBlocking {
        val stored = ProviderCredentials.Gmail("u@gmail.com", "old-token", expiresAtEpochMs = 1_000L)
        val refresher = GmailTokenRefresher(
            readCredentials = { stored },
            saveAccessToken = { id, _, _ -> AccountWrite.Saved(id) },
            requestToken = { GmailSilentRefresh.TransientFailure("timeout") },
            nowEpochMs = { 2_000L },
        )

        val result = refresher.refresh("acc-1")
        assertEquals(GmailTokenRefreshResult.TransientFailure("timeout"), result)
    }

    @Test
    fun needsInteractionMapsToNeedsReauth() = runBlocking {
        val stored = ProviderCredentials.Gmail("u@gmail.com", "old-token", expiresAtEpochMs = 1_000L)
        val refresher = GmailTokenRefresher(
            readCredentials = { stored },
            saveAccessToken = { id, _, _ -> AccountWrite.Saved(id) },
            requestToken = { GmailSilentRefresh.NeedsInteraction },
            nowEpochMs = { 2_000L },
        )

        val result = refresher.refresh("acc-1")
        assertEquals(GmailTokenRefreshResult.NeedsReauth, result)
    }

    @Test
    fun silentRefreshOkToStringOmitsToken() {
        val ok = GmailSilentRefresh.Ok("ya29.secret-value", 123L)
        assertFalse(ok.toString().contains("ya29"))
        assertFalse(ok.toString().contains("secret-value"))
    }
}
