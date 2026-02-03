package com.example.montecam

import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.SimpleExoPlayer
import com.google.android.exoplayer2.ui.PlayerView
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.util.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import android.widget.Toast
import android.graphics.Color
import android.os.Build
import android.view.WindowInsets
import android.view.WindowInsetsController

class MainActivity : ComponentActivity() {

    // Players
    private var libVlc: LibVLC? = null
    private var vlcPlayer: MediaPlayer? = null
    private var exoPlayer: SimpleExoPlayer? = null
    private var playerView: PlayerView? = null
    private var exoListener: Player.Listener? = null

    // Layout references
    private var vlcLayout: VLCVideoLayout? = null
    private var rootContainer: FrameLayout? = null

    // New UI elements for camera id/name
    private var tvCameraId: TextView? = null
    private var tvCameraName: TextView? = null
    private var nameHideJob: Job? = null

    // Watchdog jobs
    private var bufferingWatchdog: Job? = null
    private var videoSizeZeroWatchdog: Job? = null

    // Streams
    private val monteUrl = "https://encoder-1b.montevision.com.ar/live/monte1.m3u8"
    private val castrUrl = "https://stream.castr.com/68b1b2aeaeaff7dfd7fc9b9d/live_38c0d67090ce11f090ea25e316a68570/tracks-v1/index.fmp4.m3u8"
    private var currentUrl: String? = null

    // Camera list and index (populated from API)
    private data class Camera(val id: String, val name: String, val url: String)
    private val cameras = mutableListOf<Camera>()
    private var currentIndex = 0

    // Dedicated Montevision LibVLC/MediaPlayer (use a fresh instance to avoid reuse issues)
    private var monteLibVlc: LibVLC? = null
    private var montePlayer: MediaPlayer? = null

    // User agent used for both Exo and VLC
    private val defaultUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Force landscape orientation (modo apaisado)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

        setContentView(R.layout.activity_main)

        // Make the activity fullscreen (hide system bars)
        enterImmersiveMode()

        rootContainer = findViewById(R.id.root)
        vlcLayout = findViewById(R.id.vlcVideoLayout)

        // referencias a los TextViews añadidos en layout
        tvCameraId = findViewById(R.id.tvCameraId)
        tvCameraName = findViewById(R.id.tvCameraName)

