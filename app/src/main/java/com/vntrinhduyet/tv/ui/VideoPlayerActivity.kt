package com.vntrinhduyet.tv.ui

import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

/**
 * Native hardware-accelerated Media3 ExoPlayer activity for butter-smooth HLS (.m3u8) and MP4
 * movie playback on low-spec Google TV devices — completely free of WebView/JS/DOM overhead.
 */
@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var tvOverlayStatus: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideStatusRunnable = Runnable { tvOverlayStatus.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { window.setSustainedPerformanceMode(true) }
        }

        val streamUrl = intent.getStringExtra(EXTRA_STREAM_URL).orEmpty()
        val referer = intent.getStringExtra(EXTRA_REFERER).orEmpty()
        val userAgent = intent.getStringExtra(EXTRA_USER_AGENT).orEmpty()
        val cookie = intent.getStringExtra(EXTRA_COOKIE).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()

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

        root.addView(playerView)
        root.addView(tvOverlayStatus)
        setContentView(root)

        initPlayer(streamUrl, referer, userAgent, cookie, title)
    }

    private fun initPlayer(
        streamUrl: String,
        referer: String,
        userAgent: String,
        cookie: String,
        title: String
    ) {
        val headers = mutableMapOf<String, String>()
        if (referer.isNotBlank()) headers["Referer"] = referer
        if (cookie.isNotBlank()) headers["Cookie"] = cookie

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
            .apply {
                if (userAgent.isNotBlank()) setUserAgent(userAgent)
                if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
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
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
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
    }
}
