package com.music.spotui.di

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * Experimental "real Spotify" playback: rather than resolve a track from
 * YouTube/FLAC, we host Spotify's OWN web player in a hidden 1×1 WebView and let
 * it stream + play the track itself (its DRM/decoding, not ours — no bypass).
 * Our native UI becomes a remote control that drives the web player's on-page
 * buttons (data-testid controls) and reads its now-playing state.
 *
 * Requirements / limits:
 *  - The WebView reuses the login cookie jar (sp_dc etc.), so the user must have
 *    logged in via SpotifyLoginScreen first.
 *  - Free tier works (desktop web allows on-demand) but injects ads; Premium is
 *    ad-free. Playback is real-time only: no seek-ahead / download / crossfade.
 *  - Whether audio actually plays depends on Widevine being provisioned in the
 *    system WebView; if it isn't, the page loads but stays silent.
 */
object SpotifyWebPlayer {
    private const val TAG = "SpotifyWebPlayer"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    @Volatile private var webView: WebView? = null
    @Volatile var pageReady = false
        private set

    // Android's System WebView ships WITHOUT the Widevine CDM (only full Chrome
    // has it), so Spotify's DRM web player can't decrypt audio here — it shows
    // "playing" but stays silent. We probe for Widevine on load; when it's absent
    // (all current Android WebViews) callers must NOT route playback here.
    @Volatile var canPlay = false
        private set

    // Live playback position/duration (ms) scraped from the web player's own
    // progress bar, so the app's UI (which reads these) shows real time instead
    // of the idle ExoPlayer's 0:00. Updated by a 500ms poll while attached.
    @Volatile var positionMs = 0L
        private set
    @Volatile var durationMs = 0L
        private set
    @Volatile var isPlaying = false
        private set

    // True once the web player has registered a device and we've captured its
    // auth/client tokens — then we switch tracks via Spotify's own command API
    // (playFromUri) instead of reloading the page for each one.
    @Volatile private var commandReady = false

    // True once the first play navigated+clicked, activating the web player's
    // Connect device — a prerequisite for the command API to actually start audio.
    @Volatile private var activated = false

    // ── Spotify Connect bridge ──
    // The hidden web player's Connect device lets the user pick this phone as the
    // playback device in Spotify on other devices (PC, TV…). Audio is NEVER taken
    // from the WebView: its sound is muted, and whatever track Spotify tells it to
    // play is mirrored into our native engine (YouTube/Deezer/FLAC/Audius) — so no
    // ads, no DRM trouble. Enabled from Settings (default on).
    @Volatile var connectBridgeEnabled = false
    /** Track info read from the web player's now-playing bar, so playback can start
     *  without a Spotify REST lookup (which is rate limited on busy sessions). */
    data class ConnectTrackMeta(
        val title: String,
        val artist: String,
        val cover: String,
        val durationMs: Long,
    )
    /** Called (main thread) when this phone (the web player device) is the active Connect device. */
    @Volatile var onConnectState: ((trackId: String, playing: Boolean, positionMs: Long, meta: ConnectTrackMeta?) -> Unit)? = null
    /** Called (main thread) on every poll while this phone is the active Connect device,
     *  so native playback can stay in step with the remote position. */
    @Volatile var onConnectPosition: ((trackId: String, positionMs: Long) -> Unit)? = null
    /** Called when another device takes the active Connect session away from this phone. */
    @Volatile var onConnectInactive: (() -> Unit)? = null
    @Volatile private var lastConnectTrack = ""
    @Volatile private var lastConnectPlaying = false
    @Volatile private var lastMirroredTrack = ""
    @Volatile private var lastMirroredPlaying = false
    @Volatile private var wasConnectActive = false
    // After we drive play/pause in the web player, its UI/Connect state can lag a
    // moment before reporting the change; ignore that echo.
    @Volatile private var remoteSuppressUntil = 0L

    /** Ignore remote state briefly after we applied a remote change ourselves. */
    fun suppressEcho(ms: Long = 2_000L) {
        remoteSuppressUntil = System.currentTimeMillis() + ms
    }

    /**
     * Native playback changed. Only sync play/pause when the track is already the
     * one playing on the Active Connect device (the WebView). We never push a
     * phone-local track into the Connect session: that hijacked the user's PC
     * playback and caused the web player to report a different song.
     */
    fun mirrorNative(trackId: String, playing: Boolean) {
        if (!connectBridgeEnabled) return
        if (webView == null || !pageReady) return
        lastMirroredTrack = trackId
        lastMirroredPlaying = playing
        if (!wasConnectActive || lastConnectTrack != trackId) return
        if (lastConnectPlaying == playing) return
        lastConnectPlaying = playing
        remoteSuppressUntil = System.currentTimeMillis() + 1_500L
        if (playing) resume() else pause()
    }

