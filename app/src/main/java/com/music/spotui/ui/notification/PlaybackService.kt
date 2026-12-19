package com.music.spotui.ui.notification

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.music.spotui.MainActivity
import com.music.spotui.data.api.Api
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.CurrentSongState
import com.music.spotui.di.SongPlayer
import com.music.spotui.di.SpotifyWebPlayer
import com.music.spotui.ui.repository.AppRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Hosts a [MediaSession] over the app's single ExoPlayer (owned by [SongPlayer]).
 * This is what surfaces the track in the system notification center / lock screen
 * and routes the notification's transport controls (play/pause/seek/next/prev)
 * back into playback. Next/previous are wired to the in-app queue because our
 * player only ever holds one resolved stream at a time (YouTube URLs are resolved
 * lazily per track), so we advance the queue ourselves rather than via a playlist.
 *
 * It is a [MediaLibraryService] (not just a session service) so Android Auto can
 * browse the library — Liked Songs, Downloads, playlists and albums — and start
 * playback from the car.
 */
@AndroidEntryPoint
class PlaybackService : MediaLibraryService() {

    @Inject lateinit var currentSongState: CurrentSongState
    @Inject lateinit var repository: AppRepository

    private var mediaSession: MediaLibrarySession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Android Auto browse cache: mediaId → track, and mediaId → the list it was
    // browsed from (so playing a track queues its whole playlist/album).
    private val trackById = java.util.concurrent.ConcurrentHashMap<String, SongsModel>()
    private val queueByTrackId = java.util.concurrent.ConcurrentHashMap<String, List<SongsModel>>()
    private var webPlayer: WebMediaPlayer? = null
    private var showingWeb = false

    override fun onCreate() {
        super.onCreate()
        SongPlayer.ensureCreated(this)
        // Let the player advance the in-app queue itself during a crossfade.
        SongPlayer.bindState(currentSongState)
        val base = SongPlayer.exoPlayer ?: return

        // Tapping the notification opens the app (back on the Now Playing screen).
        val activityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this, 0, activityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        webPlayer = WebMediaPlayer(mainLooper, currentSongState) { forward -> advance(forward) }

        mediaSession = MediaLibrarySession.Builder(this, wrap(base), LibraryCallback())
            .setSessionActivity(sessionActivity)
            .build()

        // When a crossfade promotes a new ExoPlayer instance, re-bind the session to it
        // (runs on the main thread; setPlayer is the supported way to swap a session's player).
        SongPlayer.onPlayerSwapped = { newPlayer ->
            if (!showingWeb) mediaSession?.player = wrap(newPlayer)
        }

        // When stream resolution fails for a track, skip it automatically so the
        // queue keeps moving instead of going silent (issues 2 + 3).
        SongPlayer.onStreamFailed = { _ ->
            advance(forward = true)
        }
        SongPlayer.onTrackEnded = { onTrackEnded() }
        SongPlayer.onPreloadedTrackStarted = { query -> onPreloadedTrackStarted(query) }

        // Another Spotify app (PC, TV…) picked this phone as its Connect device: play
        // the selected track with our own source engine (no ads, no DRM) and mirror
        // play/pause. The hidden web player only acts as the remote control.
        SpotifyWebPlayer.onConnectState = { trackId, playing, positionMs, meta ->
            serviceScope.launch { onConnectRemoteState(trackId, playing, positionMs, meta) }
        }
        SpotifyWebPlayer.onConnectPosition = { trackId, positionMs ->
            onConnectRemotePosition(trackId, positionMs)
        }

        // Another device took the Connect session over (e.g. playback moved back to
        // the PC): stop the phone's audio so it doesn't keep playing in the background.
        SpotifyWebPlayer.onConnectInactive = {
            connectSyncJob?.cancel()
            connectSyncJob = null
            connectTrackId = ""
            connectPlaying = false
            if (SongPlayer.isPlaying()) SongPlayer.pause()
        }

        // As the hidden web player streams, keep the notification in sync and swap
        // the session between the web player (during web playback) and the ExoPlayer.
        SpotifyWebPlayer.onStateChanged = {
            syncSessionPlayer()
            if (showingWeb) {
                webPlayer?.refresh()
                // Reflect the web player's real play/pause state into the in-app UI
                // so the on-screen icon matches after the notification's pause.
                currentSongState.updatePlayingState(SpotifyWebPlayer.isPlaying)
            }
        }
    }

