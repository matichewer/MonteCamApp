package com.example.montecam

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.SimpleExoPlayer
import com.google.android.exoplayer2.ext.okhttp.OkHttpDataSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.ui.PlayerView
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.video.VideoSize
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.math.min


class MainActivity : ComponentActivity() {

    // ----------  Players ----------
    private var libVlc: LibVLC? = null
    private var vlcPlayer: MediaPlayer? = null
    private var exoPlayer: SimpleExoPlayer? = null
    private var playerView: PlayerView? = null
    private var exoListener: Player.Listener? = null

    // ----------  Layout ----------
    private var vlcLayout: VLCVideoLayout? = null
    private var rootContainer: FrameLayout? = null

    // ----------  UI dinámicos ----------
    private var tvCameraId: TextView? = null
    private var tvCameraName: TextView? = null
    private var nameHideJob: Job? = null
    private var tvDateTime: TextView? = null
    private var dateTimeJob: Job? = null

    private var btnNext: Button? = null
    private var btnPrev: Button? = null
    private var gestureOverlay: FrameLayout? = null

    // ----------  Watchdogs ----------
    private var bufferingWatchdog: Job? = null

    // ----------  Streams ----------
    private val monteUrl = "https://encoder-1b.montevision.com.ar/live/monte1.m3u8"
    private val castrUrl = "https://stream.castr.com/68b1b2aeaeaff7dfd7fc9b9d/live_38c0d67090ce11f090ea25e316a68570/tracks-v1/index.fmp4.m3u8"
    private var currentUrl: String? = null

    // ----------  Cámara ----------
    private data class Camera(val id: String, val name: String, val url: String)
    private val cameras = mutableListOf<Camera>()
    private var currentIndex = 0

    // ----------  Montevision vía VLC dedicado ----------
    private var monteLibVlc: LibVLC? = null
    private var montePlayer: MediaPlayer? = null

    // ----------  User‑Agent ----------
    private val defaultUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36"

    // ----------  Zoom & Pan ----------
    private var currentScale = 1f
    private var translationX = 0f
    private var translationY = 0f
    private val minScale = 1f
    private val maxScale = 5f

    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val previousScale = currentScale
                currentScale *= detector.scaleFactor
                currentScale = currentScale.coerceIn(minScale, maxScale)

                if (currentScale == previousScale) {
                    return true // No change, no need to recalculate
                }

                val focusX = detector.focusX
                val focusY = detector.focusY

                val scaleRatio = currentScale / previousScale
                translationX = (translationX - focusX) * scaleRatio + focusX
                translationY = (translationY - focusY) * scaleRatio + focusY

