package me.animeheaven.android.data.cache

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import java.util.TreeSet

/**
 * Two-tier Media3 [CacheEvictor] that protects preloaded hot-start, Continue Watching resume,
 * and Watch Next byte windows (Tier A, up to [protectedRatio] of [maxBytes]) from being evicted
 * by watched full-episode streaming history (Tier B).
 *
 * Uses an O(1)-keyed [spansByKey] index so 2–8 GB caches never perform O(N) TreeSet scans
 * during hot-window pinning or trailing chunk demotion.
 */
@OptIn(UnstableApi::class)
class PinnedPriorityCacheEvictor(
    maxBytes: Long,
    protectedRatio: Double = 0.50
) : CacheEvictor {

    private val clampedProtectedRatio: Double = protectedRatio.coerceIn(0.1, 0.8)

    @Volatile
    private var maxBytes: Long = maxBytes.coerceAtLeast(0L)

    @Volatile
    private var protectedBudgetBytes: Long =
        (this.maxBytes * clampedProtectedRatio).toLong()

    private val spanComparator = Comparator<CacheSpan> { lhs, rhs ->
        val d = lhs.lastTouchTimestamp - rhs.lastTouchTimestamp
        if (d == 0L) lhs.compareTo(rhs) else if (d < 0L) -1 else 1
    }

    private val lock = Any()
    private val protectedSpans = TreeSet(spanComparator)
    private val evictableSpans = TreeSet(spanComparator)
    private val spansByKey = HashMap<String, MutableSet<CacheSpan>>()
    private val hotRangesByKey = LinkedHashMap<String, MutableList<LongRange>>(128, 0.75f, true)

    private var protectedBytes: Long = 0L
    private var evictableBytes: Long = 0L

    val maxCacheBytes: Long
        get() = maxBytes

    val totalTrackedBytes: Long
        get() = synchronized(lock) { protectedBytes + evictableBytes }

    val protectedTrackedBytes: Long
        get() = synchronized(lock) { protectedBytes }

    val evictableTrackedBytes: Long
        get() = synchronized(lock) { evictableBytes }

    fun updateMaxBytes(cache: Cache?, newMaxBytes: Long) {
        val clamped = newMaxBytes.coerceAtLeast(0L)
        val shrank: Boolean
        synchronized(lock) {
            shrank = clamped < maxBytes
            maxBytes = clamped
            protectedBudgetBytes = (clamped * clampedProtectedRatio).toLong()
        }
        if (shrank && cache != null) {
            evictCache(cache, 0L)
        }
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) {
            evictCache(cache, length)
        }
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        synchronized(lock) {
            val added = if (isSpanProtectedLocked(span.key, span.position, span.length)) {
                if (protectedSpans.add(span)) {
                    protectedBytes += span.length
                    true
                } else {
                    false
                }
            } else {
                if (evictableSpans.add(span)) {
                    evictableBytes += span.length
                    true
                } else {
                    false
                }
            }
            if (added) {
                spansByKey.getOrPut(span.key) { HashSet() }.add(span)
            }
        }
        evictCache(cache, 0L)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        synchronized(lock) {
            val removed = if (protectedSpans.remove(span)) {
                protectedBytes = (protectedBytes - span.length).coerceAtLeast(0L)
                true
            } else if (evictableSpans.remove(span)) {
                evictableBytes = (evictableBytes - span.length).coerceAtLeast(0L)
                true
            } else {
                false
            }
            if (removed) {
                val keySet = spansByKey[span.key]
                if (keySet != null) {
                    keySet.remove(span)
                    if (keySet.isEmpty()) {
                        spansByKey.remove(span.key)
                    }
                }
            }
        }
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    fun markHotWindow(cacheKey: String, startByte: Long, endByteExclusive: Long) {
        if (cacheKey.isBlank() || endByteExclusive <= startByte) return
        val clampedStart = startByte.coerceAtLeast(0L)
        val newRange = clampedStart until endByteExclusive
        synchronized(lock) {
            val ranges = hotRangesByKey.getOrPut(cacheKey) { ArrayList(3) }
            ranges.add(newRange)
            mergeRangesInPlace(ranges)
            if (ranges.size > MAX_RANGES_PER_KEY) {
                ranges.subList(0, ranges.size - MAX_RANGES_PER_KEY).clear()
            }
            if (hotRangesByKey.size > MAX_PINNED_KEYS) {
                val oldestKey = hotRangesByKey.keys.firstOrNull { it != cacheKey }
                if (oldestKey != null) unpinKeyLocked(oldestKey)
            }

            val keySpans = spansByKey[cacheKey] ?: return
            for (span in keySpans) {
                if (overlapsRange(span.position, span.length, newRange) && evictableSpans.remove(span)) {
                    evictableBytes = (evictableBytes - span.length).coerceAtLeast(0L)
                    if (protectedSpans.add(span)) {
                        protectedBytes += span.length
                    }
                }
            }
        }
    }

    fun demoteTrailingChunks(cacheKey: String, behindByteOffset: Long) {
        if (cacheKey.isBlank() || behindByteOffset <= 0L) return
        synchronized(lock) {
            val ranges = hotRangesByKey[cacheKey]
            if (ranges != null) {
                val updated = ArrayList<LongRange>(ranges.size)
                for (r in ranges) {
                    if (r.last >= behindByteOffset) {
                        updated.add(maxOf(r.first, behindByteOffset)..r.last)
                    }
                }
                if (updated.isEmpty()) {
                    hotRangesByKey.remove(cacheKey)
                } else {
                    hotRangesByKey[cacheKey] = updated
                }
            }
            val keySpans = spansByKey[cacheKey] ?: return
            for (span in keySpans) {
                if ((span.position + span.length) <= behindByteOffset && protectedSpans.remove(span)) {
                    protectedBytes = (protectedBytes - span.length).coerceAtLeast(0L)
                    if (evictableSpans.add(span)) {
                        evictableBytes += span.length
                    }
                }
            }
        }
    }

    fun unpinKey(cacheKey: String) {
        if (cacheKey.isBlank()) return
        synchronized(lock) {
            unpinKeyLocked(cacheKey)
        }
    }

    fun clearPins() {
        synchronized(lock) {
            hotRangesByKey.clear()
            for (span in protectedSpans) {
                if (evictableSpans.add(span)) {
                    evictableBytes += span.length
                }
            }
            protectedSpans.clear()
            protectedBytes = 0L
        }
    }

    private fun unpinKeyLocked(cacheKey: String) {
        hotRangesByKey.remove(cacheKey)
        val keySpans = spansByKey[cacheKey] ?: return
        for (span in keySpans) {
            if (protectedSpans.remove(span)) {
                protectedBytes = (protectedBytes - span.length).coerceAtLeast(0L)
                if (evictableSpans.add(span)) {
                    evictableBytes += span.length
                }
            }
        }
    }

    private fun isSpanProtectedLocked(key: String, position: Long, length: Long): Boolean {
        val ranges = hotRangesByKey[key] ?: return false
        for (r in ranges) {
            if (overlapsRange(position, length, r)) return true
        }
        return false
    }

    private fun overlapsRange(position: Long, length: Long, range: LongRange): Boolean {
        val spanEnd = position + length - 1L
        return position <= range.last && spanEnd >= range.first
    }

    private fun evictCache(cache: Cache, requiredSpace: Long) {
        val maxIterations = synchronized(lock) {
            maxOf(8192, (protectedSpans.size + evictableSpans.size) + 256)
        }
        var safetyIterations = 0
        while (safetyIterations < maxIterations) {
            safetyIterations++
            val candidate: CacheSpan = synchronized(lock) {
                val total = protectedBytes + evictableBytes
                val overTotal = total + requiredSpace > maxBytes
                val overProtectedCap = protectedBytes > protectedBudgetBytes && overTotal
                when {
                    !overTotal -> return
                    overProtectedCap && protectedSpans.isNotEmpty() -> protectedSpans.first()
                    evictableSpans.isNotEmpty() -> evictableSpans.first()
                    protectedSpans.isNotEmpty() -> protectedSpans.first()
                    else -> return
                }
            }
            val sizeBefore = totalTrackedBytes
            cache.removeSpan(candidate)
            if (totalTrackedBytes >= sizeBefore) {
                break
            }
        }
    }

    private fun mergeRangesInPlace(ranges: MutableList<LongRange>) {
        if (ranges.size <= 1) return
        ranges.sortBy { it.first }
        val merged = ArrayList<LongRange>(ranges.size)
        var cur = ranges[0]
        for (i in 1 until ranges.size) {
            val next = ranges[i]
            if (next.first <= cur.last + 1L) {
                cur = cur.first..maxOf(cur.last, next.last)
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        ranges.clear()
        ranges.addAll(merged)
    }

    companion object {
        private const val MAX_RANGES_PER_KEY = 6
        private const val MAX_PINNED_KEYS = 160
    }
}