        // Create and add PlayerView for ExoPlayer programmatically on top of the VLC layout
        playerView = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            useController = false
            // Try to set a safer resize mode to avoid transient 0x0 video-size / black frames
            try {
                this.resizeMode = com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            } catch (t: Throwable) {
                // ignore if not available
            }
            visibility = View.GONE // start hidden; we'll show when Exo is used
        }
        rootContainer?.addView(playerView)

        // Single button "Otra" that cycles the streams
        addOtraButton()

        // Initialize LibVLC and its MediaPlayer (kept for fallback)
        try {
            val vlcLogPath = (applicationContext.getExternalFilesDir(null)?.absolutePath ?: filesDir.absolutePath) + "/vlc-log.txt"
            // Use the same tuning options your older working app used — these improve
            // live HLS compatibility (network caching, live caching, clock settings).
            val vlcArgs = arrayListOf(
                "-vv",
                "--network-caching=1500",
                "--live-caching=1500",
                "--clock-jitter=0",
                "--clock-synchro=0",
                "--file-logging",
                "--logfile=$vlcLogPath"
            )
            libVlc = LibVLC(this, vlcArgs)
            vlcPlayer = MediaPlayer(libVlc)
        } catch (t: Throwable) {
            Log.e("UnifiedPlayer", "LibVLC init failed, continuing without VLC: ${t::class.java.simpleName}: ${t.message}", t)
            libVlc = null
            vlcPlayer = null
        }

        // Initialize ExoPlayer (disable lazy preparation to avoid delayed track setup)
        exoPlayer = SimpleExoPlayer.Builder(this)
            .setUseLazyPreparation(false)
            .build()
        playerView?.player = exoPlayer

        // Fetch stream list from API and start playback with the first available stream
        lifecycleScope.launch {
            fetchStreams()
            if (cameras.isNotEmpty()) {
                currentIndex = 0
                // mostrar id/nombre inicial (usar los datos cargados)
                updateCameraLabels(cameras[currentIndex].id, cameras[currentIndex].name)
                switchTo(cameras[currentIndex].url)
            } else {
                // fallback if API failed or returned nothing
                updateCameraLabels("monte_01", "Montevision fallback")
                switchTo(monteUrl)
            }
        }
    }

    // Replaced previous addSwitchButtons by a single 'Otra' button at bottom-right
    private fun addOtraButton() {
        val btnOtra = Button(this).apply {
            text = "Otra"
            setOnClickListener {
                if (cameras.isEmpty()) {
                    // nothing loaded yet; just toggle between known fallbacks
                    currentIndex = (currentIndex + 1) % 2
                    val fallback = if (currentIndex == 0) monteUrl else castrUrl
                    // update labels for fallback cameras
                    val id = if (currentIndex == 0) "monte_01" else "castr_01"
                    val name = if (currentIndex == 0) "Montevision fallback" else "Castr fallback"
                    // always show the name when switching
                    updateCameraLabels(id, name)
                    switchTo(fallback)
                } else {
                    currentIndex = (currentIndex + 1) % cameras.size
                    val nextCamera = cameras[currentIndex]
                    // always show the name when switching
                    updateCameraLabels(nextCamera.id, nextCamera.name)
                    switchTo(nextCamera.url)
                }
            }
        }

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = 24
            rightMargin = 24
        }
        rootContainer?.addView(btnOtra, lp)
    }

    // Fetches and parses the camera list from the given API endpoint.
    private suspend fun fetchStreams() {
        withContext(Dispatchers.IO) {
            try {
                val url = java.net.URL("https://monte.chewer.net/api/links")
                val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", defaultUserAgent)
                }
                conn.connect()
                val code = conn.responseCode
                if (code == 200) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    try {
                        val jo = JSONObject(text)
                        val arr = jo.optJSONArray("cameras")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val c = arr.getJSONObject(i)
                                val ok = c.optBoolean("ok", false)
                                val http = c.optInt("http", 0)
                                val urlStr = c.optString("url", "").trim()
                                if (ok && http == 200 && urlStr.isNotEmpty()) {
                                    val id = c.optString("id", "")
                                    val name = c.optString("name", "")
                                    cameras.add(Camera(id, name, urlStr))
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.w("UnifiedPlayer", "fetchStreams: JSON parse error: ${t::class.java.simpleName}: ${t.message}")
                    }
                } else {
                    Log.w("UnifiedPlayer", "fetchStreams: HTTP $code")
                }
                try { conn.disconnect() } catch (_: Throwable) { }
            } catch (t: Throwable) {
                Log.w("UnifiedPlayer", "fetchStreams error: ${t::class.java.simpleName}: ${t.message}")
            }

            // If we failed to get any valid cameras, populate a conservative fallback list
            if (cameras.isEmpty()) {
                Log.w("UnifiedPlayer", "No cameras from API, using fallback list")
                cameras.add(Camera("monte_01", "Montevision fallback", monteUrl))
                cameras.add(Camera("castr_01", "Castr fallback", castrUrl))
            }

            // Normalize currentIndex to avoid out-of-bounds
            if (currentIndex < 0 || currentIndex >= cameras.size) currentIndex = 0

            Log.i("UnifiedPlayer", "Loaded ${cameras.size} cameras; currentIndex=$currentIndex")
        }
    }

    private fun switchTo(url: String) {
        if (currentUrl == url) return
        val prevHost = try { java.net.URL(currentUrl ?: "").host } catch (_: Throwable) { "" }
        val newHost = try { java.net.URL(url).host } catch (_: Throwable) { "" }
        // If host changes between castr/montevision, recreate ExoPlayer to avoid decoder issues
        if (prevHost.isNotEmpty() && newHost != prevHost) {
            try {
                Log.i("UnifiedPlayer", "Host changed from $prevHost to $newHost - recreating ExoPlayer")
                exoListener?.let { exoPlayer?.removeListener(it) }
                try { exoPlayer?.release() } catch (_: Throwable) { }
                exoPlayer = SimpleExoPlayer.Builder(this).setUseLazyPreparation(false).build()
                playerView?.player = exoPlayer
                exoListener = null
            } catch (t: Throwable) {
                Log.w("UnifiedPlayer", "Error recreating ExoPlayer: ${t::class.java.simpleName}: ${t.message}")
            }
        }

        if (currentUrl == url) return
        currentUrl = url
        Log.i("UnifiedPlayer", "Switching to: $url")
        // If Montevision, use the dedicated VLC path that matched your old working app.
        if (url.contains("montevision", ignoreCase = true)) {
            playMontevisionWithVlc(url)
        } else {
            playUrl(url)
        }
    }

    /** Public: start playing a URL. Tries ExoPlayer first and falls back to LibVLC on montevision if Exo fails. */
    fun playUrl(url: String) {
        lifecycleScope.launch {
            Log.i("UnifiedPlayer", "playUrl: $url")

            // Cancel previous watchdogs
            bufferingWatchdog?.cancel(); bufferingWatchdog = null
            videoSizeZeroWatchdog?.cancel(); videoSizeZeroWatchdog = null

            // Stop VLC first to avoid audio mix
            try {
                // Stop the general VLC player
                vlcPlayer?.stop(); vlcPlayer?.detachViews()
            } catch (_: Throwable) { }

            // Also ensure any dedicated Montevision player is stopped/detached to avoid resource conflicts
            try {
                montePlayer?.let { mp ->
                    try { mp.stop() } catch (_: Throwable) { }
                    try { mp.detachViews() } catch (_: Throwable) { }
                }
            } catch (_: Throwable) { }

            // If we're switching away from Montevision, fully release its LibVLC to free decoders.
            try {
                if (!url.contains("montevision", ignoreCase = true)) {
                    // Instead of fully releasing the dedicated Montevision LibVLC/MediaPlayer
                    // (which may be expensive and cause a black screen when recreating),
                    // only stop and detach views so we can reuse the instances later.
                    try { montePlayer?.stop(); montePlayer?.detachViews() } catch (_: Throwable) { }
                    // Keep montePlayer and monteLibVlc alive for faster reuse when returning to Montevision.
                    // If resource issues appear on some devices, consider releasing here.
                }
            } catch (_: Throwable) { }

            // Determine host and headers
            val host = try { java.net.URL(url).host } catch (t: Throwable) { "" }
            val headers = mutableMapOf<String, String>()
            headers["User-Agent"] = defaultUserAgent
            headers["Accept"] = "*/*"
            headers["Connection"] = "keep-alive"

            if (host.contains("castr", ignoreCase = true)) {
                // Castr requires player castr referer/origin for some streams
                headers["Referer"] = "https://player.castr.com/"
                headers["Origin"] = "https://player.castr.com"
            } else {
                // For other hosts (including montevision) derive a simple referer from host
                try {
                    val u = java.net.URL(url)
                    val hostReferer = "${u.protocol}://${u.host}/"
                    headers["Referer"] = hostReferer
                    headers["Origin"] = hostReferer
                } catch (_: Throwable) { }
            }

            // Try ExoPlayer first for all streams; use VLC only as fallback when
            // debugFetch indicates the content isn't a playable HLS or when Exo fails.
            // This avoids forcing VLC where Exo may handle the stream (and avoids
            // hitting VLC TLS/http2/demux issues seen on some endpoints).

            // DEBUG: fetch first lines of playlist to log status and content-type
            val debugFetch = withContext(Dispatchers.IO) {
                try {
                    val u = java.net.URL(url)
                    val conn = (u.openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 8000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", headers["User-Agent"])
                        headers["Referer"]?.let { setRequestProperty("Referer", it) }
                        headers["Origin"]?.let { setRequestProperty("Origin", it) }
                    }
                    conn.connect()
                    val code = conn.responseCode
                    val ct = conn.contentType ?: "unknown"
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(conn.inputStream))
                    val firstLines = StringBuilder()
                    repeat(20) {
                        val line = reader.readLine() ?: return@repeat
                        firstLines.append(line).append("\n")
                    }
                    reader.close()
                    conn.disconnect()
                    "HTTP $code content-type=$ct firstLines:\n${firstLines}".trim()
                } catch (e: Exception) {
                    "FETCH-ERROR: ${e::class.java.simpleName}: ${e.message}"
                }
            }
            Log.i("UnifiedPlayer", "Debug fetch: $debugFetch")

            // If debugFetch shows an HTTP error or content-type not m3u8/unknown, try VLC directly (helps for streams requiring complex headers)
            if (debugFetch.startsWith("FETCH-ERROR") || (debugFetch.contains("content-type", ignoreCase = true) && !debugFetch.contains("mpegurl", ignoreCase = true) && !debugFetch.contains("application/vnd.apple.mpegurl", ignoreCase = true) && !debugFetch.contains("vnd.apple.mpegurl", ignoreCase = true) && !debugFetch.contains("application/x-mpegurl", ignoreCase = true) && !debugFetch.contains("m3u8", ignoreCase = true))) {
                Log.w("UnifiedPlayer", "Debug fetch indicates non-m3u8 or fetch error, using VLC fallback for $url")
                fallbackToVLC(url, headers)
                return@launch
            }

            // Build DataSource.Factory: prefer the reflective OkHttp factory (so compile does not
            // require the OkHttp classes); fall back to DefaultHttpDataSource.Factory.
            val dataSourceFactory: com.google.android.exoplayer2.upstream.DataSource.Factory = try {
                createOkHttpDataSourceFactory(headers) ?: DefaultHttpDataSource.Factory()
                    .setUserAgent(headers["User-Agent"] ?: defaultUserAgent)
                    .setDefaultRequestProperties(headers)
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(8000)
                    .setReadTimeoutMs(8000)
            } catch (t: Throwable) {
                Log.w("UnifiedPlayer", "DataSourceFactory creation failed, falling back: ${t::class.java.simpleName}: ${t.message}")
                DefaultHttpDataSource.Factory()
                    .setUserAgent(headers["User-Agent"] ?: defaultUserAgent)
                    .setDefaultRequestProperties(headers)
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(8000)
                    .setReadTimeoutMs(8000)
            }

            // Log which data source factory is being used (helps debugging Montevision vs Castr)
            try {
                Log.i("UnifiedPlayer", "DataSourceFactory class: ${dataSourceFactory::class.java.name}")
            } catch (_: Throwable) { }

            // Create HLS media source
            val mediaItem = MediaItem.Builder()
                .setUri(url)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
            val mediaSource = HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(mediaItem)

            // Prepare Exo
            try {
                exoPlayer?.let { player ->
                    // remove previous listener
                    exoListener?.let { try { player.removeListener(it) } catch (_: Throwable) { } }
                    exoListener = null

                    playerView?.visibility = View.VISIBLE
                    vlcLayout?.visibility = View.GONE

                    player.stop()
                    player.setMediaSource(mediaSource)
                    player.prepare()
                    player.playWhenReady = true

                    val listener = object : Player.Listener {
                        var hasRenderedNonZero = false

                        override fun onPlaybackStateChanged(state: Int) {
                            Log.d("UnifiedPlayer", "Exo state: $state")
                            when (state) {
                                Player.STATE_BUFFERING -> {
                                    // start watchdog
                                    bufferingWatchdog?.cancel()
                                    bufferingWatchdog = lifecycleScope.launch {
                                        delay(6000)
                                        if (player.playbackState == Player.STATE_BUFFERING) {
                                            Log.w("UnifiedPlayer", "Buffering timeout for $host")
                                            // don't auto-fallback to VLC here; let user or debugFetch decide
                                        }
                                    }
                                }
                                Player.STATE_READY -> {
                                    Log.i("UnifiedPlayer", "Exo READY for $host")
                                    bufferingWatchdog?.cancel()
                                }
                                Player.STATE_ENDED -> { bufferingWatchdog?.cancel() }
                            }
                        }

                        override fun onRenderedFirstFrame() {
                            Log.i("UnifiedPlayer", "Exo rendered first frame for $host")
                            hasRenderedNonZero = true
                            videoSizeZeroWatchdog?.cancel()
                        }

                        override fun onVideoSizeChanged(videoSize: com.google.android.exoplayer2.video.VideoSize) {
                            Log.d("UnifiedPlayer", "videoSizeChanged: ${videoSize.width}x${videoSize.height}")
                            if ((videoSize.width == 0 || videoSize.height == 0) && hasRenderedNonZero) {
                                videoSizeZeroWatchdog?.cancel()
                                videoSizeZeroWatchdog = lifecycleScope.launch {
                                    delay(2000)
                                    try {
                                        val vs = player.videoSize
                                        if (vs.width == 0 || vs.height == 0) {
                                            Log.w("UnifiedPlayer", "Video stuck 0x0")
                                            // Avoid automatic fallback to VLC to prevent hitting VLC TLS/HTTP2 issues
                                        }
                                    } catch (_: Throwable) { }
                                }
                            } else {
                                videoSizeZeroWatchdog?.cancel()
                            }
                        }

                        override fun onPlayerError(error: com.google.android.exoplayer2.PlaybackException) {
                            Log.e("UnifiedPlayer", "Exo error: ${error.message}")
                            try {
                                Log.e("UnifiedPlayer", "Exo error details", error)
                            } catch (_: Throwable) { }
                            bufferingWatchdog?.cancel()
                            try {
                                Log.d("UnifiedPlayer", "player.currentTracks=${player.currentTracks}")
                            } catch (_: Throwable) { }
                            // Do not automatically fallback to VLC on Exo errors; log for debugging
                            Log.w("UnifiedPlayer", "ExoPlaybackException - not auto-fallbacking to VLC")
                        }

                        override fun onTracksChanged(tracks: com.google.android.exoplayer2.Tracks) {
                            Log.d("UnifiedPlayer", "Tracks changed: $tracks")
                        }
                    }

                    exoListener = listener
                    player.addListener(listener)

                    // Ensure VLC views are detached and Exo view is on top
                    try {
                        vlcPlayer?.detachViews()
                    } catch (_: Throwable) { }
                    try {
                        rootContainer?.bringChildToFront(playerView)
                        playerView?.bringToFront()
                    } catch (_: Throwable) { }

                    return@launch
                }
            } catch (t: Throwable) {
                Log.w("UnifiedPlayer", "Exo prepare failed, falling back to VLC: ${t::class.java.simpleName}: ${t.message}")
            }

            // fallback
            fallbackToVLC(url, headers)
        }
    }

    private fun fallbackToVLC(url: String, headers: Map<String, String>) {
        Log.i("UnifiedPlayer", "fallbackToVLC: $url")

        if (libVlc == null || vlcPlayer == null) {
            Log.w("UnifiedPlayer", "LibVLC not available - cannot fallback to VLC; aborting fallback")
            return
        }

        // Cancel watchdogs
        bufferingWatchdog?.cancel(); bufferingWatchdog = null
        videoSizeZeroWatchdog?.cancel(); videoSizeZeroWatchdog = null

        // If a dedicated Montevision player exists, stop/detach it to free decoders/resources
        try {
            montePlayer?.let { mp ->
                try { mp.stop() } catch (_: Throwable) { }
                try { mp.detachViews() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }

        // stop Exo player safely
        try {
            exoPlayer?.let { player ->
                try { exoListener?.let { player.removeListener(it) } } catch (_: Throwable) { }
                exoListener = null
                player.playWhenReady = false
                player.stop()
                player.clearMediaItems()
            }
        } catch (t: Throwable) {
            Log.w("UnifiedPlayer", "Error stopping Exo", t)
        }

        // hide Exo view and bring VLC layout to front
        try {
            playerView?.visibility = View.GONE
            rootContainer?.bringChildToFront(vlcLayout)
            vlcLayout?.bringToFront()
            vlcLayout?.visibility = View.VISIBLE
            vlcLayout?.invalidate()
            try { vlcLayout?.requestLayout() } catch (_: Throwable) { }
        } catch (_: Throwable) { }

        // prepare VLC media with options + HTTP headers
        try {
            vlcLayout?.let { layout -> vlcPlayer?.attachViews(layout, null, false, false) }

            val m = Media(libVlc, Uri.parse(url)).apply {
                // network tuning (match old app)
                addOption(":network-caching=1500")
                addOption(":live-caching=1500")
                addOption(":demux=hls")
                addOption(":hls-live-edge=3")

                // user agent + referrer if provided
                headers["User-Agent"]?.let { addOption(":http-user-agent=$it") }
                headers["Referer"]?.let { addOption(":http-referrer=$it") }

                // helpful HTTP options
                addOption(":http-reconnect")
                addOption(":http-continuous")

                // For Montevision we disable the HW decoder (some streams/emulators
                // render black with HW); try software first as in your old working code.
                if (url.contains("montevision", ignoreCase = true)) {
                    try {
                        // Prefer the API if available
                        this.setHWDecoderEnabled(false, false)
                    } catch (_: Throwable) {
                        // Fallback to specifying avcodec-hw=none as an option
                        try { addOption(":avcodec-hw=none") } catch (_: Throwable) { }
                    }
                } else {
                    // default: try hardware decoding
                    try { addOption(":avcodec-hw=mediacodec") } catch (_: Throwable) { }
                }
            }

            vlcPlayer?.media = m
            m.release() // MediaPlayer owns the media now
            vlcPlayer?.play()
            Log.i("UnifiedPlayer", "VLC started playing? ${vlcPlayer?.isPlaying}")
        } catch (t: Throwable) {
            Log.e("UnifiedPlayer", "VLC fallback failed: ${t::class.java.simpleName}: ${t.message}")
        }
    }

    // Try to create an OkHttp-backed DataSource.Factory using OkHttp and Exo extension when available.
    private fun createOkHttpDataSourceFactory(headers: Map<String, String>): com.google.android.exoplayer2.upstream.DataSource.Factory? {
         try {
             // Build okhttp3.OkHttpClient.Builder reflectively so we don't require okhttp at compile time
             try {
                 val builderClass = Class.forName("okhttp3.OkHttpClient\$Builder")
                 val interceptorClass = Class.forName("okhttp3.Interceptor")
                 val requestClass = Class.forName("okhttp3.Request")

                 val builder = builderClass.getConstructor().newInstance()

                 // Create an Interceptor proxy that injects headers
                 val interceptor = java.lang.reflect.Proxy.newProxyInstance(
                     interceptorClass.classLoader,
                     arrayOf(interceptorClass)
                 ) { _proxy, method, args ->
                     if (method.name == "intercept" && args != null && args.size == 1) {
                         val chain = args[0]
                         try {
                             val request = chain.javaClass.getMethod("request").invoke(chain)
                             val newReqBuilder = request.javaClass.getMethod("newBuilder").invoke(request)
                             for ((k, v) in headers) {
                                 try { newReqBuilder.javaClass.getMethod("header", String::class.java, String::class.java).invoke(newReqBuilder, k, v) } catch (_: Throwable) {
                                     try { newReqBuilder.javaClass.getMethod("addHeader", String::class.java, String::class.java).invoke(newReqBuilder, k, v) } catch (_: Throwable) { }
                                 }
                             }
                             val newReq = newReqBuilder.javaClass.getMethod("build").invoke(newReqBuilder)
                             return@newProxyInstance chain.javaClass.getMethod("proceed", requestClass).invoke(chain, newReq)
                         } catch (t: Throwable) {
                             try { return@newProxyInstance method.invoke(_proxy, *(args ?: emptyArray())) } catch (_: Throwable) { }
                         }
                     }
                     null
                 }

                 // addInterceptor(builder, interceptor)
                 try { builderClass.getMethod("addInterceptor", interceptorClass).invoke(builder, interceptor) } catch (_: Throwable) { }
                 // timeouts
                 try { builderClass.getMethod("connectTimeout", Long::class.javaPrimitiveType, Class.forName("java.util.concurrent.TimeUnit")).invoke(builder, 8L, TimeUnit.SECONDS) } catch (_: Throwable) { }
                 try { builderClass.getMethod("readTimeout", Long::class.javaPrimitiveType, Class.forName("java.util.concurrent.TimeUnit")).invoke(builder, 8L, TimeUnit.SECONDS) } catch (_: Throwable) { }

                 // build okClient
                 val okClient = try { builderClass.getMethod("build").invoke(builder) } catch (_: Throwable) { null }

                 if (okClient != null) {
                     // Try Exo's OkHttpDataSource.Factory reflectively
                     val candidates = listOf(
                         "com.google.android.exoplayer2.upstream.okhttp.OkHttpDataSource\$Factory",
                         "com.google.android.exoplayer2.ext.okhttp.OkHttpDataSource\$Factory"
                     )
                     for (cname in candidates) {
                         try {
                             val clazz = Class.forName(cname)
                             val ctor = try { clazz.getConstructor(Class.forName("okhttp3.OkHttpClient")) } catch (_: Throwable) { null }
                             if (ctor != null) {
                                 val inst = ctor.newInstance(okClient)
                                 try { clazz.getMethod("setReadTimeoutMillis", Int::class.javaPrimitiveType).invoke(inst, 8000) } catch (_: Throwable) { }
                                 try { clazz.getMethod("setConnectTimeoutMillis", Int::class.javaPrimitiveType).invoke(inst, 8000) } catch (_: Throwable) { }
                                 try { clazz.getMethod("setAllowCrossProtocolRedirects", Boolean::class.javaPrimitiveType).invoke(inst, true) } catch (_: Throwable) { }
                                 if (inst is com.google.android.exoplayer2.upstream.DataSource.Factory) return inst
                             }
                         } catch (_: Throwable) { }
                     }
                 }
             } catch (_: Throwable) {
                 // okhttp not present reflectively; fallthrough to return null
             }

             return null
         } catch (t: Throwable) {
             Log.w("UnifiedPlayer", "createOkHttpDataSourceFactory failed: ${t::class.java.simpleName}: ${t.message}")
             return null
         }
     }

    // Play Montevision using a dedicated LibVLC + MediaPlayer instance (matches your old working code)
    private fun playMontevisionWithVlc(url: String) {
        lifecycleScope.launch {
            Log.i("UnifiedPlayer", "playMontevisionWithVlc: $url")

            // Stop Exo to avoid audio/video conflicts
            try {
                exoPlayer?.let { p ->
                    exoListener?.let { try { p.removeListener(it) } catch (_: Throwable) { } }
                    exoListener = null
                    p.playWhenReady = false
                    p.stop()
                    p.clearMediaItems()
                }
            } catch (_: Throwable) { }

            // Ensure UI: hide Exo view and show VLC layout (important when switching back)
            try {
                playerView?.visibility = View.GONE
                rootContainer?.bringChildToFront(vlcLayout)
                vlcLayout?.bringToFront()
                vlcLayout?.visibility = View.VISIBLE
                vlcLayout?.invalidate()
                try { vlcLayout?.requestLayout() } catch (_: Throwable) { }
            } catch (_: Throwable) { }

            // If we already have a dedicated Montevision player, try to reuse it to reduce delay.
            try {
                if (montePlayer != null && monteLibVlc != null) {
                    Log.i("UnifiedPlayer", "Reusing existing Montevision LibVLC/MediaPlayer")
                    try { montePlayer?.stop() } catch (_: Throwable) { }
                    try { montePlayer?.detachViews() } catch (_: Throwable) { }
                    try { vlcLayout?.let { montePlayer?.attachViews(it, null, false, false) } } catch (_: Throwable) { }
                    try {
                        // Reset media and set new media
                        val m = Media(monteLibVlc, Uri.parse(url)).apply {
                            try { setHWDecoderEnabled(false, false) } catch (_: Throwable) { try { addOption(":avcodec-hw=none") } catch (_: Throwable) { } }
                        }
                        montePlayer?.media = m
                        m.release()
                        montePlayer?.play()
                        Log.i("UnifiedPlayer", "Montevision dedicated VLC (reused) started? ${montePlayer?.isPlaying}")
                        return@launch
                    } catch (t: Throwable) {
                        Log.w("UnifiedPlayer", "Reused Montevision player failed, will recreate: ${t::class.java.simpleName}: ${t.message}")
                        try { montePlayer?.stop(); montePlayer?.detachViews(); montePlayer?.release() } catch (_: Throwable) { }
                        try { monteLibVlc?.release() } catch (_: Throwable) { }
                        montePlayer = null
                        monteLibVlc = null
                    }
                }

                // Release previous monte instances if any (fresh start)
                try { montePlayer?.stop() } catch (_: Throwable) { }
                try { montePlayer?.detachViews() } catch (_: Throwable) { }
                try { montePlayer?.release() } catch (_: Throwable) { }
                try { monteLibVlc?.release() } catch (_: Throwable) { }

                montePlayer = null
                monteLibVlc = null

                // Create LibVLC and MediaPlayer just like your old simple code
                try {
                    val vlcLogPath = (applicationContext.getExternalFilesDir(null)?.absolutePath ?: filesDir.absolutePath) + "/vlc-monte-log.txt"
                    monteLibVlc = LibVLC(
                        this@MainActivity,
                        arrayListOf(
                            "-vv",
                            "--network-caching=1500",
                            "--live-caching=1500",
                            "--clock-jitter=0",
                            "--clock-synchro=0",
                            "--file-logging",
                            "--logfile=$vlcLogPath"
                        )
                    )
                    montePlayer = MediaPlayer(monteLibVlc)

                    val videoLayout = vlcLayout
                    montePlayer?.setEventListener { event -> Log.d("MonteVLC", "event=${event.type}") }
                    try { videoLayout?.let { montePlayer?.attachViews(it, null, false, false) } } catch (_: Throwable) { }

                    val m = Media(monteLibVlc, Uri.parse(url)).apply {
                        // Prefer software decoder as in your older working app
                        try { setHWDecoderEnabled(false, false) } catch (_: Throwable) { try { addOption(":avcodec-hw=none") } catch (_: Throwable) { } }
                    }
                    montePlayer?.media = m
                    m.release()
                    montePlayer?.play()
                    Log.i("UnifiedPlayer", "Montevision dedicated VLC started? ${montePlayer?.isPlaying}")
                } catch (t: Throwable) {
                    Log.e("UnifiedPlayer", "Error starting dedicated Montevision VLC: ${t::class.java.simpleName}: ${t.message}", t)
                    // fallback to unified path
                    playUrl(url)
                }
            } catch (t: Throwable) {
                Log.e("UnifiedPlayer", "Unexpected error in playMontevisionWithVlc: ${t::class.java.simpleName}: ${t.message}", t)
                playUrl(url)
            }
        }
    }

    // Update camera ID (small) and name (as a toast). If name is provided, shows it briefly.
    private fun updateCameraLabels(id: String? = null, name: String? = null) {
        try {
            id?.let {
                tvCameraId?.text = it
                // style the ID to be small, translucent and light-red so it's visible even over video
                try {
                    tvCameraId?.setTextColor(Color.parseColor("#FF6666"))
                } catch (_: Throwable) { }
                try { tvCameraId?.alpha = 0.85f } catch (_: Throwable) { }
                try { tvCameraId?.textSize = 12f } catch (_: Throwable) { }
                // always keep ID visible and try to put it on top
                tvCameraId?.visibility = View.VISIBLE
                try { tvCameraId?.bringToFront() } catch (_: Throwable) { }
                try { tvCameraId?.elevation = 200f } catch (_: Throwable) { }
            }

            // Only show the name via a Toast that lasts ~5 seconds. Cancel any previous toast-job.
            nameHideJob?.cancel()
            nameHideJob = null

            name?.let { camName ->
                try {
                    // Ensure any centered label is hidden so it doesn't interfere with Toasts
                    try { tvCameraName?.animate()?.cancel() } catch (_: Throwable) { }
                    try { tvCameraName?.visibility = View.GONE } catch (_: Throwable) { }

                    // Launch a coroutine that repeatedly shows a Toast until the requested duration passes.
                    // Android Toast only has SHORT/LONG, so we call show() periodically to simulate a 5s toast.
                    nameHideJob = lifecycleScope.launch {
                        val durationMs = 5000L
                        val toastInterval = 3500L // roughly the LENGTH_LONG duration
                        val endTime = System.currentTimeMillis() + durationMs
                        val toast = Toast.makeText(this@MainActivity, camName, Toast.LENGTH_LONG)
                        while (System.currentTimeMillis() < endTime) {
                            try { toast.show() } catch (_: Throwable) { }
                            val remaining = endTime - System.currentTimeMillis()
                            if (remaining <= 0) break
                            delay(minOf(toastInterval, remaining))
                        }
                    }
                } catch (_: Throwable) {
                    // If Toast fails, ignore; nothing critical
                }
            }
        } catch (t: Throwable) {
            Log.w("UnifiedPlayer", "updateCameraLabels error: ${t::class.java.simpleName}: ${t.message}")
        }
    }

     override fun onDestroy() {
         super.onDestroy()
         try { exoPlayer?.release() } catch (_: Throwable) { }
         try { vlcPlayer?.stop(); vlcPlayer?.release() } catch (_: Throwable) { }
         try { libVlc?.release() } catch (_: Throwable) { }
         try { montePlayer?.stop(); montePlayer?.detachViews(); montePlayer?.release() } catch (_: Throwable) { }
         try { monteLibVlc?.release() } catch (_: Throwable) { }
     }

    // Ensure immersive mode is re-applied when the window regains focus
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveMode()
        }
    }

    override fun onResume() {
        super.onResume()
        // re-apply immersive mode when resuming
        enterImmersiveMode()
    }

    // Helper to enter immersive full-screen mode hiding status and navigation bars.
    private fun enterImmersiveMode() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Android 11+ preferred API
                try {
                    window.setDecorFitsSystemWindows(false)
                } catch (_: Throwable) { }
                try {
                    val controller = window.insetsController
                    controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                } catch (_: Throwable) { }
            } else {
                @Suppress("DEPRECATION")
                val flags = View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                try {
                    window.decorView.systemUiVisibility = flags
                } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }
    }
 }