                applyTransformations()
                return true
            }
        })
    }

    private val panDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (currentScale > 1f) { // Only allow panning if zoomed in
                    translationX -= distanceX
                    translationY -= distanceY
                    applyTransformations()
                    return true
                }
                return false
            }
        })
    }

    private val vlcEventListener = MediaPlayer.EventListener { event ->
        if (event.type == MediaPlayer.Event.Vout) {
            val player = if (montePlayer?.isPlaying == true) montePlayer else vlcPlayer
            val media = player?.media ?: return@EventListener

            for (i in 0 until media.trackCount) {
                val track = media.getTrack(i) ?: continue
                if (track.type == 1) { // 1 = Video
                    try {
                        val videoField = track.javaClass.getField("video")
                        val videoTrackObj = videoField.get(track)
                        if (videoTrackObj != null) {
                            val wField = videoTrackObj.javaClass.getField("width")
                            val hField = videoTrackObj.javaClass.getField("height")
                            val w = wField.get(videoTrackObj) as Int
                            val h = hField.get(videoTrackObj) as Int
                            updateOverlayPositions(w, h)
                            break
                        }
                    } catch (e: Exception) {
                        Log.e("UnifiedPlayer", "Error accediendo a dimensiones VLC", e)
                    }
                }
            }
        }
    }


    // -------------------------------------------------------------------------
    //  ACTIVITY LIFECYCLE
    // -------------------------------------------------------------------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        setContentView(R.layout.activity_main)

        enterImmersiveMode()

        rootContainer = findViewById(R.id.root)
        vlcLayout = findViewById<VLCVideoLayout?>(R.id.vlcVideoLayout)?.apply {
            pivotX = 0f
            pivotY = 0f
        }

        rootContainer?.clipChildren = false
        rootContainer?.clipToPadding = false

        tvCameraId = findViewById(R.id.tvCameraId)
        tvCameraName = findViewById(R.id.tvCameraName)
        tvDateTime = findViewById(R.id.tvDateTime)

        playerView = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            useController = false
            resizeMode = com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            visibility = View.GONE
            pivotX = 0f
            pivotY = 0f
        }
        rootContainer?.addView(playerView)

        setupNavigationButtons()
        addGestureOverlay()
        startDateTimeUpdater()

        try {
            libVlc = LibVLC(this, arrayListOf("-vv"))
            vlcPlayer = MediaPlayer(libVlc).apply {
                setEventListener(vlcEventListener)
            }
        } catch (t: Throwable) {
            Log.e("UnifiedPlayer", "LibVLC init failed: ${t.message}", t)
        }

        exoPlayer = SimpleExoPlayer.Builder(this)
            .setUseLazyPreparation(false)
            .build()
        playerView?.player = exoPlayer

        // Nos aseguramos de que las etiquetas estén al frente después de que todo se haya cargado
        bringLabelsToFront()

        lifecycleScope.launch {
            fetchStreams()
            if (cameras.isNotEmpty()) {
                currentIndex = 0
                updateCameraLabels(cameras[currentIndex].id, cameras[currentIndex].name)
                switchTo(cameras[currentIndex].url)
            } else {
                updateCameraLabels("monte_01", "Montevision fallback")
                switchTo(monteUrl)
            }
        }
    }

    private fun bringLabelsToFront() {
        tvCameraId?.bringToFront()
        tvDateTime?.bringToFront()
        btnPrev?.bringToFront()
        btnNext?.bringToFront()
    }

    // -------------------------------------------------------------------------
    //  UI & Gestos
    // -------------------------------------------------------------------------
    private fun setupNavigationButtons() {
        val buttonSize = (48 * resources.displayMetrics.density).toInt() // 48dp

        btnPrev = Button(this).apply {
            text = "<"
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_background_circle)
            setOnClickListener { navigateTo(-1) }
        }
        val lpPrev = FrameLayout.LayoutParams(buttonSize, buttonSize).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = 24
            marginStart = 24
        }
        rootContainer?.addView(btnPrev, lpPrev)

        btnNext = Button(this).apply {
            text = ">"
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_background_circle)
            setOnClickListener { navigateTo(1) }
        }
        val lpNext = FrameLayout.LayoutParams(buttonSize, buttonSize).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = 24
            marginEnd = 24
        }
        rootContainer?.addView(btnNext, lpNext)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addGestureOverlay() {
        gestureOverlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                val scaleHandled = scaleDetector.onTouchEvent(event)
                val panHandled = panDetector.onTouchEvent(event)
                scaleHandled || panHandled
            }
        }

        rootContainer?.addView(gestureOverlay)
        bringLabelsToFront()
    }

    private fun applyTransformations() {
        val view = if (playerView?.visibility == View.VISIBLE) playerView else vlcLayout
        view?.let {
            val viewWidth = it.width
            val viewHeight = it.height

            val maxTranslationX = viewWidth * currentScale - viewWidth
            val maxTranslationY = viewHeight * currentScale - viewHeight

            translationX = translationX.coerceIn(-maxTranslationX, 0f)
            translationY = translationY.coerceIn(-maxTranslationY, 0f)

            it.scaleX = currentScale
            it.scaleY = currentScale
            it.translationX = translationX
            it.translationY = translationY
        }
    }

    // -------------------------------------------------------------------------
    //  API / Cámara
    // -------------------------------------------------------------------------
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
                if (conn.responseCode == 200) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    try {
                        val jo = JSONObject(text)
                        val arr = jo.optJSONArray("cameras")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val c = arr.getJSONObject(i)
                                if (c.optBoolean("ok", false) && c.optInt("http", 0) == 200) {
                                    val urlStr = c.optString("url", "").trim()
                                    if (urlStr.isNotEmpty()) {
                                        cameras.add(Camera(c.optString("id", ""), c.optString("name", ""), urlStr))
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.w("UnifiedPlayer", "JSON parse error: ${t.message}")
                    }
                } else {
                    Log.w("UnifiedPlayer", "HTTP ${conn.responseCode}")
                }
                conn.disconnect()
            } catch (t: Throwable) {
                Log.w("UnifiedPlayer", "fetchStreams error: ${t.message}")
            }

            if (cameras.isEmpty()) {
                cameras.add(Camera("monte_01", "Montevision fallback", monteUrl))
                cameras.add(Camera("castr_01", "Castr fallback", castrUrl))
            }
        }
    }

    // -------------------------------------------------------------------------
    //  Cambio de cámara y Player
    // -------------------------------------------------------------------------
    private fun navigateTo(offset: Int) {
        val total = if (cameras.isEmpty()) 2 else cameras.size
        if (total == 0) return

        currentIndex = (currentIndex + offset + total) % total

        val cam: Camera = if (cameras.isEmpty()) {
            val isMonte = currentIndex == 0
            val url = if (isMonte) monteUrl else castrUrl
            val id = if (isMonte) "monte_01" else "castr_01"
            val name = if (isMonte) "Montevision fallback" else "Castr fallback"
            Camera(id, name, url)
        } else {
            cameras[currentIndex]
        }
        updateCameraLabels(cam.id, cam.name)
        switchTo(cam.url)
    }

    private fun switchTo(url: String) {
        if (currentUrl == url) return
        currentUrl = url

        Log.i("UnifiedPlayer", "Switching to $url")

        if (url.contains("montevision", ignoreCase = true)) {
            playMontevisionWithVlc(url)
        } else {
            playUrl(url)
        }
        resetZoom()
    }

    private fun resetZoom() {
        currentScale = 1f
        translationX = 0f
        translationY = 0f
        applyTransformations()
        updateOverlayPositions(0, 0) // Reset positions
    }

    // -------------------------------------------------------------------------
    //  Reproducción (ExoPlayer)
    // -------------------------------------------------------------------------
    fun playUrl(url: String) {
        lifecycleScope.launch {
            stopAllPlayers()

            val headers = createHeadersForUrl(url)
            val dataSourceFactory = createOkHttpDataSourceFactory(headers) ?: run {
                Log.w("UnifiedPlayer", "OkHttp factory failed, using default")
                DefaultHttpDataSource.Factory().apply {
                    setUserAgent(defaultUserAgent)
                    setDefaultRequestProperties(headers)
                }
            }

            val mediaSource = HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(MediaItem.fromUri(url))

            try {
                exoPlayer?.let { player ->
                    exoListener?.let { player.removeListener(it) }

                    playerView?.visibility = View.VISIBLE
                    vlcLayout?.visibility = View.GONE

                    player.setMediaSource(mediaSource)
                    player.prepare()
                    player.playWhenReady = true

                    val listener = object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            handleExoStateChange(state, url, headers)
                        }

                        override fun onPlayerError(error: com.google.android.exoplayer2.PlaybackException) {
                            Log.e("UnifiedPlayer", "Exo error: ${error.message}", error)
                            fallbackToVLC(url, headers)
                        }

                        override fun onVideoSizeChanged(videoSize: VideoSize) {
                            updateOverlayPositions(videoSize.width, videoSize.height)
                        }
                    }
                    exoListener = listener
                    player.addListener(listener)
                }
            } catch (t: Throwable) {
                Log.w("UnifiedPlayer", "Exo prepare failed: ${t.message}", t)
                fallbackToVLC(url, headers)
            }
            bringLabelsToFront()
        }
    }

    private fun handleExoStateChange(state: Int, url: String, headers: Map<String, String>) {
        if (state == Player.STATE_BUFFERING) {
            bufferingWatchdog?.cancel()
            bufferingWatchdog = lifecycleScope.launch {
                delay(8000)
                if (exoPlayer?.playbackState == Player.STATE_BUFFERING) {
                    Log.w("UnifiedPlayer", "Exo buffering timeout, falling back to VLC")
                    fallbackToVLC(url, headers)
                }
            }
        } else {
            bufferingWatchdog?.cancel()
        }
    }


    // -------------------------------------------------------------------------
    //  Reproducción (VLC)
    // -------------------------------------------------------------------------
    private fun fallbackToVLC(url: String, headers: Map<String, String>) {
        Log.i("UnifiedPlayer", "fallbackToVLC: $url")
        if (libVlc == null || vlcPlayer == null) return

        stopAllPlayers()
        showVlcView()

        try {
            vlcLayout?.let { vlcPlayer?.attachViews(it, null, false, false) }
            val media = createVlcMedia(libVlc!!, url, headers)
            vlcPlayer?.media = media
            media.release()
            vlcPlayer?.play()
        } catch (t: Throwable) {
            Log.e("UnifiedPlayer", "VLC fallback failed: ${t.message}", t)
        }
        bringLabelsToFront()
    }

    private fun playMontevisionWithVlc(url: String) {
        lifecycleScope.launch {
            Log.i("UnifiedPlayer", "playMontevisionWithVlc: $url")
            stopAllPlayers()
            showVlcView()

            try {
                if (montePlayer == null || monteLibVlc == null) {
                    monteLibVlc = LibVLC(this@MainActivity, arrayListOf("-vv"))
                    montePlayer = MediaPlayer(monteLibVlc).apply {
                        setEventListener(vlcEventListener)
                    }
                } else {
                    montePlayer?.setEventListener(vlcEventListener)
                }

                vlcLayout?.let { montePlayer?.attachViews(it, null, false, false) }
                val media = createVlcMedia(monteLibVlc!!, url, emptyMap(), isMontevision = true)
                montePlayer?.media = media
                media.release()
                montePlayer?.play()
            } catch (t: Throwable) {
                Log.e("UnifiedPlayer", "Error Monte VLC: ${t.message}", t)
                fallbackToVLC(url, createHeadersForUrl(url))
            }
            bringLabelsToFront()
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers de Players
    // -------------------------------------------------------------------------

    private fun stopAllPlayers() {
        bufferingWatchdog?.cancel()
        exoPlayer?.stop()
        vlcPlayer?.stop()
        montePlayer?.stop()
        vlcPlayer?.detachViews()
        montePlayer?.detachViews()
    }

    private fun showVlcView() {
        playerView?.visibility = View.GONE
        vlcLayout?.visibility = View.VISIBLE
    }

    private fun createHeadersForUrl(url: String): Map<String, String> {
        val headers = mutableMapOf("User-Agent" to defaultUserAgent)
        try {
            val u = java.net.URL(url)
            val referer = "${u.protocol}://${u.host}/"
            headers["Referer"] = referer
            headers["Origin"] = referer
        } catch (_: Throwable) {}

        if (url.contains("castr", ignoreCase = true)) {
            headers["Referer"] = "https://player.castr.com/"
            headers["Origin"] = "https://player.castr.com"
        }
        return headers
    }

    private fun createOkHttpDataSourceFactory(headers: Map<String, String>): OkHttpDataSource.Factory? {
        return try {
            val okHttpClient = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val requestBuilder = chain.request().newBuilder()
                    headers.forEach { (key, value) -> requestBuilder.header(key, value) }
                    chain.proceed(requestBuilder.build())
                }
                .build()
            OkHttpDataSource.Factory(okHttpClient)
        } catch (t: Throwable) {
            Log.e("UnifiedPlayer", "createOkHttpDataSourceFactory error", t)
            null
        }
    }

    private fun createVlcMedia(libVlc: LibVLC, url: String, headers: Map<String, String>, isMontevision: Boolean = false): Media {
        return Media(libVlc, Uri.parse(url)).apply {
            addOption(":network-caching=1500")
            addOption(":live-caching=1500")
            headers["User-Agent"]?.let { addOption(":http-user-agent=$it") }
            headers["Referer"]?.let { addOption(":http-referrer=$it") }
            addOption(":http-reconnect")

            if (isMontevision) {
                setHWDecoderEnabled(false, false)
            } else {
                addOption(":avcodec-hw=mediacodec")
            }
        }
    }

    // -------------------------------------------------------------------------
    //  UI: etiquetas y modo inmersivo
    // -------------------------------------------------------------------------
    @SuppressLint("SimpleDateFormat")
    private fun startDateTimeUpdater() {
        dateTimeJob?.cancel()
        dateTimeJob = lifecycleScope.launch {
            while (isActive) {
                val dateFormat = SimpleDateFormat("dd/MM/yyyy")
                val timeFormat = SimpleDateFormat("HH:mm")
                val currentDateTime = Date()
                val formattedText = "${timeFormat.format(currentDateTime)}\n${dateFormat.format(currentDateTime)}"

                withContext(Dispatchers.Main) {
                    tvDateTime?.text = formattedText
                }
                delay(1000) // Update every second
            }
        }
    }

    private fun updateOverlayPositions(videoWidth: Int, videoHeight: Int) {
        val container = rootContainer ?: return
        container.post {
            val padding = (12 * resources.displayMetrics.density).toInt()

            (tvCameraId?.layoutParams as? FrameLayout.LayoutParams)?.apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(padding, 0, 0, padding)
            }
            (tvDateTime?.layoutParams as? FrameLayout.LayoutParams)?.apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(0, 0, padding, padding)
            }
            tvCameraId?.requestLayout()
            tvDateTime?.requestLayout()
            bringLabelsToFront()
        }
    }

    private fun updateCameraLabels(id: String?, name: String?) {
        id?.let {
            tvCameraId?.text = it
            tvCameraId?.visibility = View.VISIBLE
        }

        nameHideJob?.cancel()
        name?.let { camName ->
            nameHideJob = lifecycleScope.launch {
                val toast = Toast.makeText(this@MainActivity, camName, Toast.LENGTH_LONG)
                repeat(2) {
                    toast.show()
                    delay(2500)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        dateTimeJob?.cancel()
        exoPlayer?.release()
        vlcPlayer?.release()
        libVlc?.release()
        montePlayer?.release()
        monteLibVlc?.release()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            val controller = window.insetsController
            controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }
}
