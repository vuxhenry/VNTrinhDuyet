package com.vntrinhduyet.tv.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.vntrinhduyet.tv.R
import com.vntrinhduyet.tv.util.VideoStreamDetector
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Native hardware-accelerated Media3 ExoPlayer activity for butter-smooth HLS (.m3u8) and MP4
 * movie playback on low-spec Google TV devices — completely free of WebView/JS/DOM overhead.
 */
@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var tvOverlayStatus: TextView
    private var resizeModeIndex = 0
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideStatusRunnable = Runnable { tvOverlayStatus.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { window.setSustainedPerformanceMode(true) }
        }

        val streamUrl = intent.getStringExtra(EXTRA_STREAM_URL).orEmpty()
        val referer = intent.getStringExtra(EXTRA_REFERER).orEmpty()
        val userAgent = intent.getStringExtra(EXTRA_USER_AGENT).orEmpty()
        val cookie = intent.getStringExtra(EXTRA_COOKIE).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val torHttpProxyPort = intent.getIntExtra(EXTRA_TOR_HTTP_PROXY_PORT, -1)
        val autoLaunched = intent.getBooleanExtra(EXTRA_AUTO_LAUNCHED, false)

        if (streamUrl.isBlank()) {
            finish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        playerView = PlayerView(this).apply {
            useController = true
            controllerShowTimeoutMs = 3500
            setShowFastForwardButton(true)
            setShowRewindButton(true)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val density = resources.displayMetrics.density
        tvOverlayStatus = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setBackgroundColor(Color.argb(180, 15, 23, 42))
            val padH = (16 * density).toInt()
            val padV = (8 * density).toInt()
            setPadding(padH, padV, padH, padV)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = (20 * density).toInt()
            }
        }

        // Touch double-tap left/right to seek -10s / +10s on phones & tablets
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val exo = player ?: return false
                val halfWidth = playerView.width / 2f
                if (e.x >= halfWidth) {
                    val next = (exo.currentPosition + 10_000L).coerceAtMost(exo.duration.coerceAtLeast(0L))
                    exo.seekTo(next)
                    showOverlayMessage("Tua tới +10 giây")
                } else {
                    val next = (exo.currentPosition - 10_000L).coerceAtLeast(0L)
                    exo.seekTo(next)
                    showOverlayMessage("Tua lùi -10 giây")
                }
                playerView.showController()
                return true
            }
        })
        playerView.setOnTouchListener { _, ev ->
            gestureDetector.onTouchEvent(ev)
            false
        }

        root.addView(playerView)
        root.addView(tvOverlayStatus)

        // Only show floating aspect ratio button on touch phones/tablets (hide on Google TV)
        if (!detectTvDevice()) {
            val btnAspect = AppCompatButton(this).apply {
                text = "Tỷ lệ"
                isAllCaps = false
                setTextColor(Color.WHITE)
                textSize = 12f
                background = ContextCompat.getDrawable(this@VideoPlayerActivity, R.drawable.bg_tv_button)
                val padH = (12 * density).toInt()
                setPadding(padH, 0, padH, 0)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    (36 * density).toInt(),
                    Gravity.TOP or Gravity.END
                ).apply {
                    topMargin = (16 * density).toInt()
                    marginEnd = (16 * density).toInt()
                }
                setOnClickListener { cycleResizeMode() }
            }
            root.addView(btnAspect)
        }
        setContentView(root)

        initPlayer(streamUrl, referer, userAgent, cookie, title, torHttpProxyPort, autoLaunched)
    }

    private fun detectTvDevice(): Boolean {
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTvUiMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val hasLeanback = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val noTouchscreen = !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        return isTvUiMode || hasLeanback || noTouchscreen
    }

    private fun initPlayer(
        streamUrl: String,
        referer: String,
        userAgent: String,
        cookie: String,
        title: String,
        torHttpProxyPort: Int,
        autoLaunched: Boolean
    ) {
        val headers = mutableMapOf<String, String>()
        if (referer.isNotBlank()) headers["Referer"] = referer
        if (cookie.isNotBlank()) headers["Cookie"] = cookie

        val dataSourceFactory: DataSource.Factory = if (torHttpProxyPort > 0) {
            DataSource.Factory {
                ProxiedHttpDataSource(torHttpProxyPort, userAgent, headers)
            }
        } else {
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(15_000)
                .apply {
                    if (userAgent.isNotBlank()) setUserAgent(userAgent)
                    if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
                }
        }

        // Tuned buffer for low-RAM Google TV
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                10_000, // minBufferMs
                30_000, // maxBufferMs
                1_500,  // bufferForPlaybackMs
                3_000   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (autoLaunched && (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED)) {
                    val dur = exo.duration
                    if (dur != C.TIME_UNSET && dur in 1L until VideoStreamDetector.MIN_MOVIE_DURATION_MS) {
                        exo.stop()
                        setResult(
                            RESULT_SHORT_AD_DETECTED,
                            Intent().putExtra(EXTRA_STREAM_URL, streamUrl)
                        )
                        finish()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(
                    this@VideoPlayerActivity,
                    "Không thể phát luồng bằng ExoPlayer: ${error.errorCodeName}",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        })

        player = exo
        playerView.player = exo
        exo.setMediaItem(MediaItem.fromUri(Uri.parse(streamUrl)))
        exo.prepare()
        exo.playWhenReady = true

        showOverlayMessage(
            if (title.isNotBlank()) "ExoPlayer: $title • OK: Tạm dừng • Trái/Phải: ±10s • BACK: Quay lại"
            else "Trình phát mượt ExoPlayer • OK: Tạm dừng • Trái/Phải: ±10s • BACK: Quay lại"
        )
    }

    private fun cycleResizeMode() {
        val modes = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to "Tỷ lệ: Vừa khung",
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Tỷ lệ: Phóng to toàn màn hình",
            AspectRatioFrameLayout.RESIZE_MODE_FILL to "Tỷ lệ: Kéo đầy màn hình"
        )
        resizeModeIndex = (resizeModeIndex + 1) % modes.size
        val (mode, label) = modes[resizeModeIndex]
        playerView.resizeMode = mode
        showOverlayMessage(label)
    }

    private fun showOverlayMessage(msg: String) {
        uiHandler.removeCallbacks(hideStatusRunnable)
        tvOverlayStatus.text = msg
        tvOverlayStatus.visibility = View.VISIBLE
        uiHandler.postDelayed(hideStatusRunnable, 2800L)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val exo = player ?: return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (exo.isPlaying) {
                        exo.pause()
                        showOverlayMessage("Đã tạm dừng")
                    } else {
                        exo.play()
                        showOverlayMessage("Đang phát")
                    }
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    val next = (exo.currentPosition + 10_000L).coerceAtMost(exo.duration.coerceAtLeast(0L))
                    exo.seekTo(next)
                    showOverlayMessage("Tua tới +10 giây")
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    val next = (exo.currentPosition - 10_000L).coerceAtLeast(0L)
                    exo.seekTo(next)
                    showOverlayMessage("Tua lùi -10 giây")
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val next = (exo.currentPosition + 30_000L).coerceAtMost(exo.duration.coerceAtLeast(0L))
                    exo.seekTo(next)
                    showOverlayMessage("Tua tới +30 giây")
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    val next = (exo.currentPosition - 30_000L).coerceAtLeast(0L)
                    exo.seekTo(next)
                    showOverlayMessage("Tua lùi -30 giây")
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    finish()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(hideStatusRunnable)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_USER_AGENT = "user_agent"
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TOR_HTTP_PROXY_PORT = "tor_http_proxy_port"
        const val EXTRA_AUTO_LAUNCHED = "auto_launched"
        const val RESULT_SHORT_AD_DETECTED = Activity.RESULT_FIRST_USER + 1
    }
}

