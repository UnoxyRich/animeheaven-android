package me.animeheaven.android.ui.screens.player

import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.animeheaven.android.data.cache.ResilientLoadErrorHandlingPolicy
import me.animeheaven.android.data.cache.WarmupPoolRegistry
import me.animeheaven.android.data.local.AppDatabase
import me.animeheaven.android.data.local.AppSettingsStore
import me.animeheaven.android.data.local.BookmarkDao
import me.animeheaven.android.data.local.SearchHistoryDao
import me.animeheaven.android.data.local.WatchProgressDao
import me.animeheaven.android.data.local.WatchProgressEntity
import me.animeheaven.android.data.local.WebCacheDao
import me.animeheaven.android.data.local.WebCacheEntity
import me.animeheaven.android.data.model.EpisodeStream
import me.animeheaven.android.data.model.PreloadMode
import me.animeheaven.android.data.network.AnimeHeavenClient
import me.animeheaven.android.data.network.NetworkPolicy
import me.animeheaven.android.data.network.NetworkSnapshot
import me.animeheaven.android.data.network.NetworkTransport
import me.animeheaven.android.data.network.SkipTimesClient
import me.animeheaven.android.data.repository.AnimeHeavenRepository
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class MirrorFailoverTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `mirror queue advances automatically on error until exhausted`() {
        val mirrors = listOf(
            "https://ct.animeheaven.me/video.mp4?ep1",
            "https://f1.animeheaven.me/video.mp4?ep1",
            "https://ck.animeheaven.me/video.mp4?ep1"
        )
        var queue = MirrorQueueState(sources = mirrors)

        assertEquals(1, queue.displayIndex)
        assertEquals(mirrors[0], queue.currentUrl)
        assertFalse(queue.exhausted)

        queue = queue.advanceOnError()
        assertEquals(2, queue.displayIndex)
        assertEquals(mirrors[1], queue.currentUrl)
        assertFalse(queue.exhausted)

        queue = queue.advanceOnError()
        assertEquals(3, queue.displayIndex)
        assertEquals(mirrors[2], queue.currentUrl)
        assertFalse(queue.exhausted)

        queue = queue.advanceOnError()
        assertTrue(queue.exhausted)
    }

    @Test
    fun `manual cycle wraps back to first mirror`() {
        val mirrors = listOf("https://m1/v.mp4", "https://m2/v.mp4")
        var queue = MirrorQueueState(sources = mirrors)

        queue = queue.cycleManual()
        assertEquals("https://m2/v.mp4", queue.currentUrl)

        queue = queue.cycleManual()
        assertEquals("https://m1/v.mp4", queue.currentUrl)
    }

    @Test
    fun `empty mirror list handles cycle safely`() {
        val queue = MirrorQueueState(sources = emptyList()).cycleManual()
        assertNull(queue.currentUrl)
        assertEquals(0, queue.displayIndex)
    }

    @Test
    fun `resilientLoadErrorHandlingPolicy fails fast on HTTP auth or expiry and retries transient IO errors`() {
        var online = true
        val policy = ResilientLoadErrorHandlingPolicy { online }
        assertEquals(
            ResilientLoadErrorHandlingPolicy.MAX_TRANSIENT_RETRIES,
            policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA)
        )

        val dummySpec = allocateInstance(DataSpec::class.java)
        val dummyEvent = allocateInstance(LoadEventInfo::class.java)
        fun info(err: IOException, count: Int) = LoadErrorHandlingPolicy.LoadErrorInfo(
            dummyEvent,
            MediaLoadData(C.DATA_TYPE_MEDIA),
            err,
            count
        )

        // Fail fast on HTTP 401/403/404/410/416 and ParserException / FileNotFoundException
        for (code in listOf(401, 403, 404, 410, 416)) {
            val httpErr = HttpDataSource.InvalidResponseCodeException(
                code, null, null, emptyMap(), dummySpec, ByteArray(0)
            )
            assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(httpErr, 1)))
        }
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(info(ParserException.createForMalformedContainer("bad", null), 1))
        )
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(info(FileNotFoundException("missing"), 1))
        )

        // Transient IOException retries smoothly up to 8 times with escalating backoff
        val ioErr = SocketException("connection reset during VPN switch")
        assertEquals(250L, policy.getRetryDelayMsFor(info(ioErr, 1)))
        assertEquals(500L, policy.getRetryDelayMsFor(info(ioErr, 2)))
        assertEquals(1_000L, policy.getRetryDelayMsFor(info(ioErr, 3)))
        assertEquals(1_500L, policy.getRetryDelayMsFor(info(ioErr, 4)))
        assertEquals(2_000L, policy.getRetryDelayMsFor(info(ioErr, 5)))
        assertEquals(2_500L, policy.getRetryDelayMsFor(info(ioErr, 8)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(ioErr, 9)))

        // Transient HTTP 503 retries up to max then stops
        val err503 = HttpDataSource.InvalidResponseCodeException(
            503, null, null, emptyMap(), dummySpec, ByteArray(0)
        )
        assertEquals(250L, policy.getRetryDelayMsFor(info(err503, 1)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(err503, 9)))

        // Offline backoff stays alive briefly waiting for reconnect
        online = false
        assertEquals(400L, policy.getRetryDelayMsFor(info(ioErr, 1)))
        assertEquals(2_000L, policy.getRetryDelayMsFor(info(ioErr, 6)))
    }

    @Test
    fun `warmupPoolRegistry evicts failed sources so take never hands out released source`() {
        val registry = WarmupPoolRegistry<Any>(maxEntries = 2, resumeToleranceMs = 5_000L)
        val sourceA = Any()
        val sourceB = Any()

        registry.put("ep1", "ep:ep1:10000000", 0L, sourceA)
        registry.put("ep2", "ep:ep2:20000000", 12_000L, sourceB)

        // Simulate onPreloadError for sourceA
        assertTrue(registry.removeBySource(sourceA))
        assertFalse(registry.removeBySource(sourceA))

        // Taking ep1 MUST return null (never returns evicted/released sourceA)
        val (takenA, staleA) = registry.take("ep1", "ep:ep1:10000000", 0L)
        assertNull(takenA)
        assertNull(staleA)

        // ep2 remains intact and takeable within tolerance
        val (takenB, staleB) = registry.take("ep2", "ep:ep2:20000000", 14_000L)
        assertEquals(sourceB, takenB)
        assertNull(staleB)
    }

    @Test
    fun `seekScrubLogic prevents snap-back during buffering and accumulates rapid double-tap seeks`() {
        val startElapsed = 10_000L
        var settle = SeekScrubLogic.beginSeek(targetMs = 300_000L, nowElapsedMs = startElapsed)

        // While scrubbing, displayed position is never overwritten
        val (whileScrub, stateWhileScrub) = SeekScrubLogic.resolveDisplayedPosition(
            state = settle,
            exoPositionMs = 45_000L,
            isScrubbing = true,
            isBuffering = true,
            currentDisplayedMs = 280_000L,
            nowElapsedMs = startElapsed + 200L
        )
        assertEquals(280_000L, whileScrub)
        assertEquals(300_000L, stateWhileScrub.pendingTargetMs)

        // After release while ExoPlayer still reports stale pre-seek 45_000ms: holds 300_000ms (no snap-back!)
        val (heldPos, heldState) = SeekScrubLogic.resolveDisplayedPosition(
            state = settle,
            exoPositionMs = 45_000L,
            isScrubbing = false,
            isBuffering = true,
            currentDisplayedMs = 300_000L,
            nowElapsedMs = startElapsed + 1_000L
        )
        assertEquals(300_000L, heldPos)
        assertEquals(300_000L, heldState.pendingTargetMs)

        // Even past soft deadline while STILL buffering, holds target until hard cap (+6s)
        val (heldWhileBuffering, stateStillBuffering) = SeekScrubLogic.resolveDisplayedPosition(
            state = heldState,
            exoPositionMs = 45_000L,
            isScrubbing = false,
            isBuffering = true,
            currentDisplayedMs = 300_000L,
            nowElapsedMs = startElapsed + 4_000L
        )
        assertEquals(300_000L, heldWhileBuffering)
        assertEquals(300_000L, stateStillBuffering.pendingTargetMs)

        // Once ExoPlayer arrives within 2.5s tolerance, settle clears cleanly
        val (arrivedPos, clearedState) = SeekScrubLogic.resolveDisplayedPosition(
            state = stateStillBuffering,
            exoPositionMs = 299_100L,
            isScrubbing = false,
            isBuffering = false,
            currentDisplayedMs = 300_000L,
            nowElapsedMs = startElapsed + 4_500L
        )
        assertEquals(299_100L, arrivedPos)
        assertNull(clearedState.pendingTargetMs)

        // onPositionDiscontinuity clears settle when matching target, ignores unrelated position
        settle = SeekScrubLogic.beginSeek(targetMs = 600_000L, nowElapsedMs = 20_000L)
        assertEquals(600_000L, SeekScrubLogic.onPositionDiscontinuity(settle, 50_000L).pendingTargetMs)
        assertNull(SeekScrubLogic.onPositionDiscontinuity(settle, 598_500L).pendingTargetMs)

        // Rapid double-tap accumulation from pendingTargetMs (+10s -> +20s -> +30s, clamped to duration)
        val dur = 1_440_000L
        val t1 = SeekScrubLogic.accumulateSeekTarget(basePositionMs = 100_000L, pendingTargetMs = null, deltaMs = 10_000L, durationMs = dur)
        val t2 = SeekScrubLogic.accumulateSeekTarget(basePositionMs = 100_000L, pendingTargetMs = t1, deltaMs = 10_000L, durationMs = dur)
        val t3 = SeekScrubLogic.accumulateSeekTarget(basePositionMs = 100_000L, pendingTargetMs = t2, deltaMs = 10_000L, durationMs = dur)
        assertEquals(110_000L, t1)
        assertEquals(120_000L, t2)
        assertEquals(130_000L, t3)
        assertEquals("+30s", SeekScrubLogic.formatSeekDelta(30_000L))
        assertEquals("-20s", SeekScrubLogic.formatSeekDelta(-20_000L))
        assertEquals(dur, SeekScrubLogic.accumulateSeekTarget(1_435_000L, null, 10_000L, dur))
        assertEquals(0L, SeekScrubLogic.accumulateSeekTarget(5_000L, null, -10_000L, dur))
        assertEquals(0f, SeekScrubLogic.fractionForTouchX(-25f, 400f), 0.0001f)
        assertEquals(1f, SeekScrubLogic.fractionForTouchX(500f, 400f), 0.0001f)
        assertEquals(0.5f, SeekScrubLogic.fractionForTouchX(200f, 400f), 0.0001f)
    }

    @Test
    fun `playerViewModel recovers single-mirror stalls, resets attemptedFreshGate, preserves retry position, and auto-recovers offline`() =
        runTest(testDispatcher) {
            val gateCalls = AtomicInteger(0)
            var now = 100_000L
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val n = gateCalls.incrementAndGet()
                    val html = """
                        <html><body>
                        <div class="linetitle3"><a href="anime.php?anime1">Test Show</a> Episode 1</div>
                        <video id="vid"><source src="https://m$n.animeheaven.me/video.mp4?tok=$n" type="video/mp4"></video>
                        </body></html>
                    """.trimIndent()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(html.toResponseBody("text/html".toMediaType()))
                        .build()
                }
                .build()

            val policy = NetworkPolicy(
                connectivityManager = null,
                preloadModeProvider = { PreloadMode.AGGRESSIVE },
                allowLargeCellularBufferProvider = { false },
                offlineDebounceMs = 1_000L,
                initialSnapshotOverride = NetworkSnapshot(
                    isOnline = true,
                    isValidated = true,
                    isMetered = false,
                    isVpn = false,
                    transport = NetworkTransport.WIFI,
                    networkHandle = 1L,
                    dnsFingerprint = 1,
                    generation = 0L
                ),
                registerCallback = false
            )
            val client = AnimeHeavenClient(okHttpClient = okHttp, networkPolicy = policy, retryBackoffsMs = longArrayOf(0L))
            val db = FakeAppDatabase()
            val repo = AnimeHeavenRepository(client = client, database = db, networkGenerationProvider = { policy.currentGeneration })
            val settingsStore = AppSettingsStore(FakePrefsContext())
            val skipClient = SkipTimesClient(
                baseOkHttpClient = OkHttpClient.Builder().addInterceptor {
                    Response.Builder()
                        .request(it.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("application/json".toMediaType()))
                        .build()
                }.build()
            )
            val progressScope = CoroutineScope(SupervisorJob() + testDispatcher)

            val vm = PlayerViewModel(
                repository = repo,
                settingsStore = settingsStore,
                skipTimesClient = skipClient,
                initialEpisodeKey = "ep_single_1",
                initialAnimeId = "anime1",
                initialAnimeTitle = "Test Show",
                initialCoverUrl = "",
                progressScope = progressScope,
                videoCacheManager = null,
                preloader = null,
                networkPolicy = policy,
                clockMs = { now }
            )

            // Wait for initial single-mirror load
            awaitCondition { !vm.uiState.value.isLoading && vm.uiState.value.mirrorState.currentUrl != null }
            assertEquals("https://m1.animeheaven.me/video.mp4?tok=1", vm.uiState.value.mirrorState.currentUrl)
            assertEquals(1, gateCalls.get())

            // Single-mirror buffering stall at 45s MUST trigger fresh gate refresh (not return early!)
            vm.onBufferingStallDetected(currentPositionMs = 45_000L)
            awaitCondition { gateCalls.get() == 2 && !vm.uiState.value.isLoading }
            assertEquals("https://m2.animeheaven.me/video.mp4?tok=2", vm.uiState.value.mirrorState.currentUrl)
            assertEquals(45_000L, vm.uiState.value.initialResumePositionMs)
            assertTrue(vm.hasAttemptedFreshGate)

            // onPlaybackStarted resets attemptedFreshGate so future mid-episode token expiry can refresh again
            vm.onPlaybackStarted()
            assertFalse(vm.hasAttemptedFreshGate)

            // Advance past 10s cooldown -> HTTP 403/410 refreshes gate immediately at exact position
            now += PlayerViewModel.FRESH_GATE_COOLDOWN_MS + 1_000L
            vm.onMirrorPlaybackError(currentPositionMs = 92_000L, isHttpAuthOrExpired = true)
            awaitCondition { gateCalls.get() == 3 && !vm.uiState.value.isLoading }
            assertEquals("https://m3.animeheaven.me/video.mp4?tok=3", vm.uiState.value.mirrorState.currentUrl)
            assertEquals(92_000L, vm.uiState.value.initialResumePositionMs)

            // In-place mirror refresh keeps healthy activeUrl untouched while queueing fresh mirrors
            val freshStream = EpisodeStream(
                episodeKey = "ep_single_1",
                animeId = "anime1",
                animeTitle = "Test Show",
                episodeLabel = "Episode 1",
                videoSources = listOf("https://m99.animeheaven.me/video.mp4?tok=99"),
                prevEpisodeKey = null,
                prevEpisodeLabel = null,
                nextEpisodeKey = null,
                nextEpisodeLabel = null
            )
            vm.applyFreshMirrorsInPlace("ep_single_1", freshStream)
            assertEquals("https://m3.animeheaven.me/video.mp4?tok=3", vm.uiState.value.mirrorState.currentUrl)
            assertEquals(2, vm.uiState.value.mirrorState.totalCount)

            // Going offline during playback error enters non-destructive isReconnecting (no fatal error!)
            policy.onNetworkLostInternal(1L)
            awaitCondition { !policy.isOnline }
            vm.onMirrorPlaybackError(currentPositionMs = 123_000L)
            assertTrue(vm.uiState.value.isReconnecting)
            assertNull(vm.uiState.value.errorMessage)
            assertEquals(123_000L, vm.uiState.value.initialResumePositionMs)

            // Reconnecting automatically triggers gate reload at 123_000ms without tapping Retry!
            now += PlayerViewModel.FRESH_GATE_COOLDOWN_MS + 1_000L
            policy.onNetworkUpdatedInternal(
                networkId = 2L,
                isValidated = true,
                isMetered = false,
                isVpn = false,
                hasWifi = true,
                hasEthernet = false,
                hasCellular = false
            )
            awaitCondition { gateCalls.get() == 4 && !vm.uiState.value.isLoading && !vm.uiState.value.isReconnecting }
            assertEquals("https://m4.animeheaven.me/video.mp4?tok=4", vm.uiState.value.mirrorState.currentUrl)
            assertEquals(123_000L, vm.uiState.value.initialResumePositionMs)

            // retryCurrentEpisode preserves lastKnownPositionMs
            vm.updateBoosterProgress(positionMs = 210_000L, durationMs = 1_440_000L, bufferedMs = 230_000L)
            vm.retryCurrentEpisode()
            awaitCondition { gateCalls.get() == 5 && !vm.uiState.value.isLoading }
            assertEquals(210_000L, vm.uiState.value.initialResumePositionMs)

            // A short same-network flap never commits offline, but still resumes a stalled player.
            policy.onNetworkLostInternal(2L)
            vm.onMirrorPlaybackError(currentPositionMs = 240_000L)
            assertTrue(vm.uiState.value.isReconnecting)
            policy.onNetworkUpdatedInternal(
                networkId = 2L, isValidated = true, isMetered = false, isVpn = false,
                hasWifi = true, hasEthernet = false, hasCellular = false
            )
            awaitCondition { gateCalls.get() == 6 && !vm.uiState.value.isLoading && !vm.uiState.value.isReconnecting }
            assertEquals(240_000L, vm.uiState.value.initialResumePositionMs)

            // Zero is a real seek target, not a signal to restore the old playhead.
            vm.updateBoosterProgress(positionMs = 0L, durationMs = 1_440_000L)
            vm.retryCurrentEpisode()
            awaitCondition { gateCalls.get() == 7 && !vm.uiState.value.isLoading }
            assertEquals(0L, vm.uiState.value.initialResumePositionMs)
        }

    private fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10L)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateInstance(clazz: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, clazz) as T
    }

    private class FakePrefsContext : ContextWrapper(null) {
        private val prefs = InMemorySharedPreferences()
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    private class FakeAppDatabase : AppDatabase() {
        private val webCache = ConcurrentHashMap<String, WebCacheEntity>()
        private val progress = ConcurrentHashMap<String, WatchProgressEntity>()

        private val bookmarkDaoProxy = Proxy.newProxyInstance(
            BookmarkDao::class.java.classLoader,
            arrayOf(BookmarkDao::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "observeAll", "observeBookmarkedIds" -> emptyFlow<Any>()
                "getAllIdsOnce" -> emptyList<String>()
                "isBookmarked" -> false
                else -> Unit
            }
        } as BookmarkDao

        private val watchProgressDaoProxy = Proxy.newProxyInstance(
            WatchProgressDao::class.java.classLoader,
            arrayOf(WatchProgressDao::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getByEpisodeKey" -> progress[args?.get(0) as? String]
                "upsert" -> {
                    val entity = args?.get(0) as? WatchProgressEntity
                    if (entity != null) progress[entity.episodeKey] = entity
                    Unit
                }
                "getRecentOnce", "getLatestPerAnimeOnce" -> progress.values.toList()
                "observeAll", "observeLatestPerAnime", "observeByAnime" -> emptyFlow<Any>()
                else -> Unit
            }
        } as WatchProgressDao

        private val searchHistoryDaoProxy = Proxy.newProxyInstance(
            SearchHistoryDao::class.java.classLoader,
            arrayOf(SearchHistoryDao::class.java)
        ) { _, method, _ ->
            if (method.name == "observeRecent") emptyFlow<Any>() else Unit
        } as SearchHistoryDao

        private val webCacheDaoProxy = Proxy.newProxyInstance(
            WebCacheDao::class.java.classLoader,
            arrayOf(WebCacheDao::class.java)
        ) { _, method, args ->
            when (method.name) {
                "get" -> webCache[args?.get(0) as? String]
                "upsert" -> {
                    val entity = args?.get(0) as? WebCacheEntity
                    if (entity != null) webCache[entity.cacheKey] = entity
                    Unit
                }
                "delete" -> {
                    webCache.remove(args?.get(0) as? String)
                    Unit
                }
                "clearAll" -> { webCache.clear(); Unit }
                "countCachedPages" -> webCache.size
                "totalPayloadBytes" -> 0L
                "getByKeys", "getRecentDetails", "getRecentStreams", "getRecentVideoMeta", "getRecentArtwork" ->
                    emptyList<WebCacheEntity>()
                else -> Unit
            }
        } as WebCacheDao

        override fun bookmarkDao(): BookmarkDao = bookmarkDaoProxy
        override fun watchProgressDao(): WatchProgressDao = watchProgressDaoProxy
        override fun searchHistoryDao(): SearchHistoryDao = searchHistoryDaoProxy
        override fun webCacheDao(): WebCacheDao = webCacheDaoProxy
        override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper =
            throw UnsupportedOperationException()
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "bookmarks")
        override fun clearAllTables() {
            webCache.clear()
            progress.clear()
        }
    }
}