    /** Invoked (on the main thread) after each progress poll so the media
     *  notification's SimpleBasePlayer can refresh its state. */
    @Volatile var onStateChanged: (() -> Unit)? = null

    private val pollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            val wv = webView
            if (wv != null) {
                wv.evaluateJavascript(progressJs(connectBridgeEnabled)) { r ->
                    // evaluateJavascript wraps a returned string in a JSON string literal;
                    // unwrap it, then parse the JSON payload our script returns.
                    val raw = runCatching {
                        org.json.JSONTokener(r ?: "").nextValue() as? String
                    }.getOrNull() ?: r?.trim('"') ?: ""
                    val j = runCatching { org.json.JSONObject(raw) }.getOrNull()
                    if (j != null) {
                        val posSec = j.optDouble("pos", -1.0)
                        val durSec = j.optDouble("dur", -1.0)
                        if (posSec >= 0) positionMs = (posSec * 1000).toLong()
                        if (durSec >= 0) durationMs = (durSec * 1000).toLong()
                        val playingNow = j.optBoolean("playing", false)
                        isPlaying = playingNow
                        onStateChanged?.invoke()
                        val trackId = j.optString("trackId", "").takeIf { it.length == 22 } ?: ""
                        val activeNow = j.optBoolean("active", false)
                        if (connectBridgeEnabled) {
                            if (activeNow && trackId.isNotBlank()) {
                                wasConnectActive = true
                                val changed = trackId != lastConnectTrack || playingNow != lastConnectPlaying
                                if (changed) {
                                    val suppressed = System.currentTimeMillis() < remoteSuppressUntil
                                    lastConnectTrack = trackId
                                    lastConnectPlaying = playingNow
                                    if (!suppressed) {
                                        val meta = ConnectTrackMeta(
                                            title = j.optString("title", "").take(128),
                                            artist = j.optString("artist", "").take(128),
                                            cover = j.optString("cover", ""),
                                            durationMs = (durSec * 1000).toLong().coerceAtLeast(0L),
                                        )
                                        Log.d(TAG, "connect remote: track=$trackId playing=$playingNow pos=${positionMs}ms title=${meta.title}")
                                        onConnectState?.invoke(trackId, playingNow, positionMs, meta)
                                    }
                                } else if (System.currentTimeMillis() >= remoteSuppressUntil) {
                                    onConnectPosition?.invoke(trackId, positionMs)
                                }
                            } else if (wasConnectActive) {
                                wasConnectActive = false
                                lastConnectTrack = ""
                                lastConnectPlaying = false
                                Log.d(TAG, "connect inactive: another device took over")
                                onConnectInactive?.invoke()
                            }
                        } else {
                            wasConnectActive = false
                        }
                    }
                }
            }
            pollHandler.postDelayed(this, 500)
        }
    }

    /** Attach the hidden WebView to the activity window (media won't play detached). */
    @SuppressLint("SetJavaScriptEnabled")
    fun attach(activity: Activity) {
        if (webView != null) return
        try {
            // Lets `chrome://inspect` attach to the hidden player for diagnosis.
            WebView.setWebContentsDebuggingEnabled(true)
            val wv = WebView(activity)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString = DESKTOP_UA
                @Suppress("DEPRECATION")
                setSupportMultipleWindows(false)
            }
            // Bridge so the page can report the async Widevine probe result back —
            // evaluateJavascript can't await a Promise, so we call in via JS instead.
            wv.addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun onWidevine(ok: Boolean) {
                    canPlay = ok
                    Log.d(TAG, "widevine canPlay=$ok (via bridge)")
                }
                @android.webkit.JavascriptInterface
                fun onCommandReady() {
                    // The web player registered a device + we captured its tokens, so
                    // we can now switch tracks via the connect-state command API
                    // (no page reload → no "Oops, something went wrong").
                    if (!commandReady) { commandReady = true; Log.d(TAG, "command API ready") }
                }
            }, "SpotuiBridge")

            val cookies = CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
            // The login flow stores sp_dc in app prefs, NOT in this WebView's cookie
            // jar — so without this the web player loads logged-OUT and can't stream.
            // Seed the auth cookie for the Spotify domain before we load the page.
            val spDc = com.music.spotui.data.api.SpotifySession.spDc(activity)
            if (spDc.isNotBlank()) {
                val attrs = "Domain=.spotify.com; Path=/; Secure"
                cookies.setCookie("https://open.spotify.com", "sp_dc=$spDc; $attrs")
                cookies.setCookie("https://spotify.com", "sp_dc=$spDc; $attrs")
                cookies.flush()
                Log.d(TAG, "seeded sp_dc cookie into WebView jar")
            } else {
                Log.w(TAG, "no sp_dc — web player will be logged out (log in first)")
            }
            val appContext = activity.applicationContext
            wv.webViewClient = object : WebViewClient() {
                // Ad-free ("unlocked") playback, SpotiFuck-style: drop analytics and
                // swap audio-ad streams for silence at the network layer, so the free
                // web player never plays or counts an ad.
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                ): android.webkit.WebResourceResponse? {
                    if (request == null) return null
                    return interceptForAds(appContext, request) ?: super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    // Inject as EARLY as possible: the off-screen WebView reports the
                    // page as hidden, and Spotify's Web Playback SDK refuses to
                    // register a device / start audio on a hidden page. Spoof the Page
                    // Visibility API to always report visible+focused.
                    view?.evaluateJavascript(VISIBILITY_SPOOF_JS, null)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = url?.contains("open.spotify.com") == true
                    Log.d(TAG, "onPageFinished ready=$pageReady url=$url")
                    view?.evaluateJavascript(VISIBILITY_SPOOF_JS, null)
                    // Command-API bootstrap: capture the player's device id + tokens
                    // so we can transfer playback to THIS device and switch tracks
                    // without reloading.
                    view?.evaluateJavascript(BOOTSTRAP_JS, null)
                    // Report whether the page thinks it's logged in (auth cookie present).
                    view?.evaluateJavascript(
                        "(function(){return document.cookie.indexOf('sp_dc')>-1 ? 'has-sp_dc' : 'no-sp_dc';})();"
                    ) { Log.d(TAG, "login-check: $it") }
                    // Probe Widevine and report the async result via the bridge.
                    // Works because onPermissionRequest (below) auto-grants the
                    // PROTECTED_MEDIA_ID permission the CDM needs.
                    view?.evaluateJavascript(
                        """
                        (function(){
                          navigator.requestMediaKeySystemAccess('com.widevine.alpha',
                            [{initDataTypes:['cenc'],audioCapabilities:[{contentType:'audio/mp4;codecs="mp4a.40.2"'}]}])
                            .then(function(){ SpotuiBridge.onWidevine(true); })
                            .catch(function(){ SpotuiBridge.onWidevine(false); });
                        })();
                        """.trimIndent(),
                        null,
                    )
                }
            }
            wv.webChromeClient = object : android.webkit.WebChromeClient() {
                // THE fix: Spotify's player needs the PROTECTED_MEDIA_ID (Widevine)
                // permission to decrypt audio. WebView asks the app to grant it; if
                // we don't, EME fails and playback is silent. Grant DRM, deny the rest.
                override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                    val drm = android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    if (request.resources.contains(drm)) {
                        Log.d(TAG, "granting PROTECTED_MEDIA_ID (Widevine)")
                        request.grant(arrayOf(drm))
                    } else {
                        request.deny()
                    }
                }
                override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                    Log.d(TAG, "console: ${m.message()} @${m.sourceId()}:${m.lineNumber()}")
                    return true
                }
            }
            // Give it a real full-screen viewport so Spotify's responsive web player
            // renders its full DOM incl. the Play button — a tiny/0-size view
            // collapses the layout (innerWidth=0) and the controls never get
            // created, and the track page won't even navigate. MATCH_PARENT gives a
            // genuine size; translate it off-screen so it's invisible but attached
            // (attachment is required for audio to play).
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            activity.addContentView(wv, params)
            wv.post { wv.translationX = wv.width.toFloat() + 2000f }
            wv.loadUrl("https://open.spotify.com/")
            webView = wv
            pollHandler.postDelayed(pollRunnable, 1000)
            Log.d(TAG, "WebView attached")
        } catch (e: Exception) {
            Log.e(TAG, "attach failed", e)
        }
    }

    /**
     * Re-load the player with the now-current login. The hidden player WebView is
     * created at app startup — on a fresh install that's BEFORE the user logs in,
     * so it's stuck with a logged-out session (→ "Oops"). Call this the moment
     * login succeeds so the player picks up the new sp_dc session.
     */
    fun refreshLogin(context: Context) {
        val wv = webView ?: return
        val spDc = com.music.spotui.data.api.SpotifySession.spDc(context)
        if (spDc.isBlank()) return
        CookieManager.getInstance().apply {
            val attrs = "Domain=.spotify.com; Path=/; Secure"
            setCookie("https://open.spotify.com", "sp_dc=$spDc; $attrs")
            setCookie("https://spotify.com", "sp_dc=$spDc; $attrs")
            flush()
        }
        commandReady = false
        activated = false
        lastConnectTrack = ""
        lastConnectPlaying = false
        lastMirroredTrack = ""
        lastMirroredPlaying = false
        wasConnectActive = false
        wv.post { wv.loadUrl("https://open.spotify.com/") }
        Log.d(TAG, "refreshLogin: reloaded player with logged-in session")
    }

    fun play(trackId: String) = playUri("spotify:track:$trackId", "track/$trackId")

    /** Play a podcast episode (same engine as tracks). */
    fun playEpisode(episodeId: String) = playUri("spotify:episode:$episodeId", "episode/$episodeId")

    /**
     * Play a Spotify uri. Once the web player is initialized (commandReady), switch
     * tracks via the connect-state command API — NO page reload, which is what
     * caused the frequent "Oops, something went wrong". Before it's ready, do the
     * one-time navigation (which also boots the player + captures its tokens).
     */
    private fun playUri(uri: String, path: String) {
        val wv = webView ?: run { Log.w(TAG, "play() before attach"); return }
        Log.d(TAG, "playUri($uri) activated=$activated commandReady=$commandReady")
        wv.post {
            if (activated && commandReady) {
                sendCommand(uri, path)
            } else {
                navigateAndPlay(wv, path)
                activated = true
            }
        }
    }

    private fun sendCommand(uri: String, path: String? = null) {
        val wv = webView ?: return
        wv.evaluateJavascript("(window.__spotuiPlay ? window.__spotuiPlay('$uri') : 'no-fn');") { r ->
            Log.d(TAG, "command play -> $r")
            val res = r?.trim('"')
            if ((res == "no-fn" || res == "no-device") && path != null) {
                wv.post { navigateAndPlay(wv, path) }
            }
        }
    }

    /** Last-resort cold start: navigate once to boot the player, then click play. */
    private fun navigateAndPlay(wv: WebView, path: String) {
        wv.evaluateJavascript("window.location.assign('https://open.spotify.com/$path');", null)
        for (delay in longArrayOf(2000, 3000, 4000, 5000, 6500, 8000, 10000, 12000)) {
            wv.postDelayed({
                wv.evaluateJavascript(clickPlayJs()) { r ->
                    if (r != null && r.contains("clicked")) Log.d(TAG, "play click: $r")
                }
            }, delay)
        }
    }

    fun resume() = eval(clickPlayJs())
    fun pause() = eval(pauseJs())
    fun next() = eval(clickJs("control-button-skip-forward"))
    fun previous() = eval(clickJs("control-button-skip-back"))

    /** Seek the web player to an absolute position (ms) by driving its progress bar. */
    fun seekTo(positionMs: Long) {
        val wv = webView ?: return
        val dur = durationMs
        if (dur <= 0) return
        val frac = (positionMs.toDouble() / dur).coerceIn(0.0, 1.0)
        wv.post { wv.evaluateJavascript(seekJs(frac)) { r -> Log.d(TAG, "seek ${"%.3f".format(frac)} -> $r") } }
        // Optimistic UI update; the 500ms poll will correct it from the real bar.
        this.positionMs = positionMs.coerceIn(0, dur)
    }

    /** Remove the hidden player so it cannot cover an interactive login WebView. */
    fun detach() {
        pollHandler.removeCallbacks(pollRunnable)
        webView?.let { wv ->
            wv.post {
                runCatching {
                    wv.stopLoading()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
            }
        }
        webView = null
        pageReady = false
        canPlay = false
        commandReady = false
        activated = false
        lastConnectTrack = ""
        lastConnectPlaying = false
        lastMirroredTrack = ""
        lastMirroredPlaying = false
        wasConnectActive = false
    }

    fun release() = detach()

    private fun eval(js: String) {
        val wv = webView ?: return
        wv.post { wv.evaluateJavascript(js, null) }
    }

    // Force the page to always look visible + focused. The hidden off-screen
    // WebView otherwise reports document.hidden=true, and Spotify's Web Playback
    // SDK won't register its Connect device or start audio on a hidden page (this
    // is why Spotify Connect stopped showing "Web Player" and playback went silent).
    private val VISIBILITY_SPOOF_JS = """
        (function(){
          try {
            // The WebView is only a Connect remote control: never let its audio be
            // audible (it would double-play or play a free-tier ad). Mute every
            // media element as soon as it starts, whatever sets the volume.
            if (!window.__spotuiMuted) {
              window.__spotuiMuted = true;
              try {
                var op = HTMLMediaElement.prototype.play;
                HTMLMediaElement.prototype.play = function(){
                  try { this.muted = true; } catch(e){}
                  return op.apply(this, arguments);
                };
              } catch(e){}
            }
            var vis = function(){ return 'visible'; };
            var no  = function(){ return false; };
            Object.defineProperty(document,'visibilityState',{configurable:true,get:vis});
            Object.defineProperty(document,'hidden',{configurable:true,get:no});
            Object.defineProperty(document,'webkitVisibilityState',{configurable:true,get:vis});
            Object.defineProperty(document,'webkitHidden',{configurable:true,get:no});
            document.hasFocus = function(){ return true; };
            // Swallow visibilitychange/blur so the SDK never sees us go background.
            ['visibilitychange','webkitvisibilitychange','blur','pagehide'].forEach(function(t){
              window.addEventListener(t, function(e){ e.stopImmediatePropagation(); }, true);
              document.addEventListener(t, function(e){ e.stopImmediatePropagation(); }, true);
            });
          } catch(e){}
        })();
    """.trimIndent()

    // Injected once per page load. Hooks fetch to capture the web player's device
    // id + auth/client tokens (from its own requests), then exposes
    // __spotuiPlay(uri) which plays any track/episode via Spotify's connect-state
    // command API — no page reload. license:'tft' matches SpotiFuck. Also reloads
    // on a connect-state 404 (player lock) to self-heal.
    private val BOOTSTRAP_JS = """
        (function(){
          if (window.__spotuiReady) return;
          window.__spotuiReady = true;
          window.__featVer = 'web-player_' + Date.now();
          var oriFetch = window.fetch.bind(window);
          window.__oriFetch = oriFetch;
          function handleCluster(c){
            try {
              if (c && c.active_device_id) { window.__cluster = c; window.__clusterTs = Date.now(); }
            } catch(e){}
          }
          window.__spotuiRefreshCluster = function(){
            try {
              if (!window.__auth) return;
              var now = Date.now();
              if (now - (window.__clusterFetchAt || 0) < 2000) return;
              window.__clusterFetchAt = now;
              var base = window.__spBase || 'https://gew1-spclient.spotify.com';
              oriFetch(base + '/connect-state/v1/cluster', {
                headers: { 'Authorization': window.__auth, 'Client-Token': window.__cliToken || '' }
              }).then(function(r){ return r.json(); }).then(handleCluster).catch(function(){});
            } catch(e){}
          };
          // PURELY OBSERVATIONAL: read the player's own requests to capture its
          // device id, tokens, region-correct spclient origin and Connect state.
          // Never alters a request and never reloads.
          window.fetch = function(){
            var us = '';
            var opts = arguments[1] || {};
            try {
              var url = arguments[0];
              us = (typeof url === 'string') ? url : (url && url.url) || '';
              var hs = opts.headers || {};
              function hv(n){ try { return hs.get ? hs.get(n) : (hs[n] || hs[n.toLowerCase()]); } catch(e){ return null; } }
              var m = us.match(/https?:\/\/([a-z0-9-]*spclient[a-z0-9.\-]*)/i);
              if (m) window.__spBase = 'https://' + m[1];
              if (us.indexOf('/track-playback/v1/devices') > -1 && opts.body) {
                try { var b = JSON.parse(opts.body); if (b && b.device && b.device.device_id) window.__devId = b.device.device_id; } catch(e){}
              }
              var ct = hv('Client-Token'); if (ct) window.__cliToken = ct;
              var au = hv('Authorization'); if (au && au.indexOf('Bearer') === 0) window.__auth = au;
              if (window.__devId && window.__auth && !window.__reported) {
                window.__reported = true;
                try { SpotuiBridge.onCommandReady(); } catch(e){}
              }
            } catch(e){}
            var ret = oriFetch.apply(this, arguments);
            try {
              if (us.indexOf('/connect-state/v1/cluster') > -1) {
                ret.then(function(resp){
                  try { resp.clone().json().then(handleCluster).catch(function(){}); } catch(e){}
                });
              } else if (us.indexOf('/connect-state/v1/devices/') > -1 && ((opts.method || 'GET').toUpperCase() === 'PUT')) {
                ret.then(function(resp){
                  try {
                    resp.clone().text().then(function(txt){
                      try {
                        var json = txt;
                        if (txt && txt.charAt(0) !== '{') {
                          var bin = atob(txt);
                          var bytes = new Uint8Array(bin.length);
                          for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                          json = new TextDecoder('utf-8').decode(bytes);
                        }
                        handleCluster(JSON.parse(json));
                      } catch(e){}
                    }).catch(function(){});
                  } catch(e){}
                });
              }
            } catch(e){}
            return ret;
          };
          // Only ever called AFTER the token+device are captured (native waits for
          // onCommandReady), so we never poke a half-initialised player.
          window.__spotuiPlay = function(uri){
            if (!window.__devId || !window.__auth) return 'no-device';
            var base = window.__spBase || 'https://gew4-spclient.spotify.com';
            var type = (uri.match(/^spotify:([^:]+)/) || [])[1] || 'track';
            window.__oriFetch(base + '/connect-state/v1/player/command/from/' + window.__devId + '/to/' + window.__devId, {
              method: 'POST',
              headers: { 'Authorization': window.__auth, 'Client-Token': window.__cliToken || '', 'Content-Type': 'application/json' },
              body: JSON.stringify({ command: { context: { uri: uri, url: 'context://' + uri, metadata: {} }, play_origin: { feature_identifier: type, feature_version: window.__featVer, referrer_identifier: 'search' }, options: { license: 'tft', skip_to: {}, player_options_override: {} }, endpoint: 'play' } })
            }).catch(function(){});
            return 'sent';
          };
        })();
    """.trimIndent()

    // Start playback of the currently-open page. Prefer the big context Play
    // button (track/album/playlist page), then the now-playing transport, then
    // any button whose label starts with "Play". Never re-click when already
    // playing (label would say "Pause"). Returns 'clicked …' or 'no-play-button'.
    private fun clickPlayJs() =
        """
        (function(){
          // Already playing? The transport button reads "Pause" — do nothing, so the
          // poll loop stops re-clicking (which could toggle or hit another track).
          var pp=document.querySelector('[data-testid="control-button-playpause"]');
          if (pp && (pp.getAttribute('aria-label')||'').toLowerCase().indexOf('pause')>-1)
            return 'already-playing';
          // Click the main context Play button (the big one on the track page).
          var b=document.querySelector('[data-testid="play-button"]');
          if (b && (b.getAttribute('aria-label')||'').toLowerCase().indexOf('pause')===-1){
            b.click(); return 'clicked';
          }
          return 'no-play-button';
        })();
        """.trimIndent()

    private fun pauseJs() =
        """
        (function(){
          var b = document.querySelector('[data-testid="control-button-playpause"]');
          if (b){ var lbl=(b.getAttribute('aria-label')||'').toLowerCase();
                  if (lbl.indexOf('pause')!==-1){ b.click(); return 'paused'; } }
          return 'not-playing';
        })();
        """.trimIndent()

    private fun clickJs(testId: String) =
        """
        (function(){ var b=document.querySelector('[data-testid="$testId"]');
          if(b){b.click();return 'clicked';} return 'missing'; })();
        """.trimIndent()

    // Seek to a fraction [0..1] of the track. The desktop web player's progress bar
    // is a React-controlled <input type=range>; set its value via the native setter
    // (so React's onChange fires) then dispatch input/change. Falls back to
    // simulating a click at the fraction's x on the bar element.
    private fun seekJs(frac: Double) =
        """
        (function(){
          var f=$frac;
          var input=document.querySelector('[data-testid="playback-progressbar"] input[type="range"]')
                 || document.querySelector('[data-testid="progress-bar"] input[type="range"]')
                 || document.querySelector('div[data-testid="playback-progressbar"] input');
          if(input){
            var max=parseFloat(input.max)||1, val=f*max;
            var setter=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
            setter.call(input, String(val));
            input.dispatchEvent(new Event('input',{bubbles:true}));
            input.dispatchEvent(new Event('change',{bubbles:true}));
            return 'input '+val.toFixed(1)+'/'+max;
          }
          var bar=document.querySelector('[data-testid="playback-progressbar"]')
               || document.querySelector('[data-testid="progress-bar"]');
          if(!bar) return 'no-bar';
          var r=bar.getBoundingClientRect();
          var x=r.left+Math.max(0,Math.min(1,f))*r.width, y=r.top+r.height/2;
          ['pointerdown','pointerup','click'].forEach(function(t){
            bar.dispatchEvent(new MouseEvent(t,{bubbles:true,cancelable:true,clientX:x,clientY:y}));
          });
          return 'clicked-bar';
        })();
        """.trimIndent()

    // ── Ad blocking (SpotiFuck strategy) ────────────────────────────────
    // Analytics/telemetry hosts → answered with an empty 200 so nothing tracks.
    private val analyticsHosts = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "fastly-insights.com",
        "sentry.io",
    )
    // Audio-ad sources → answered with a bundled silent.mp3. Only UNAMBIGUOUS ad
    // hosts here: the shared scdn.co/audio/ + spotifycdn.com/audio/ were REMOVED
    // because real track audio streams from them too — probing every segment there
    // (to check content-type) throttled playback (stutter/restart/lag). These
    // remaining hosts are ad-only, so a cheap URL match is safe.
    private val audioAdPatterns = listOf(
        "scdn.co/mp3-ad/",
        "amillionads.com",
        "2mdn.net",
        "adxcel.com",
        "adstudio-assets.scdn.co",
    )

    private fun interceptForAds(
        context: Context,
        request: android.webkit.WebResourceRequest,
    ): android.webkit.WebResourceResponse? {
        val url = request.url.toString()
        val lower = url.lowercase()

        // Analytics/telemetry: answer with an empty 200 — no network needed.
        if (analyticsHosts.any { it in lower }) {
            return android.webkit.WebResourceResponse(
                "text/plain", "utf-8", 200, "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                java.io.ByteArrayInputStream(ByteArray(0)),
            )
        }

        // Never touch streaming media segments (they carry a Range header) — those
        // are the real audio/video being fetched in chunks; intercepting them is
        // what caused the stutter. Ad-only hosts get a silent.mp3.
        val isRange = request.requestHeaders.keys.any { it.equals("Range", ignoreCase = true) }
        if (!isRange && audioAdPatterns.any { it in lower }) {
            Log.d(TAG, "adblock: silenced audio ad $url")
            return runCatching {
                android.webkit.WebResourceResponse(
                    "audio/mpeg", null, context.assets.open("silent.mp3"),
                )
            }.getOrNull()
        }
        return null
    }

    // Read the now-playing bar's position/duration/play state + current track id.
    // Also keeps every media element muted (Connect bridge: no Spotify audio/ads).
    // Returns "posSec|durSec|playing|trackId|active" (fields -1 / 0 / '' when unknown).
    private fun progressJs(bridge: Boolean) =
        """
        (function(){
          try {
            var ms=document.querySelectorAll('audio,video');
            for(var i=0;i<ms.length;i++){ try { ms[i].muted=true; ms[i].volume=0; } catch(e2){} }
          } catch(e){}
          function t2s(t){ if(!t) return -1; var p=t.trim().split(':');
            if(!p.length) return -1; var s=0;
            for(var i=0;i<p.length;i++){ var n=parseInt(p[i],10); if(isNaN(n)) return -1; s=s*60+n; }
            return s; }
          var bridge = ${bridge};
          var active = '0', ctrack = '', cplaying = false, cpos = -1, cdur = -1, cfresh = false;
          try {
            if (bridge && window.__spotuiRefreshCluster) window.__spotuiRefreshCluster();
            var c = bridge ? window.__cluster : null;
            if (c && window.__devId && c.active_device_id === window.__devId) {
              active = '1';
              cfresh = (Date.now() - (window.__clusterTs || 0)) < 8000;
              var ps = c.player_state || {};
              var uri = (ps.track && ps.track.uri) || '';
              var mm = uri.match(/^spotify:track:([A-Za-z0-9]{22})$/);
              if (mm) ctrack = mm[1];
              cplaying = !!ps.is_playing;
              if (ps.position_as_of_timestamp != null) {
                var p = parseFloat(ps.position_as_of_timestamp);
                if (!isNaN(p)) {
                  var ts = parseFloat(ps.timestamp || 0);
                  if (cplaying && ts > 0) { var el = Date.now() - ts; if (el > 0 && el < 3600000) p += el; }
                  cpos = p / 1000;
                }
              }
              if (ps.duration != null) {
                var du = parseFloat(ps.duration);
                if (!isNaN(du)) cdur = du / 1000;
              }
            }
          } catch(e){}
          var scanLeft = 4000;
          function scanTrack(o, d) {
            if (!o || d > 4 || scanLeft <= 0) return '';
            scanLeft--;
            if (typeof o === 'string') {
              var m = o.match(/spotify:track:([A-Za-z0-9]{22})/);
              return m ? m[1] : '';
            }
            if (typeof o !== 'object') return '';
            var i, r;
            if (Array.isArray(o)) {
              for (i = 0; i < o.length && i < 20; i++) { r = scanTrack(o[i], d + 1); if (r) return r; }
              return '';
            }
            for (var k in o) {
              if (k === 'return' || k === 'child' || k === 'sibling' || k === 'stateNode' || k === 'alternate' || k === '_owner' || k === 'ref') continue;
              try {
                var v = o[k];
                if (typeof v === 'string') {
                  if (v.indexOf('spotify:track:') === 0) return v.slice(14, 36);
                } else if (v && typeof v === 'object') {
                  r = scanTrack(v, d + 1);
                  if (r) return r;
                }
              } catch(e) {}
            }
            return '';
          }
          function fiberTrack() {
            try {
              scanLeft = 4000;
              var roots = [document.querySelector('[data-testid="now-playing-widget-v2"]'),
                           document.querySelector('[data-testid="now-playing-widget"]'),
                           document.querySelector('[data-testid="now-playing-bar"]')];
              for (var ri = 0; ri < roots.length; ri++) {
                var el = roots[ri];
                if (!el) continue;
                var fk = null;
                for (var kk in el) { if (kk.indexOf('__reactFiber') === 0) { fk = kk; break; } }
                if (!fk) continue;
                var f = el[fk], depth = 0;
                while (f && depth < 45) {
                  var r = scanTrack(f.memoizedProps, 0);
                  if (r) return r;
                  r = scanTrack(f.memoizedState, 0);
                  if (r) return r;
                  f = f.return;
                  depth++;
                }
              }
            } catch(e) {}
            return '';
          }
          function tid() {
            try {
              var root = document.querySelector('[data-testid="now-playing-widget-v2"]')
                      || document.querySelector('[data-testid="now-playing-widget"]');
              if (root) {
                var as = root.querySelectorAll('a[href*="/track/"]');
                for (var i = 0; i < as.length; i++) {
                  var m = (as[i].getAttribute('href') || '').match(/\/track\/([A-Za-z0-9]{22})/);
                  if (m) return m[1];
                }
              }
            } catch(e) {}
            var fr = fiberTrack();
            if (fr) return fr;
            try {
              var as2 = document.querySelectorAll('a[data-testid="context-item-link"],a[data-testid="nowplaying-track-link"]');
              for (var j = 0; j < as2.length; j++) {
                var m2 = (as2[j].getAttribute('href') || '').match(/\/track\/([A-Za-z0-9]{22})/);
                if (m2) return m2[1];
              }
            } catch(e) {}
            return '';
          }
          function metaObj() {
            var out = { title: '', artist: '', cover: '' };
            var root = document.querySelector('[data-testid="now-playing-widget-v2"]')
                    || document.querySelector('[data-testid="now-playing-widget"]');
            if (!root) return out;
            try {
              var as = root.querySelectorAll('a[href*="/album/"],a[href*="/track/"]');
              for (var i = 0; i < as.length; i++) {
                var t = (as[i].innerText || as[i].textContent || '').trim();
                if (t) { out.title = t.split('\n')[0].trim(); break; }
              }
              var arts = root.querySelectorAll('a[href*="/artist/"]');
              var names = [];
              for (var j = 0; j < arts.length; j++) {
                var n = (arts[j].innerText || arts[j].textContent || '').trim();
                if (n && names.indexOf(n) < 0) names.push(n);
              }
              out.artist = names.join(', ');
              var img = root.querySelector('img');
              if (img) out.cover = img.getAttribute('src') || img.src || '';
            } catch(e){}
            if (!out.title) {
              var al = root.getAttribute('aria-label') || '';
              var mm2 = al.match(/^Now playing: (.*) by (.*)$/);
              if (mm2) { out.title = mm2[1]; if (!out.artist) out.artist = mm2[2]; }
            }
            return out;
          }
          var pe = document.querySelector('[data-testid="playback-position"]');
          var de = document.querySelector('[data-testid="playback-duration"]');
          var pp = document.querySelector('[data-testid="control-button-playpause"]');
          var dpos = t2s(pe && pe.textContent);
          var ddur = t2s(de && de.textContent);
          var trackId = ctrack || tid();
          var domPlaying = !!(pp && (pp.getAttribute('aria-label') || '').toLowerCase().indexOf('pause') > -1);
          var playing = false;
          if (active === '1' && cfresh) {
            playing = cplaying;
          } else if (pp) {
            // Cluster missing/stale: trust the web player's own transport button.
            playing = domPlaying;
          } else if (active === '1') {
            playing = cplaying;
          }
          var pos = dpos;
          if (active === '1' && cfresh) {
            if (cpos >= 0 && (pos < 0 || Math.abs(cpos - pos) >= 1.5)) pos = cpos;
          } else if (pos < 0 && cpos >= 0) {
            pos = cpos;
          }
          var dur = ddur;
          if (dur < 0 && cdur > 0) dur = cdur;
          var mo = metaObj();
          return JSON.stringify({ pos: pos, dur: dur, playing: playing, trackId: trackId,
            active: active === '1', title: mo.title, artist: mo.artist, cover: mo.cover });
        })();
        """.trimIndent()
}
