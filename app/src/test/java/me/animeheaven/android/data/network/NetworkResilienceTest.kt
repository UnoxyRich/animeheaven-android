package me.animeheaven.android.data.network

import java.net.InetAddress
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.animeheaven.android.data.model.PreloadMode
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NetworkResilienceTest {

    @Test
    fun `same network returning during debounce emits a recovery transition`() = runBlocking {
        val policy = NetworkPolicy(
            connectivityManager = null,
            preloadModeProvider = { PreloadMode.AGGRESSIVE },
            allowLargeCellularBufferProvider = { false },
            offlineDebounceMs = 1_000L,
            initialSnapshotOverride = NetworkSnapshot(
                isOnline = true, isValidated = true, isMetered = false, isVpn = false,
                transport = NetworkTransport.WIFI, networkHandle = 100L,
                dnsFingerprint = 111, generation = 0L
            ),
            registerCallback = false
        )
        val transition = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(1_000L) { policy.transitions.first() }
        }
        policy.onNetworkLostInternal(100L)
        assertTrue(policy.isInHandoffOrOffline)
        assertFalse(policy.awaitOnline(0L))
        policy.onNetworkUpdatedInternal(
            networkId = 100L, isValidated = true, isMetered = false, isVpn = false,
            hasWifi = true, hasEthernet = false, hasCellular = false, dnsFingerprint = 111
        )
        val event = transition.await()
        assertTrue(event.routeChanged)
        assertFalse(event.cameOnline)
        assertTrue(event.snapshot.isOnline)
        assertEquals(1L, event.snapshot.generation)
        assertEquals(1L, policy.onlineRecoveryTick.value)
    }

    @Test
    fun `cachedDns uses 2-minute TTL and never falls back to stale IP across network generations`() {
        assertEquals(2 * 60_000L, CachedDns.DEFAULT_DNS_TTL_MS)

        var now = 10_000L
        var shouldFail = false
        val addrV1 = listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)))
        val addrV2 = listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2)))
        var activeAddr = addrV1
        val delegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (shouldFail) throw UnknownHostException("dns down")
                return activeAddr
            }
        }
        val dns = CachedDns(ttlMs = 60_000L, clockMs = { now }, delegate = delegate)

        assertEquals(addrV1, dns.lookup("cdn.animeheaven.me"))

        // Same generation stale fallback within ttl + 60s works
        now += 80_000L
        shouldFail = true
        assertEquals(addrV1, dns.lookup("cdn.animeheaven.me"))

        // Switching network generation clears cache and MUST NOT return cross-generation stale IP
        dns.onNetworkChanged(newGeneration = 1L)
        try {
            dns.lookup("cdn.animeheaven.me")
            fail("Expected UnknownHostException after network generation bump")
        } catch (_: UnknownHostException) {
            // expected
        }

        // Once DNS recovers on new generation, fresh IP is resolved and cached
        shouldFail = false
        activeAddr = addrV2
        assertEquals(addrV2, dns.lookup("cdn.animeheaven.me"))
    }

    @Test
    fun `networkPolicy ignores late onLost for old network and debounces brief offline handoffs`() = runBlocking {
        val dns = CachedDns()
        val policy = NetworkPolicy(
            connectivityManager = null,
            preloadModeProvider = { PreloadMode.AGGRESSIVE },
            allowLargeCellularBufferProvider = { false },
            dns = dns,
            offlineDebounceMs = 150L,
            initialSnapshotOverride = NetworkSnapshot(
                isOnline = true,
                isValidated = true,
                isMetered = false,
                isVpn = false,
                transport = NetworkTransport.WIFI,
                networkHandle = 100L,
                dnsFingerprint = 111,
                generation = 0L
            ),
            registerCallback = false
        )

        // Switch from Wi-Fi (100) to Cellular (200)
        policy.onNetworkUpdatedInternal(
            networkId = 200L,
            isValidated = true,
            isMetered = true,
            isVpn = false,
            hasWifi = false,
            hasEthernet = false,
            hasCellular = true,
            dnsFingerprint = 222
        )
        assertEquals(NetworkTransport.CELLULAR, policy.snapshotFlow.value.transport)
        assertTrue(policy.isOnline)
        assertTrue(policy.isMeteredNetwork())

        // Late onLost for old Wi-Fi (100) MUST NOT clobber active Cellular (200)
        policy.onNetworkLostInternal(100L)
        delay(220L)
        assertTrue(policy.isOnline)
        assertFalse(policy.isInHandoffOrOffline)
        assertEquals(200L, policy.snapshotFlow.value.networkHandle)

        // True loss on active network (200) enters handoff immediately, keeping isOnline=true during grace window
        policy.onNetworkLostInternal(200L)
        assertTrue(policy.isInHandoffOrOffline)
        assertTrue(policy.isOnline)

        // Replacement Wi-Fi (300) arrives within grace window -> wakes awaitOnline without offline blip
        val waiter = async { policy.awaitOnline(2_000L) }
        delay(40L)
        policy.onNetworkUpdatedInternal(
            networkId = 300L,
            isValidated = true,
            isMetered = false,
            isVpn = false,
            hasWifi = true,
            hasEthernet = false,
            hasCellular = false,
            dnsFingerprint = 333
        )
        assertTrue(waiter.await())
        assertTrue(policy.isOnline)
        assertFalse(policy.isInHandoffOrOffline)
        assertFalse(policy.isMeteredNetwork())

        // True prolonged disconnect past debounce transitions to offline
        policy.onNetworkLostInternal(300L)
        delay(220L)
        assertFalse(policy.isOnline)
        assertEquals(NetworkTransport.NONE, policy.snapshotFlow.value.transport)
    }

    @Test
    fun `networkPolicy resolves VPN over Wi-Fi as unmetered and VPN over Cellular as metered`() {
        // VPN over Wi-Fi omitting NET_CAPABILITY_NOT_METERED -> unmetered!
        assertFalse(
            NetworkPolicy.resolveMetered(
                isVpn = true,
                hasNotMetered = false,
                hasWifi = true,
                hasEthernet = false,
                hasCellular = false
            )
        )
        // VPN over Ethernet omitting NET_CAPABILITY_NOT_METERED -> unmetered!
        assertFalse(
            NetworkPolicy.resolveMetered(
                isVpn = true,
                hasNotMetered = false,
                hasWifi = false,
                hasEthernet = true,
                hasCellular = false
            )
        )
        // VPN over Cellular -> metered!
        assertTrue(
            NetworkPolicy.resolveMetered(
                isVpn = true,
                hasNotMetered = false,
                hasWifi = false,
                hasEthernet = false,
                hasCellular = true
            )
        )
        // Non-VPN cellular -> metered; non-VPN Wi-Fi with NOT_METERED -> unmetered
        assertTrue(
            NetworkPolicy.resolveMetered(
                isVpn = false,
                hasNotMetered = false,
                hasWifi = false,
                hasEthernet = false,
                hasCellular = true
            )
        )
        assertFalse(
            NetworkPolicy.resolveMetered(
                isVpn = false,
                hasNotMetered = true,
                hasWifi = true,
                hasEthernet = false,
                hasCellular = false
            )
        )
    }

    @Test
    fun `networkPolicy detects DNS or VPN rekey via linkProperties and adjusts dynamic buffers`() = runBlocking {
        var allowCellularLarge = false
        val policy = NetworkPolicy(
            connectivityManager = null,
            preloadModeProvider = { PreloadMode.AGGRESSIVE },
            allowLargeCellularBufferProvider = { allowCellularLarge },
            offlineDebounceMs = 50L,
            initialSnapshotOverride = NetworkSnapshot(
                isOnline = true,
                isValidated = true,
                isMetered = false,
                isVpn = true,
                transport = NetworkTransport.VPN_UNMETERED,
                networkHandle = 50L,
                dnsFingerprint = 1001,
                generation = 1L
            ),
            registerCallback = false
        )

        val mb = 1024L * 1024L
        // Unmetered VPN-over-Wi-Fi: full-episode lookahead (512 MB std / 256 MB low-RAM)
        assertEquals(512L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = false))
        assertEquals(256L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = true))
        assertEquals(128L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = false))
        assertEquals(4, policy.activeStreamingWorkers(distinctHosts = 3))
        assertEquals(3, policy.activeStreamingWorkers(distinctHosts = 1))
        assertEquals(64L * mb, policy.nextEpisodeEscalatedBytes())

        // DNS fingerprint change (VPN rekey) emits routeChanged transition and bumps generation
        val transitionDeferred = async {
            withTimeout(1_000L) { policy.transitions.first() }
        }
        launch {
            delay(20L)
            policy.onLinkPropertiesChangedInternal(networkId = 50L, dnsFingerprint = 2002)
        }
        val transition = transitionDeferred.await()
        assertTrue(transition.routeChanged)
        assertEquals(2L, transition.snapshot.generation)

        // Switch to Metered Cellular (toggle OFF): 64 MB std / 32 MB low-RAM, 2 workers, 0 Watch Next
        policy.onNetworkUpdatedInternal(
            networkId = 60L,
            isValidated = true,
            isMetered = true,
            isVpn = false,
            hasWifi = false,
            hasEthernet = false,
            hasCellular = true,
            dnsFingerprint = 3003
        )
        assertEquals(64L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = false))
        assertEquals(32L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = true))
        assertEquals(32L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = false))
        assertEquals(2, policy.activeStreamingWorkers(distinctHosts = 3))
        assertEquals(0L, policy.nextEpisodeEscalatedBytes())
        assertFalse(policy.shouldPreloadVideo())
        assertEquals(0L, policy.continueVideoBytes(0))
        assertEquals(0L, policy.backgroundContinuousBufferBytes())

        // Flip "Large Buffer on Cellular" ON: restores full-episode 512 MB + 64 MB Watch Next + startup budgets
        allowCellularLarge = true
        assertEquals(512L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = false))
        assertEquals(128L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = false))
        assertEquals(4, policy.activeStreamingWorkers(distinctHosts = 3))
        assertEquals(64L * mb, policy.nextEpisodeEscalatedBytes())
        assertTrue(policy.shouldPreloadVideo())
        assertEquals(8L * mb, policy.continueVideoBytes(0))
        assertEquals(128L * mb, policy.backgroundContinuousBufferBytes())
        assertTrue(policy.awaitInitialPath(timeoutMs = 100L).isOnline)
    }

    @Test
    fun `animeHeavenClient retries transient connection abort and 503 then succeeds, but fails fast on 404`() = runBlocking {
        val attempts = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val n = attempts.incrementAndGet()
                val req = chain.request()
                when (n) {
                    1 -> throw SocketException("Software caused connection abort")
                    2 -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("retry".toResponseBody("text/plain".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("<html>ok</html>".toResponseBody("text/html".toMediaType()))
                        .build()
                }
            }
            .build()

        val client = AnimeHeavenClient(
            okHttpClient = okHttp,
            networkPolicy = null,
            retryBackoffsMs = longArrayOf(5L, 10L, 15L)
        )
        val body = client.fetchHtml("new.php")
        assertEquals("<html>ok</html>", body)
        assertEquals(3, attempts.get())

        // Non-retryable 404 must fail on first attempt without retrying
        val notFoundAttempts = AtomicInteger(0)
        val okHttp404 = OkHttpClient.Builder()
            .addInterceptor { chain ->
                notFoundAttempts.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("missing".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val client404 = AnimeHeavenClient(
            okHttpClient = okHttp404,
            networkPolicy = null,
            retryBackoffsMs = longArrayOf(5L, 10L, 15L)
        )
        try {
            client404.fetchHtml("missing.php")
            fail("Expected IOException on 404")
        } catch (_: Exception) {
            assertEquals(1, notFoundAttempts.get())
        }
    }

    @Test
    fun `skipTimesClient marks transient failures so PlayerViewModel can retry on reconnect`() = runBlocking {
        val failingOkHttp = OkHttpClient.Builder()
            .addInterceptor { throw SocketException("network unreachable") }
            .build()
        val skipClient = SkipTimesClient(baseOkHttpClient = failingOkHttp)
        val result = skipClient.fetchSkipTimes("Frieren", 1)
        assertTrue(result.failedTransiently)
    }
}
