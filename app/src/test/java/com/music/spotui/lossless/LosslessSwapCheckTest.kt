package com.music.spotui.lossless

import com.music.spotui.di.LosslessSwapCheck
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LosslessSwapCheckTest {
    private fun ok(
        seekable: Boolean = true,
        wanted: Long = 9_000,
        landed: Long = 9_000,
        yt: Long = 200_000,
        flac: Long = 200_300,
    ) = LosslessSwapCheck.isSafe(seekable, wanted, landed, yt, flac)

    @Test fun samePositionAndLength_isSafe() = assertTrue(ok())

    // Unseekable FLAC (no seek table, unknown length) starts at 0: that is the
    // "first seconds play twice" bug.
    @Test fun unseekable_isNotSafe() = assertFalse(ok(seekable = false))

    @Test fun landedAtStart_isNotSafe() = assertFalse(ok(landed = 0))

    // YouTube upload with a few extra seconds of intro/outro: same position is a
    // different moment of the song.
    @Test fun lengthsDifferBySeconds_isNotSafe() = assertFalse(ok(flac = 205_000))

    @Test fun unknownDuration_onlyChecksPosition() {
        assertTrue(ok(yt = -1))
        assertTrue(ok(flac = -1))
    }
}
