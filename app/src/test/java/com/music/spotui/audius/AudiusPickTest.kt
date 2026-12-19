package com.music.spotui.audius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudiusPickTest {
    private fun hit(id: String, title: String, artist: String, dur: Int) =
        AudiusSource.Hit(id, title, artist, dur)

    @Test
    fun picksMatchingRecording() {
        val hits = listOf(
            hit("a", "Get Lucky (Cover)", "Somebody Else", 370),
            hit("b", "Get Lucky", "Daft Punk", 369),
        )
        val picked = AudiusSource.pickHit(hits, "Get Lucky", "Daft Punk", 369)
        assertEquals("b", picked?.id)
    }

    @Test
    fun rejectsWrongArtistOrLength() {
        val hits = listOf(
            hit("a", "Get Lucky", "Random Uploader", 369),
            hit("b", "Get Lucky", "Daft Punk", 120),
        )
        assertNull(AudiusSource.pickHit(hits, "Get Lucky", "Daft Punk", 369))
    }

    @Test
    fun matchesUploaderContainingArtist() {
        val hits = listOf(hit("x", "Around the World", "Daft Punk Official", 428))
        assertEquals("x", AudiusSource.pickHit(hits, "Around the World", "Daft Punk", 429)?.id)
    }
}