/**
 * Lightweight Media3 DataSource that routes ExoPlayer HTTP/HLS requests through
 * VNTrinhDuyet's local Tor HTTP-to-SOCKS5 bridge when `exoPlayerViaTor` is enabled.
 */
@OptIn(UnstableApi::class)
private class ProxiedHttpDataSource(
    private val proxyPort: Int,
    private val userAgent: String,
    private val defaultHeaders: Map<String, String>
) : BaseDataSource(true) {

    private var connection: HttpURLConnection? = null
    private var inputStream: InputStream? = null
    private var currentUri: Uri? = null
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()

    override fun open(dataSpec: DataSpec): Long {
        currentUri = dataSpec.uri
        transferInitializing(dataSpec)
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        val conn = (URL(dataSpec.uri.toString()).openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 25_000
            instanceFollowRedirects = true
            if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
            defaultHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            dataSpec.httpRequestHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (dataSpec.position > 0) {
                val range = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    "bytes=${dataSpec.position}-${dataSpec.position + dataSpec.length - 1}"
                } else {
                    "bytes=${dataSpec.position}-"
                }
                setRequestProperty("Range", range)
            }
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IOException("HTTP $code via Tor proxy")
        }
        connection = conn
        inputStream = conn.inputStream
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            val len = conn.contentLengthLong
            if (len >= 0) len else C.LENGTH_UNSET.toLong()
        }
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), bytesRemaining).toInt()
        } else {
            length
        }
        val read = inputStream?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
        if (read == -1) return C.RESULT_END_OF_INPUT
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read
        }
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        runCatching { inputStream?.close() }
        inputStream = null
        runCatching { connection?.disconnect() }
        connection = null
        currentUri = null
        transferEnded()
    }
}
