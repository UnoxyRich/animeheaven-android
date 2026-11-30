package me.animeheaven.android.ui.screens.player

import kotlin.math.abs

/**
 * Pure, unit-testable seekbar & scrubbing settle-guard logic that prevents visual snap-back
 * while ExoPlayer is seeking/buffering to a new target, and accumulates rapid double-tap seeks.
 */
data class SeekSettleState(
    val pendingTargetMs: Long? = null,
    val deadlineElapsedMs: Long = 0L
)

object SeekScrubLogic {
    const val DEFAULT_SETTLE_WINDOW_MS = 2_500L
    const val HARD_SETTLE_CAP_EXTRA_MS = 6_000L
    const val SETTLE_TOLERANCE_MS = 2_500L

    fun beginSeek(
        targetMs: Long,
        nowElapsedMs: Long,
        settleWindowMs: Long = DEFAULT_SETTLE_WINDOW_MS
    ): SeekSettleState = SeekSettleState(
        pendingTargetMs = targetMs.coerceAtLeast(0L),
        deadlineElapsedMs = nowElapsedMs + settleWindowMs
    )

    fun resolveDisplayedPosition(
        state: SeekSettleState,
        exoPositionMs: Long,
        isScrubbing: Boolean,
        isBuffering: Boolean,
        currentDisplayedMs: Long,
        nowElapsedMs: Long
    ): Pair<Long, SeekSettleState> {
        if (isScrubbing) {
            return currentDisplayedMs to state
        }
        val target = state.pendingTargetMs ?: return exoPositionMs.coerceAtLeast(0L) to state
        val clampedExo = exoPositionMs.coerceAtLeast(0L)
        val arrived = abs(clampedExo - target) <= SETTLE_TOLERANCE_MS
        val softExpired = !isBuffering && nowElapsedMs >= state.deadlineElapsedMs
        val hardExpired = nowElapsedMs >= state.deadlineElapsedMs + HARD_SETTLE_CAP_EXTRA_MS
        return if (arrived || softExpired || hardExpired) {
            clampedExo to SeekSettleState()
        } else {
            target to state
        }
    }

    fun onPositionDiscontinuity(
        state: SeekSettleState,
        newPositionMs: Long
    ): SeekSettleState {
        val target = state.pendingTargetMs ?: return state
        return if (abs(newPositionMs.coerceAtLeast(0L) - target) <= SETTLE_TOLERANCE_MS) {
            SeekSettleState()
        } else {
            state
        }
    }

    fun accumulateSeekTarget(
        basePositionMs: Long,
        pendingTargetMs: Long?,
        deltaMs: Long,
        durationMs: Long
    ): Long {
        val base = (pendingTargetMs ?: basePositionMs).coerceAtLeast(0L)
        val raw = (base + deltaMs).coerceAtLeast(0L)
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }

    fun formatSeekDelta(totalDeltaMs: Long): String {
        val secs = (totalDeltaMs / 1000L).toInt()
        return if (secs >= 0) "+${secs}s" else "${secs}s"
    }

    fun fractionForTouchX(touchX: Float, widthPx: Float): Float {
        val safeWidth = widthPx.coerceAtLeast(1f)
        return (touchX / safeWidth).coerceIn(0f, 1f)
    }
}
