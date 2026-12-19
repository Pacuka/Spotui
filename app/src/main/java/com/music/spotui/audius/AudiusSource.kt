package com.music.spotui.audius

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Audius (audius.co) — a free, open music streaming network with a public HTTP API
 * (no account, no API key). Used as an additional audio source next to YouTube /
 * Deezer / lossless: we search by "title artist", accept only a verifiably matching
 * recording (title + artist + length) and give the stream URL to ExoPlayer.
 */
object AudiusSource {
    private const val TAG = "AudiusSource"
    private const val APP_NAME = "Spotui"
    private const val BASE = "https://api.audius.co/v1"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    sealed interface Result {
        data class Success(val url: String, val qualityLabel: String = "MP3") : Result
        data object NotFound : Result
        data class Error(val message: String) : Result
    }

    data class Hit(
        val id: String,
        val title: String,
        val artist: String,
        val durationSec: Int,
    )

    suspend fun resolve(
        title: String,
        artist: String,
        durationSec: Int = 0,
        searchQuery: String = "",
    ): Result = withContext(Dispatchers.IO) {
        val query = listOf(title, artist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { searchQuery }
        if (query.isBlank()) return@withContext Result.NotFound
        val hits = search(query)
        if (hits.isEmpty()) return@withContext Result.NotFound
        val hit = pickHit(hits, title, artist, durationSec)
            ?: return@withContext Result.NotFound
        val stream = "$BASE/tracks/${hit.id}/stream?app_name=$APP_NAME"
        Log.d(TAG, "matched '$title' by '$artist' -> ${hit.id} (${hit.title})")
        Result.Success(stream, "MP3")
    }

    private fun search(query: String): List<Hit> = runCatching {
        val q = URLEncoder.encode(query, "UTF-8")
        val body = get("$BASE/tracks/search?query=$q&limit=15&app_name=$APP_NAME")
        val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            if (o.optBoolean("is_delete", false) || !o.optBoolean("is_streamable", true)) {
                return@mapNotNull null
            }
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Hit(
                id = id,
                title = o.optString("title"),
                artist = o.optJSONObject("user")?.optString("name").orEmpty(),
                durationSec = o.optInt("duration", 0),
            )
        }
    }.onFailure { Log.d(TAG, "search failed: ${it.message}") }.getOrDefault(emptyList())

    /**
     * Picks a hit that is the same recording: normalized title matches, one of the
     * track's artists matches the Audius uploader, and the length is within 4 s
     * (covers / live versions / remixes are rejected).
     */
    internal fun pickHit(hits: List<Hit>, title: String, artist: String, durationSec: Int): Hit? {
        if (title.isBlank() || artist.isBlank()) return null
        fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        val wantTitle = norm(title)
        val wantArtists = artist.split(",", "&", "feat.", "ft.")
            .map { norm(it) }
            .filter { it.isNotBlank() }
        return hits.firstOrNull { h ->
            val ht = norm(h.title)
            val ha = norm(h.artist)
            if (ht.isBlank() || ha.isBlank()) return@firstOrNull false
            val titleOk = ht == wantTitle || ht.contains(wantTitle) || wantTitle.contains(ht)
            val artistOk = wantArtists.any { it.isNotBlank() && (ha.contains(it) || it.contains(ha)) }
            val durationOk = durationSec <= 0 || h.durationSec <= 0 ||
                kotlin.math.abs(h.durationSec - durationSec) <= 4
            titleOk && artistOk && durationOk
        }
    }

    private fun get(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
