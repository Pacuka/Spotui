package com.music.spotui.data.recommendation

import com.music.spotui.data.entity.SongsModel
import com.music.spotui.ui.repository.AppRepository

/**
 * Shared "always fresh" autoplay radio state. Keeps track of Spotify tracks that
 * already started in this session so radio never appends them again, and asks for
 * several seeds in turn if one only returns duplicates — so playback keeps finding
 * new music instead of repeating the same queue.
 */
object AutoplayRadio {
    private const val MAX_SEEN = 400
    private val seenSpotifyIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** Remember a track once it actually starts, so future radio never repeats it. */
    fun markStarted(spotifyTrackId: String?) {
        val id = spotifyTrackId?.takeIf { it.isNotBlank() } ?: return
        synchronized(seenSpotifyIds) {
            seenSpotifyIds.remove(id)
            seenSpotifyIds.add(id)
            while (seenSpotifyIds.size > MAX_SEEN) {
                val it = seenSpotifyIds.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
        }
    }

    fun clear() = synchronized(seenSpotifyIds) { seenSpotifyIds.clear() }

    private fun filterFresh(recs: List<SongsModel>, existing: List<SongsModel>): List<SongsModel> {
        val existingIds = existing.mapTo(HashSet()) { it.id }
        val existingSp = existing.mapNotNullTo(HashSet()) { it.spotifyTrackId.ifBlank { null } }
        synchronized(seenSpotifyIds) {
            return recs.filter { s ->
                val sp = s.spotifyTrackId.ifBlank { null }
                s.id !in existingIds &&
                    (sp == null || (sp !in existingSp && sp !in seenSpotifyIds))
            }
        }
    }

    /**
     * Fresh recommendations to append. Tries the newest seed (the current track)
     * first, then older seeds, so even if the newest only returns tracks already in
     * the queue / already played we still get new music.
     */
    suspend fun fetchFresh(
        repository: AppRepository,
        seeds: List<String>,
        existing: List<SongsModel>,
        want: Int = 20,
    ): List<SongsModel> {
        val clean = seeds.filter { it.isNotBlank() }.distinct()
        if (clean.isEmpty()) return emptyList()
        val newest = clean.last()
        val attempts = listOfNotNull(
            listOf(newest),
            clean.takeLast(3).takeIf { it.size > 1 },
            clean.takeLast(5).takeIf { it.size > 1 },
            clean.take(3).takeIf { it.size > 1 },
            clean.take(1).takeIf { newest !in clean.take(1) },
        ).distinct()
        val out = LinkedHashMap<Int, SongsModel>()
        var latest = existing
        for (attempt in attempts) {
            if (out.size >= want) break
            val recs = runCatching { repository.provideRecommendations(attempt) }
                .getOrDefault(emptyList())
            for (s in filterFresh(recs, latest)) {
                if (out.size >= want) break
                out.put(s.id, s)
            }
            if (out.isNotEmpty()) latest = latest + out.values
        }
        return out.values.toList()
    }
}
