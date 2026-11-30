package me.animeheaven.android.data.cache

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRendererCapabilitiesList
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import kotlin.math.abs

internal class WarmupPoolRegistry<S : Any>(
    private val maxEntries: Int = MAX_WARMED_SOURCES,
    private val resumeToleranceMs: Long = RESUME_TOLERANCE_MS
) {
    private data class Entry<S : Any>(
        val episodeKey: String,
        val cacheKey: String,
        val resumePositionMs: Long,
        val source: S
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry<S>>(4, 0.75f, true)

    fun hasMatching(episodeKey: String, cacheKey: String, resumePositionMs: Long): Boolean =
        synchronized(lock) {
            val existing = entries[episodeKey]
            existing != null &&
                existing.cacheKey == cacheKey &&
                abs(existing.resumePositionMs - resumePositionMs) <= resumeToleranceMs
        }

    fun put(episodeKey: String, cacheKey: String, resumePositionMs: Long, source: S): List<S> {
        val evicted = mutableListOf<S>()
        synchronized(lock) {
            entries.remove(episodeKey)?.let { evicted.add(it.source) }
            while (entries.size >= maxEntries) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(oldestKey)?.let { evicted.add(it.source) }
            }
            entries[episodeKey] = Entry(episodeKey, cacheKey, resumePositionMs.coerceAtLeast(0L), source)
        }
        return evicted
    }

    /**
     * Removes and returns the matching entry; if an entry existed for [episodeKey] with a different
     * cache key or resume window, returns `null` as matched and the stale source as second element so
     * caller can release it.
     */
    fun take(episodeKey: String, cacheKey: String, resumePositionMs: Long): Pair<S?, S?> {
        if (episodeKey.isBlank()) return null to null
        val entry = synchronized(lock) { entries.remove(episodeKey) } ?: return null to null
        val matches = entry.cacheKey == cacheKey &&
            abs(entry.resumePositionMs - resumePositionMs) <= resumeToleranceMs
        return if (matches) entry.source to null else null to entry.source
    }

    fun removeByEpisode(episodeKey: String): S? =
        synchronized(lock) { entries.remove(episodeKey)?.source }

    fun removeBySource(source: S): Boolean = synchronized(lock) {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.source === source) {
                iter.remove()
                return@synchronized true
            }
        }
        false
    }

    fun clearAll(): List<S> = synchronized(lock) {
        entries.values.map { it.source }.also { entries.clear() }
    }

    companion object {
        const val RESUME_TOLERANCE_MS = 5_000L
        const val MAX_WARMED_SOURCES = 2
    }
}

@OptIn(UnstableApi::class)
class PlayerWarmupPool(
    context: Context,
    private val mediaSourceFactory: MediaSource.Factory
) {
    private val appContext = context.applicationContext
    private val playbackThread = HandlerThread("ah-exo-playback", Process.THREAD_PRIORITY_AUDIO).apply {
        start()
    }
    val playbackLooper: Looper = playbackThread.looper
    private val preloadHandler = Handler(playbackLooper)

    private val registry = WarmupPoolRegistry<PreloadMediaSource>()

    private val preloadFactory: PreloadMediaSource.Factory by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val bandwidthMeter = DefaultBandwidthMeter.getSingletonInstance(appContext)
        val trackSelector = DefaultTrackSelector(appContext).apply {
            init({}, bandwidthMeter)
        }
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()
        val capabilities = DefaultRendererCapabilitiesList.Factory(renderersFactory)
            .createRendererCapabilitiesList()
            .rendererCapabilities
        val allocator = DefaultAllocator(true, 64 * 1024)
        val control = object : PreloadMediaSource.PreloadControl {
            override fun onSourcePrepared(mediaSource: PreloadMediaSource): Boolean = true

            override fun onTracksSelected(mediaSource: PreloadMediaSource): Boolean = true

            override fun onContinueLoadingRequested(
                mediaSource: PreloadMediaSource,
                bufferedDurationUs: Long
            ): Boolean = bufferedDurationUs < TARGET_PRELOAD_DURATION_US

            override fun onUsedByPlayer(mediaSource: PreloadMediaSource) = Unit

            override fun onPreloadError(error: PreloadException, mediaSource: PreloadMediaSource) {
                registry.removeBySource(mediaSource)
                releaseSourceOnLooper(mediaSource)
            }
        }
        PreloadMediaSource.Factory(
            mediaSourceFactory,
            control,
            trackSelector,
            bandwidthMeter,
            capabilities,
            allocator,
            playbackLooper
        )
    }

    fun preloadEpisode(
        episodeKey: String,
        url: String,
        cacheKey: String,
        resumePositionMs: Long = 0L
    ) {
        if (episodeKey.isBlank() || url.isBlank() || cacheKey.isBlank()) return
        if (registry.hasMatching(episodeKey, cacheKey, resumePositionMs)) return
        preloadHandler.post {
            runCatching {
                val mediaItem = MediaItem.Builder()
                    .setUri(url)
                    .setMediaId(episodeKey)
                    .setCustomCacheKey(cacheKey)
                    .build()
                val source = preloadFactory.createMediaSource(mediaItem)
                val evicted = registry.put(episodeKey, cacheKey, resumePositionMs.coerceAtLeast(0L), source)
                evicted.forEach { runCatching { it.releasePreloadMediaSource() } }
                source.preload(resumePositionMs.coerceAtLeast(0L) * 1000L)
            }
        }
    }

    fun takePreparedSource(
        episodeKey: String,
        cacheKey: String,
        resumePositionMs: Long
    ): PreloadMediaSource? {
        val (matched, stale) = registry.take(episodeKey, cacheKey, resumePositionMs)
        if (stale != null) {
            releaseSourceOnLooper(stale)
        }
        return matched
    }

    fun releaseEpisode(episodeKey: String) {
        val source = registry.removeByEpisode(episodeKey) ?: return
        releaseSourceOnLooper(source)
    }

    fun releaseAll() {
        val toRelease = registry.clearAll()
        if (toRelease.isNotEmpty()) {
            preloadHandler.post {
                toRelease.forEach { runCatching { it.releasePreloadMediaSource() } }
            }
        }
    }

    private fun releaseSourceOnLooper(source: PreloadMediaSource) {
        preloadHandler.post {
            runCatching { source.releasePreloadMediaSource() }
        }
    }

    companion object {
        private const val TARGET_PRELOAD_DURATION_US = 6_000_000L
    }
}
