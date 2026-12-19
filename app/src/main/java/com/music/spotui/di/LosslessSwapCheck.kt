package com.music.spotui.di

import kotlin.math.abs

/**
 * Decides whether a mid-song switch from the quick-start (YouTube) stream to the
 * lossless copy will continue at the same moment of the song.
 *
 * Two things make the switch replay part of the song:
 *  - the FLAC can't seek (no seek table and unknown length), so ExoPlayer starts
 *    it from 0 even though we asked for the current position;
 *  - the YouTube upload is a different edit (extra intro / silence), so the same
 *    position is a different moment in each copy.
 * In either case it is better to keep the current stream for this play; the
 * lossless URL stays cached, so the next play starts lossless straight away.
 */
object LosslessSwapCheck {
    /** How far the FLAC may land from the requested position. */
    const val POSITION_TOLERANCE_MS = 1_500L

    /** How much the two copies' lengths may differ before we call them different edits. */
    const val DURATION_TOLERANCE_MS = 2_000L

    /** Durations <= 0 (C.TIME_UNSET is negative) are treated as unknown and skipped. */
    fun isSafe(
        seekable: Boolean,
        requestedMs: Long,
        landedMs: Long,
        currentDurationMs: Long,
        losslessDurationMs: Long,
    ): Boolean {
        if (!seekable) return false
        if (abs(landedMs - requestedMs) > POSITION_TOLERANCE_MS) return false
        if (currentDurationMs > 0 && losslessDurationMs > 0 &&
            abs(currentDurationMs - losslessDurationMs) > DURATION_TOLERANCE_MS
        ) return false
        return true
    }
}