    /** Point the media session at whichever engine is currently producing audio. */
    private fun syncSessionPlayer() {
        val wantWeb = SongPlayer.webPlaybackActive()
        if (wantWeb == showingWeb) return
        showingWeb = wantWeb
        val session = mediaSession ?: return
        session.player = if (wantWeb) {
            webPlayer ?: return
        } else {
            wrap(SongPlayer.exoPlayer ?: return)
        }
    }

    /** Wrap an ExoPlayer so the media session routes next/previous to our in-app queue
     *  (the player only ever holds one resolved stream at a time). */
    private fun wrap(base: Player): ForwardingPlayer = object : ForwardingPlayer(base) {
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .add(COMMAND_SEEK_TO_NEXT)
                .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(COMMAND_SEEK_TO_PREVIOUS)
                .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(COMMAND_SEEK_FORWARD)
                .add(COMMAND_SEEK_BACK)
                .build()

        override fun isCommandAvailable(command: Int): Boolean = when (command) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            COMMAND_SEEK_FORWARD, COMMAND_SEEK_BACK -> true
            else -> super.isCommandAvailable(command)
        }

        // ForwardingPlayer hands listeners the base player's commands, so on every
        // track change the session dropped the next we add above: the notification
        // kept "previous" (ExoPlayer has it) but lost "next" (#89).
        private val wrappedListeners = HashMap<Player.Listener, Player.Listener>()
        private val self = this

        override fun addListener(listener: Player.Listener) {
            // A Proxy, not Kotlin `by` delegation: Player.Listener's methods are all Java
            // defaults, which `by` does not forward, so the session saw no events at all.
            val wrapped = java.lang.reflect.Proxy.newProxyInstance(
                Player.Listener::class.java.classLoader,
                arrayOf(Player.Listener::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "onAvailableCommandsChanged" -> listener.onAvailableCommandsChanged(self.availableCommands)
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "CommandsFixingListener($listener)"
                    else -> method.invoke(listener, *(args ?: emptyArray()))
                }
            } as Player.Listener
            wrappedListeners[listener] = wrapped
            super.addListener(wrapped)
        }

        override fun removeListener(listener: Player.Listener) {
            super.removeListener(wrappedListeners.remove(listener) ?: listener)
        }

        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true
        override fun seekToNext() = advance(forward = true)
        override fun seekToNextMediaItem() = advance(forward = true)
        override fun seekToPrevious() = advance(forward = false)
        override fun seekToPreviousMediaItem() = advance(forward = false)
    }

    /** Advance the in-app queue one step in the given direction and start it. */
    private fun advance(forward: Boolean) {
        val queue = currentSongState.queue.value
        if (queue.isEmpty()) return
        val curId = currentSongState.songId.value
        val cur = queue.indexOfFirst { it.id == curId }
            .let { if (it >= 0) it else currentSongState.songIndex.value }
            .coerceIn(0, queue.size - 1)
        val nextIdx = if (forward) {
            if (cur < queue.size - 1) cur + 1 else 0
        } else {
            if (cur > 0) cur - 1 else queue.size - 1
        }
        val song = queue[nextIdx]
        currentSongState.updateSongState(
            song.coverUri, song.title, song.singer, true,
            song.id, nextIdx, currentSongState.album.value
        )
        SongPlayer.playSong(song.url, applicationContext)
    }

    /**
     * A track played to its end (screen on or off): repeat it, play the next queue
     * item, or at the end of the queue continue into Spotify radio. With no radio,
     * stop instead of wrapping around, which replayed the same song on a single.
     */
    private fun onTrackEnded() {
        if (currentSongState.repeat.value) {
            SongPlayer.seekTo(0)
            SongPlayer.play()
            return
        }
        val queue = currentSongState.queue.value
        val cur = queue.indexOfFirst { it.id == currentSongState.songId.value }
        if (cur in 0 until queue.size - 1) {
            advance(forward = true)
            return
        }
        serviceScope.launch {
            val currentId = currentSongState.queue.value
                .firstOrNull { it.id == currentSongState.songId.value }?.spotifyTrackId?.ifBlank { null }
            val seeds = queue.takeLast(5).mapNotNull { it.spotifyTrackId.ifBlank { null } }
                .filter { it != currentId }.distinct() + listOfNotNull(currentId)
            val fresh = withContext(Dispatchers.IO) {
                com.music.spotui.data.recommendation.AutoplayRadio
                    .fetchFresh(repository, seeds, queue, want = 20)
            }
            if (fresh.isEmpty()) {
                currentSongState.updatePlayingState(false)
                return@launch
            }
            currentSongState.updateQueue(currentSongState.queue.value + fresh)
            advance(forward = true)
        }
    }

    // Latest remote Connect state. Kept up to date so a pause/resume that arrives
    // while the stream is still resolving is not lost, and the position stays in step.
    private var connectTrackId = ""
    private var connectPlaying = false
    private var connectPositionMs = 0L
    private var connectPositionAt = 0L
    private var connectSyncJob: kotlinx.coroutines.Job? = null
    private var connectDriftCount = 0
    private var connectSeekAt = 0L
    private var connectDriftFixes = 0

    /** Where the remote Connect device is right now (extrapolated while playing). */
    private fun connectLivePosition(): Long {
        var pos = connectPositionMs
        if (connectPlaying) pos += System.currentTimeMillis() - connectPositionAt
        return pos.coerceAtLeast(0L)
    }

    /**
     * The hidden web player is selected as a Spotify Connect device on another
     * device: whatever was picked there is resolved to Spotify metadata and played
     * through the app's native engine (YouTube/Deezer/FLAC/Audius).
     */
    private suspend fun onConnectRemoteState(
        webTrackId: String,
        playing: Boolean,
        positionMs: Long,
        meta: SpotifyWebPlayer.ConnectTrackMeta?,
    ) {
        if (webTrackId.isBlank()) return
        val newTrack = webTrackId != connectTrackId
        connectTrackId = webTrackId
        connectPlaying = playing
        connectPositionMs = positionMs
        connectPositionAt = System.currentTimeMillis()
        if (newTrack) {
            connectDriftCount = 0
            connectDriftFixes = 0
        }
        val current = currentSongState.queue.value.firstOrNull { it.id == currentSongState.songId.value }
        val currentId = current?.spotifyTrackId?.ifBlank { null }
        if (webTrackId != currentId) {
            // Prefer the metadata read straight from the hidden web player: Spotify's
            // REST API is often rate-limited (429) during busy sessions, and a failed
            // lookup left Connect silent.
            val song = if (meta != null && meta.title.isNotBlank()) {
                SongsModel(
                    id = ("track:$webTrackId").hashCode() and 0x7fffffff,
                    title = meta.title,
                    album = "",
                    singer = meta.artist,
                    coverUri = meta.cover,
                    url = SongPlayer.buildSpotifyPlayQuery(webTrackId, meta.title, meta.artist),
                    spotifyTrackId = webTrackId,
                    durationMs = meta.durationMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                )
            } else {
                withContext(Dispatchers.IO) {
                    runCatching { repository.songForSpotifyId(webTrackId) }.getOrNull()
                }
            } ?: return
            currentSongState.updateQueue(listOf(song))
            currentSongState.updateSongState(
                song.coverUri, song.title, song.singer, playing, song.id, 0, song.album,
            )
            SpotifyWebPlayer.suppressEcho(2500)
            SongPlayer.playSong(song.url, applicationContext, autoPlay = playing)
            startConnectSync(song.id, webTrackId)
        } else if (current != null) {
            startConnectSync(current.id, webTrackId)
        }
    }

    /** Waits for the stream to be ready, then applies the latest remote state. */
    private fun startConnectSync(songId: Int, webTrackId: String) {
        connectSyncJob?.cancel()
        connectSyncJob = serviceScope.launch {
            for (i in 0 until 300) {
                if (connectTrackId != webTrackId || currentSongState.songId.value != songId) return@launch
                if (SongPlayer.isPrepared()) break
                kotlinx.coroutines.delay(120)
            }
            if (connectTrackId != webTrackId || currentSongState.songId.value != songId) return@launch
            applyConnectState()
        }
    }

    /** Apply the newest desired position + play/pause state to the native player. */
    private fun applyConnectState() {
        val target = connectLivePosition()
        val current = SongPlayer.getCurrentPosition()
        if (target >= 1_000L && kotlin.math.abs(current - target) > 1_200L) {
            SpotifyWebPlayer.suppressEcho(1500)
            runCatching { SongPlayer.seekLocal(target) }
        }
        if (connectPlaying) {
            if (!SongPlayer.isPlaying()) {
                SpotifyWebPlayer.suppressEcho(1500)
                SongPlayer.play()
            }
        } else if (SongPlayer.isPlaying()) {
            SpotifyWebPlayer.suppressEcho(1500)
            SongPlayer.pause()
        }
    }

    /** Called every ~500 ms while this phone is the active Connect device. */
    private fun onConnectRemotePosition(webTrackId: String, positionMs: Long) {
        if (webTrackId.isBlank() || webTrackId != connectTrackId) return
        connectPositionMs = positionMs
        connectPositionAt = System.currentTimeMillis()
        if (!connectPlaying || connectSyncJob?.isActive == true) {
            connectDriftCount = 0
            return
        }
        val song = currentSongState.queue.value.firstOrNull { it.id == currentSongState.songId.value }
        if (song?.spotifyTrackId != webTrackId) return
        if (!SongPlayer.isPrepared() || !SongPlayer.isPlaying()) return
        val drift = SongPlayer.getCurrentPosition() - positionMs
        if (kotlin.math.abs(drift) > 3_000L) {
            connectDriftCount++
        } else {
            connectDriftCount = 0
            return
        }
        val now = System.currentTimeMillis()
        if (connectDriftCount >= 3 && now >= connectSeekAt && connectDriftFixes < 6) {
            connectDriftCount = 0
            connectSeekAt = now + 6_000L
            connectDriftFixes++
            SpotifyWebPlayer.suppressEcho(1500)
            SongPlayer.seekLocal(positionMs.coerceAtLeast(0L))
        }
    }

    /** The player moved on to the queued-ahead track by itself: show it as current. */
    private fun onPreloadedTrackStarted(query: String) {
        val queue = currentSongState.queue.value
        val idx = queue.indexOfFirst { it.url == query }
        if (idx < 0) {
            // Removed from the queue after it was queued ahead: play the real next one.
            advance(forward = true)
            return
        }
        val song = queue[idx]
        currentSongState.updateSongState(
            song.coverUri, song.title, song.singer, true, song.id, idx, song.album,
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession

    // ── Android Auto browse tree ──────────────────────────────────────────

    private companion object {
        const val ROOT = "root"
        const val NODE_LIKED = "liked"
        const val NODE_DOWNLOADS = "downloads"
        const val NODE_PLAYLISTS = "playlists"
        const val NODE_ALBUMS = "albums"
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "spotui"), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
            LibraryResult.ofItemList(ImmutableList.copyOf(childrenOf(parentId)), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
            trackById[mediaId]?.let { LibraryResult.ofItem(playable(it), null) }
                ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE),
        )

        // A browsed track was tapped in the car: queue the list it came from and
        // play through our own engine (streams are resolved lazily per track, so
        // we never hand the session a playlist of URIs).
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val requested = mediaItems.getOrNull(startIndex) ?: mediaItems.firstOrNull()
            val song = requested?.let { trackById[it.mediaId] }
            if (song != null) {
                val queue = queueByTrackId[requested.mediaId] ?: listOf(song)
                currentSongState.updateQueue(queue)
                val idx = queue.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
                currentSongState.updateSongState(
                    song.coverUri, song.title, song.singer, true,
                    song.id, idx, song.album,
                )
                SongPlayer.playSong(song.url, applicationContext)
            }
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET),
            )
        }
    }

    private suspend fun childrenOf(parentId: String): List<MediaItem> = when {
        parentId == ROOT -> listOf(
            folder(NODE_LIKED, "Liked Songs"),
            folder(NODE_DOWNLOADS, "Downloads"),
            folder(NODE_PLAYLISTS, "Playlists"),
            folder(NODE_ALBUMS, "Albums"),
        )
        parentId == NODE_LIKED ->
            registerTracks(NODE_LIKED, lastSuccess(repository.provideLikedSongs()).orEmpty())
        parentId == NODE_DOWNLOADS ->
            registerTracks(
                NODE_DOWNLOADS,
                com.music.spotui.data.preferences.getDownloadedSongs(applicationContext),
            )
        parentId == NODE_PLAYLISTS ->
            libraryEntries().filter {
                it.isPlaylist && it.spotifyId != Api.LIKED_SONGS_ID && it.spotifyId != Api.DOWNLOADS_ID
            }.map { folder("playlist/${it.spotifyId}", it.name, it.coverUri) }
        parentId == NODE_ALBUMS ->
            libraryEntries().filter { !it.isPlaylist }.map {
                folder(
                    "album/${android.net.Uri.encode(it.name)}/${android.net.Uri.encode(it.artists)}",
                    it.name,
                    it.coverUri,
                )
            }
        parentId.startsWith("playlist/") -> {
            val songs = lastSuccess(repository.providePlaylistSongs(parentId.removePrefix("playlist/")))
            registerTracks(parentId, songs.orEmpty())
        }
        parentId.startsWith("album/") -> {
            val parts = parentId.removePrefix("album/").split('/')
            val name = android.net.Uri.decode(parts.getOrElse(0) { "" })
            val artist = android.net.Uri.decode(parts.getOrElse(1) { "" })
            registerTracks(parentId, lastSuccess(repository.provideAlbumSongs(name, artist)).orEmpty())
        }
        else -> emptyList()
    }

    private suspend fun libraryEntries() =
        lastSuccess(repository.provideLibrary()).orEmpty()

    /** Runs a paged/cached response flow to completion and keeps the final data. */
    private suspend fun <T> lastSuccess(flow: Flow<Response<T>>): T? =
        runCatching { flow.toList() }.getOrNull()
            ?.filterIsInstance<Response.Success<T>>()
            ?.lastOrNull()?.data

    private fun registerTracks(parentId: String, songs: List<SongsModel>): List<MediaItem> {
        songs.forEach { song ->
            trackById["song/${song.id}"] = song
            queueByTrackId["song/${song.id}"] = songs
        }
        return songs.map { playable(it) }
    }

    private fun folder(id: String, title: String, coverUri: String = ""): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .apply { if (coverUri.isNotBlank()) setArtworkUri(android.net.Uri.parse(coverUri)) }
                    .build(),
            )
            .build()

    private fun playable(song: SongsModel): MediaItem =
        MediaItem.Builder()
            .setMediaId("song/${song.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.singer)
                    .setAlbumTitle(song.album)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .apply { if (song.coverUri.isNotBlank()) setArtworkUri(android.net.Uri.parse(song.coverUri)) }
                    .build(),
            )
            .build()

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val f = SettableFuture.create<T>()
        serviceScope.launch {
            try {
                f.set(block())
            } catch (e: Exception) {
                f.setException(e)
            }
        }
        return f
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Stop playback + tear the service down when the app is swiped away.
        SongPlayer.pause()
        stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        SongPlayer.onPlayerSwapped = null
        SongPlayer.onStreamFailed = null
        SongPlayer.onTrackEnded = null
        SongPlayer.onPreloadedTrackStarted = null
        SpotifyWebPlayer.onStateChanged = null
        SpotifyWebPlayer.onConnectState = null
        SpotifyWebPlayer.onConnectPosition = null
        SpotifyWebPlayer.onConnectInactive = null
        connectSyncJob?.cancel()
        connectSyncJob = null
        webPlayer?.release()
        webPlayer = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
