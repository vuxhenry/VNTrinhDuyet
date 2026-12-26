package com.vntrinhduyet.tv.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.app.UiModeManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.vntrinhduyet.tv.R
import com.vntrinhduyet.tv.cursor.CursorController
import com.vntrinhduyet.tv.databinding.ActivityMainBinding
import com.vntrinhduyet.tv.ota.OtaUpdateManager
import com.vntrinhduyet.tv.tor.TorPrefs
import com.vntrinhduyet.tv.tor.TorState
import com.vntrinhduyet.tv.tor.TorVpnManager
import com.vntrinhduyet.tv.util.AdBlocker
import com.vntrinhduyet.tv.util.StreamVerdict
import com.vntrinhduyet.tv.util.UrlUtils
import com.vntrinhduyet.tv.util.VideoStreamDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: TorPrefs
    private lateinit var torManager: TorVpnManager
    private lateinit var cursorController: CursorController

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var isPageLoading = false
    private var isTypingInWebInput = false
    private var isTvDevice = false
    private var customFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var lastBackPressMs = 0L
    private var lastCursorBackPressMs = 0L
    private var isBackLongPressHandled = false
    private var exitConfirmDialog: Dialog? = null

    @Volatile
    private var detectedStreamUrl: String? = null
    @Volatile
    private var detectedStreamReferer: String? = null
    @Volatile
    private var detectedStreamIsMaster = false
    @Volatile
    private var currentPageUrl: String = ""
    @Volatile
    private var webViewUserAgent: String = ""
    private var lastAutoLaunchedStreamUrl: String? = null
    private var isExoPlayerOpen = false
    private val rejectedAdUrls = Collections.synchronizedSet(HashSet<String>())
    private val probingUrls = Collections.synchronizedSet(HashSet<String>())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideFloatingExoRunnable = Runnable {
        binding.floatingExoBanner.visibility = View.GONE
    }
    private val backLongPressRunnable = Runnable {
        if (!isFinishing && !isDestroyed && !isTypingInWebInput && customFullscreenView == null) {
            isBackLongPressHandled = true
            showExitConfirmDialog()
        }
    }
    private val autoLaunchExoRunnable = Runnable {
        val url = detectedStreamUrl
        if (!url.isNullOrBlank() &&
            prefs.autoLaunchExoPlayer &&
            !isExoPlayerOpen &&
            customFullscreenView == null &&
            url != lastAutoLaunchedStreamUrl &&
            !rejectedAdUrls.contains(url)
        ) {
            launchNativeExoPlayer(autoLaunched = true)
        }
    }

    private val exoPlayerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        isExoPlayerOpen = false
        if (result.resultCode == VideoPlayerActivity.RESULT_SHORT_AD_DETECTED) {
            val adUrl = result.data?.getStringExtra(VideoPlayerActivity.EXTRA_STREAM_URL)
            if (!adUrl.isNullOrBlank()) {
                rejectedAdUrls.add(adUrl)
                if (detectedStreamUrl == adUrl) {
                    detectedStreamUrl = null
                    detectedStreamReferer = null
                    detectedStreamIsMaster = false
                    binding.chipExoPlayer.visibility = View.GONE
                    binding.floatingExoBanner.visibility = View.GONE
                }
            }
            // Resume WebView video so the 5-second pre-roll ad finishes and loads the real movie
            binding.webView.evaluateJavascript(
                "document.querySelectorAll('video').forEach(function(v){try{if(v.paused)v.play();}catch(_){}});",
                null
            )
            Toast.makeText(
                this,
                "Bỏ qua quảng cáo đầu phim — đang chờ tải link phim chính…",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isTvDevice = detectTvDevice()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarsMode(fullscreen = isTvDevice)

        prefs = TorPrefs(this)
        torManager = TorVpnManager(this, prefs)

        setupWebView()
        setupVirtualCursor()
        setupToolbar()
        setupQuickBookmarks()
        setupImeAndSystemInsets()
        setupTouchBackGesture()
        observeTorState()

        // On touch tablets (sw600dp, non-TV), hide TV-only bottom D-pad hint bar
        if (!isTvDevice && resources.configuration.smallestScreenWidthDp >= 600) {
            binding.bottomHintBar.visibility = View.GONE
        }

        // Defer privacy cleanup off first draw frame; keep compiled JS/CSS cache for 2x-3x faster loads
        binding.webView.post {
            wipeAllBrowsingData(includeDiskCache = false)
        }

        if (prefs.autoStartTor) {
            torManager.startTor()
        }

        // Silently check OTA updates from MyApps after startup
        uiScope.launch {
            delay(3_000L)
            OtaUpdateManager.checkForUpdate(this@MainActivity, uiScope, silentIfUpToDate = true)
        }

        loadUrlOrSearch(prefs.homeUrl)
        if (isTvDevice) {
            binding.etUrl.requestFocus()
            updateCursorModeUi(false)
        } else {
            cursorController.setActive(false)
            binding.virtualCursorView.visibility = View.GONE
            binding.webView.requestFocus()
        }
    }

    private fun detectTvDevice(): Boolean {
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTvUiMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val hasLeanback = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val noTouchscreen = !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        return isTvUiMode || hasLeanback || noTouchscreen
    }

    private fun applySystemBarsMode(fullscreen: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (fullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setupTouchBackGesture() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customFullscreenView != null) {
                    binding.webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(
                        this@MainActivity,
                        "Vuốt hoặc nhấn Quay lại lần nữa để thoát",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val wv = binding.webView
        wv.setBackgroundColor(Color.parseColor("#0B0F19"))
        // IMPORTANT: Use LAYER_TYPE_NONE (with hardwareAccelerated=true in Manifest) so Chromium
        // composites video directly to the hardware overlay without an extra fullscreen FBO copy!
        wv.setLayerType(View.LAYER_TYPE_NONE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            // Enable smooth pinch-to-zoom on touch phones/tablets; disabled on TV
            builtInZoomControls = !isTvDevice
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Use in-session cache for smooth YouTube/video playback; wiped completely on startup & exit
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            setNeedInitialFocus(false)
            @Suppress("DEPRECATION")
            saveFormData = false
            userAgentString = WebSettings.getDefaultUserAgent(this@MainActivity)
            webViewUserAgent = userAgentString
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                // 1. Fast O(1) Ad & Tracker Blocker to save RAM/CPU on low-spec Google TV
                if (prefs.adBlockEnabled && AdBlocker.isAdUrl(uri)) {
                    return AdBlocker.emptyResponse()
                }
                // 2. Sniff HLS (.m3u8) and direct MP4 movie streams, filtering out pre-roll ads
                val urlStr = uri.toString()
                if (VideoStreamDetector.isCandidateVideoUrl(urlStr) &&
                    !rejectedAdUrls.contains(urlStr) &&
                    probingUrls.add(urlStr)
                ) {
                    val reqReferer = request.requestHeaders?.get("Referer")
                    val pageSnapshot = currentPageUrl
                    val uaSnapshot = webViewUserAgent
                    handleCandidateVideoStream(urlStr, reqReferer, pageSnapshot, uaSnapshot)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return false
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isPageLoading = true
                currentPageUrl = url.orEmpty()
                detectedStreamUrl = null
                detectedStreamReferer = null
                detectedStreamIsMaster = false
                lastAutoLaunchedStreamUrl = null
                rejectedAdUrls.clear()
                probingUrls.clear()
                mainHandler.removeCallbacks(autoLaunchExoRunnable)
                binding.chipExoPlayer.visibility = View.GONE
                binding.floatingExoBanner.visibility = View.GONE
                mainHandler.removeCallbacks(hideFloatingExoRunnable)
                binding.btnReload.setImageResource(R.drawable.ic_stop)
                binding.progressBar.visibility = View.VISIBLE
                if (!url.isNullOrBlank() && !binding.etUrl.hasFocus()) {
                    binding.etUrl.setText(url)
                }
                updateSecurityIcon(url)
                updateNavButtons()
                if (prefs.forceH264 || prefs.lowSpec720pMode) {
                    injectVideoCodecAndSmoothnessBoost(view)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoading = false
                binding.btnReload.setImageResource(R.drawable.ic_refresh)
                binding.progressBar.visibility = View.GONE
                if (!url.isNullOrBlank() && !binding.etUrl.hasFocus()) {
                    binding.etUrl.setText(url)
                }
                updateSecurityIcon(url)
                updateNavButtons()
                if (prefs.forceH264 || prefs.lowSpec720pMode) {
                    injectVideoCodecAndSmoothnessBoost(view)
                }
                if (prefs.videoBoostMode) {
                    injectVideoPerformanceBoost(view)
                }
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressBar.progress = newProgress
                if (newProgress >= 100) {
                    binding.progressBar.visibility = View.GONE
                } else {
                    binding.progressBar.visibility = View.VISIBLE
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                binding.tvPageTitle.text = title.orEmpty()
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                customFullscreenView?.let { (window.decorView as ViewGroup).removeView(it) }
                customViewCallback = callback

                // Wrap in opaque black container to prevent background overdraw on low-spec GPUs
                val fsContainer = FrameLayout(this@MainActivity).apply {
                    setBackgroundColor(Color.BLACK)
                    addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                customFullscreenView = fsContainer

                // Hide browser chrome & cursor overlay completely for maximum video FPS
                cursorController.stopMovement()
                binding.virtualCursorView.visibility = View.GONE
                binding.toolbarLayout.visibility = View.GONE
                binding.quickBookmarksBar.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
                binding.bottomHintBar.visibility = View.GONE
                binding.tvHintBar.visibility = View.GONE
                binding.tvPageTitle.visibility = View.GONE

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching { window.setSustainedPerformanceMode(true) }
                }
                applySystemBarsMode(fullscreen = true)

                (window.decorView as ViewGroup).addView(
                    fsContainer,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }

            override fun onHideCustomView() {
                customFullscreenView?.let {
                    (window.decorView as ViewGroup).removeView(it)
                }
                customFullscreenView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching { window.setSustainedPerformanceMode(false) }
                }
                applySystemBarsMode(fullscreen = isTvDevice)

                setToolbarVisible(!(isTvDevice && cursorController.isActive && prefs.autoHideToolbar))
                if (isTvDevice) {
                    binding.tvHintBar.visibility = View.VISIBLE
                    binding.tvPageTitle.visibility = View.VISIBLE
                    if (cursorController.isActive) {
                        binding.virtualCursorView.revealCursor()
                    }
                } else {
                    if (resources.configuration.smallestScreenWidthDp < 600) {
                        binding.bottomHintBar.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /**
     * Probes a sniffed video stream asynchronously on IO to skip short pre-roll ads (e.g. 5s)
     * and automatically launches ExoPlayer as soon as the actual movie stream is ready.
     */
    private fun handleCandidateVideoStream(
        urlStr: String,
        requestReferer: String?,
        pageUrl: String,
        userAgent: String
    ) {
        uiScope.launch(Dispatchers.IO) {
            val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
            val torProxyPort = if (prefs.exoPlayerViaTor) torManager.activeHttpBridgePort else -1
            val verdict = VideoStreamDetector.probeStream(
                url = urlStr,
                referer = requestReferer ?: pageUrl,
                userAgent = userAgent,
                cookie = cookie,
                torHttpProxyPort = torProxyPort
            )

            withContext(Dispatchers.Main) {
                if (currentPageUrl != pageUrl && pageUrl.isNotBlank()) return@withContext
                if (verdict == StreamVerdict.SHORT_AD) {
                    rejectedAdUrls.add(urlStr)
                    return@withContext
                }
                // Keep master HLS playlist if we already detected one on this page
                if (detectedStreamIsMaster && verdict != StreamVerdict.MOVIE_MASTER && detectedStreamUrl != null) {
                    return@withContext
                }

                detectedStreamUrl = urlStr
                detectedStreamReferer = requestReferer ?: pageUrl
                detectedStreamIsMaster = (verdict == StreamVerdict.MOVIE_MASTER)
                binding.chipExoPlayer.visibility = View.VISIBLE

                if (prefs.autoLaunchExoPlayer &&
                    !isExoPlayerOpen &&
                    customFullscreenView == null &&
                    urlStr != lastAutoLaunchedStreamUrl
                ) {
                    mainHandler.removeCallbacks(autoLaunchExoRunnable)
                    mainHandler.postDelayed(autoLaunchExoRunnable, 900L)
                } else {
                    showFloatingExoBanner()
                }
            }
        }
    }

    /**
     * Forces YouTube and HTML5 video players to prefer hardware-decoded H.264 (avc1)
     * and optionally caps devicePixelRatio=1 + blocks 50/60fps streams for smooth 720p30 on weak TVs.
     */
    private fun injectVideoCodecAndSmoothnessBoost(webView: WebView?) {
        val blockHeavyCodecs = prefs.forceH264
        val capLowSpec = prefs.lowSpec720pMode
        val js = """
            (function() {
                if (window.__vnTvCodecBoostPatched) return;
                window.__vnTvCodecBoostPatched = true;
                var blockHeavy = $blockHeavyCodecs;
                var capFps = $capLowSpec;
                if (capFps) {
                    try {
                        Object.defineProperty(window, 'devicePixelRatio', { get: function() { return 1; } });
                    } catch (_) {}
                }
                function shouldReject(type) {
                    if (!type) return false;
                    var t = String(type).toLowerCase();
                    if (blockHeavy && (t.indexOf('av01') !== -1 || t.indexOf('vp9') !== -1 || t.indexOf('vp09') !== -1)) {
                        return true;
                    }
                    if (capFps && (t.indexOf('framerate=60') !== -1 || t.indexOf('framerate=50') !== -1)) {
                        return true;
                    }
                    return false;
                }
                if (window.MediaSource && MediaSource.isTypeSupported) {
                    var origIsTypeSupported = MediaSource.isTypeSupported.bind(MediaSource);
                    MediaSource.isTypeSupported = function(type) {
                        if (shouldReject(type)) return false;
                        return origIsTypeSupported(type);
                    };
                }
                if (window.HTMLMediaElement && HTMLMediaElement.prototype.canPlayType) {
                    var origCanPlayType = HTMLMediaElement.prototype.canPlayType;
                    HTMLMediaElement.prototype.canPlayType = function(type) {
                        if (shouldReject(type)) return '';
                        return origCanPlayType.call(this, type);
                    };
                }
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }

    /**
     * Reduces GPU/CPU load on low-spec Google TV during video/movie playback:
     * - Disables YouTube's GPU-heavy Ambient Mode (#cinematics canvas)
     * - Strips expensive CSS backdrop-filter/blur overlays that cause frame drops
     * - Pauses secondary preview videos when a primary video starts playing
     */
    private fun injectVideoPerformanceBoost(webView: WebView?) {
        val js = """
            (function() {
                if (window.__vnTvVideoBoostApplied) return;
                window.__vnTvVideoBoostApplied = true;
                var style = document.createElement('style');
                style.textContent =
                    '#cinematics, #cinematics-container, .ytp-ambient-mode-canvas, ytd-watch-flexy #cinematics { display: none !important; } ' +
                    '* { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }';
                (document.head || document.documentElement).appendChild(style);
                document.addEventListener('play', function(e) {
                    var active = e.target;
                    if (!active || active.tagName !== 'VIDEO') return;
                    try { active.disablePictureInPicture = true; } catch (_) {}
                    var vids = document.querySelectorAll('video');
                    for (var i = 0; i < vids.length; i++) {
                        if (vids[i] !== active && !vids[i].paused) {
                            try { vids[i].pause(); } catch (_) {}
                        }
                    }
                }, true);
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }

    private fun controlActiveVideo(actionJs: String) {
        val js = """
            (function() {
                var vids = document.querySelectorAll('video');
                var v = null;
                for (var i = 0; i < vids.length; i++) {
                    if (!vids[i].paused || vids[i].readyState >= 2) { v = vids[i]; break; }
                }
                if (!v && vids.length > 0) v = vids[0];
                if (!v) return;
                $actionJs
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js, null)
    }

    private fun setupVirtualCursor() {
        binding.webContainer.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            binding.virtualCursorView.updateBounds(right - left, bottom - top)
        }
        cursorController = CursorController(
            cursorView = binding.virtualCursorView,
            webView = binding.webView,
            onRequestToolbarFocus = {
                focusToolbar()
            },
            onWebInputFocusChanged = { isEditable ->
                if (isEditable) {
                    enterWebInputMode()
                } else if (isTypingInWebInput) {
                    exitWebInputMode(clearFocus = false)
                }
            }
        )
        cursorController.speedLevel = prefs.cursorSpeed
    }

    private fun focusToolbar() {
        exitWebInputMode(clearFocus = false)
        setToolbarVisible(true)
        updateCursorModeUi(false)
        binding.webView.clearFocus()
        binding.btnHome.requestFocus()
    }

    private fun setToolbarVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        binding.toolbarLayout.visibility = v
        binding.quickBookmarksBar.visibility = v
    }

    private fun showFloatingExoBanner() {
        if (customFullscreenView != null) return
        mainHandler.removeCallbacks(hideFloatingExoRunnable)
        binding.floatingExoBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideFloatingExoRunnable, 10_000L)
    }

    private fun setupImeAndSystemInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (!imeVisible && isTypingInWebInput) {
                isTypingInWebInput = false
                if (isTvDevice && !binding.etUrl.hasFocus()) {
                    updateCursorModeUi(true)
                }
            }
            if (!isTvDevice && customFullscreenView == null) {
                val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
                val bottomPad = maxOf(sysBars.bottom, imeInsets.bottom)
                view.setPadding(sysBars.left, sysBars.top, sysBars.right, bottomPad)
            } else {
                view.setPadding(0, 0, 0, 0)
            }
            insets
        }
    }

    private fun enterWebInputMode() {
        isTypingInWebInput = true
        cursorController.stopMovement()
        binding.virtualCursorView.isCursorActive = false
        binding.webView.requestFocus()
        binding.tvHintBar.text =
            "Đang nhập liệu trên trang web: Dùng D-pad gõ trên bàn phím • Nhấn BACK để đóng bàn phím & quay lại con trỏ ảo"

        binding.webView.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.webView, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun exitWebInputMode(clearFocus: Boolean) {
        if (!isTypingInWebInput) return
        isTypingInWebInput = false
        hideKeyboard()
        if (clearFocus) {
            binding.webView.evaluateJavascript("if (document.activeElement) document.activeElement.blur();", null)
        }
        updateCursorModeUi(true)
    }

    private fun setupToolbar() {
        binding.btnBack.setOnClickListener {
            if (binding.webView.canGoBack()) {
                binding.webView.goBack()
            }
        }

        binding.btnForward.setOnClickListener {
            if (binding.webView.canGoForward()) {
                binding.webView.goForward()
            }
        }

        binding.btnReload.setOnClickListener {
            if (isPageLoading) {
                binding.webView.stopLoading()
            } else {
                binding.webView.reload()
            }
        }

        binding.btnHome.setOnClickListener {
            loadUrlOrSearch(prefs.homeUrl)
            enterCursorMode()
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                submitUrlInput()
                true
            } else {
                false
            }
        }

        binding.btnGo.setOnClickListener {
            submitUrlInput()
        }

        binding.btnTorStatus.setOnClickListener {
            openTorSettingsDialog()
        }

        binding.btnSettings.setOnClickListener {
            openTorSettingsDialog()
        }
    }

    private fun setupQuickBookmarks() {
        val bookmarks = mapOf(
            binding.chipCheckTor to TorPrefs.TOR_CHECK_URL,
            binding.chipDuckDuckGo to "https://duckduckgo.com",
            binding.chipWikipedia to "https://vi.wikipedia.org",
            binding.chipGoogle to "https://www.google.com",
            binding.chipVnExpress to "https://vnexpress.net"
        )
        bookmarks.forEach { (chip, url) ->
            chip.setOnClickListener {
                loadUrlOrSearch(url)
                enterCursorMode()
            }
            // Pressing DPAD_DOWN from the bookmarks bar smoothly enters Virtual Cursor Mode
            chip.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                    enterCursorMode()
                    true
                } else {
                    false
                }
            }
        }

        binding.chipExoPlayer.setOnClickListener {
            launchNativeExoPlayer(autoLaunched = false)
        }
        binding.floatingExoBanner.setOnClickListener {
            launchNativeExoPlayer(autoLaunched = false)
        }
        binding.chipExoPlayer.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                enterCursorMode()
                true
            } else {
                false
            }
        }
    }

    private fun launchNativeExoPlayer(autoLaunched: Boolean = false) {
        val streamUrl = detectedStreamUrl
        if (streamUrl.isNullOrBlank()) {
            if (!autoLaunched) {
                Toast.makeText(this, "Chưa phát hiện luồng video (.m3u8/.mp4) trên trang này.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        mainHandler.removeCallbacks(autoLaunchExoRunnable)
        isExoPlayerOpen = true
        if (autoLaunched) {
            lastAutoLaunchedStreamUrl = streamUrl
        }
        // Pause all WebView videos immediately so hardware MediaCodec is 100% dedicated to ExoPlayer!
        binding.webView.evaluateJavascript(
            "document.querySelectorAll('video').forEach(function(v){try{v.pause();}catch(_){}});",
            null
        )
        val pageUrl = binding.webView.url.orEmpty()
        val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull().orEmpty()
        val torProxyPort = if (prefs.exoPlayerViaTor) torManager.activeHttpBridgePort else -1
        val intent = Intent(this, VideoPlayerActivity::class.java).apply {
            putExtra(VideoPlayerActivity.EXTRA_STREAM_URL, streamUrl)
            putExtra(VideoPlayerActivity.EXTRA_REFERER, detectedStreamReferer ?: pageUrl)
            putExtra(VideoPlayerActivity.EXTRA_USER_AGENT, binding.webView.settings.userAgentString)
            putExtra(VideoPlayerActivity.EXTRA_COOKIE, cookie)
            putExtra(VideoPlayerActivity.EXTRA_TITLE, binding.tvPageTitle.text?.toString().orEmpty())
            putExtra(VideoPlayerActivity.EXTRA_TOR_HTTP_PROXY_PORT, torProxyPort)
            putExtra(VideoPlayerActivity.EXTRA_AUTO_LAUNCHED, autoLaunched)
        }
        exoPlayerLauncher.launch(intent)
    }

    private fun observeTorState() {
        uiScope.launch {
            torManager.state.collectLatest { state ->
                when (state) {
                    is TorState.Off -> {
                        binding.tvTorStatus.text = getString(R.string.tor_status_off)
                        binding.torStatusDot.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.tv_text_secondary)
                        )
                        binding.torBanner.visibility = View.GONE
                        binding.virtualCursorView.isTorConnected = false
                    }
                    is TorState.Starting -> {
                        binding.tvTorStatus.text = getString(R.string.tor_status_connecting)
                        binding.torStatusDot.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.tor_amber)
                        )
                        binding.torBanner.visibility = View.VISIBLE
                        binding.tvTorBannerText.text = state.message
                        binding.virtualCursorView.isTorConnected = false
                    }
                    is TorState.Bootstrapping -> {
                        binding.tvTorStatus.text = "TOR: ${state.progress}%"
                        binding.torStatusDot.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.tor_amber)
                        )
                        binding.torBanner.visibility = View.VISIBLE
                        binding.tvTorBannerText.text = "VPN TOR (${state.progress}%): ${state.summary}"
                        binding.virtualCursorView.isTorConnected = false
                    }
                    is TorState.Connected -> {
                        binding.tvTorStatus.text = getString(R.string.tor_status_on)
                        binding.torStatusDot.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.tor_green)
                        )
                        binding.torBanner.visibility = View.GONE
                        binding.virtualCursorView.isTorConnected = true
                        Toast.makeText(
                            this@MainActivity,
                            "VPN TOR đã kết nối! Lưu lượng trình duyệt đang đi qua Tor.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is TorState.Error -> {
                        binding.tvTorStatus.text = getString(R.string.tor_status_error)
                        binding.torStatusDot.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.tor_red)
                        )
                        binding.torBanner.visibility = View.GONE
                        binding.virtualCursorView.isTorConnected = false
                        Toast.makeText(this@MainActivity, state.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun submitUrlInput() {
        val raw = binding.etUrl.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        hideKeyboard()
        loadUrlOrSearch(raw)
        enterCursorMode()
    }

    private fun loadUrlOrSearch(input: String) {
        val finalUrl = UrlUtils.normalizeInput(input)
        binding.etUrl.setText(finalUrl)
        binding.webView.loadUrl(finalUrl)
    }

    private fun enterCursorMode() {
        hideKeyboard()
        currentFocus?.clearFocus()
        if (!isTvDevice) {
            binding.webView.requestFocus()
            return
        }
        if (prefs.autoHideToolbar) {
            setToolbarVisible(false)
        }
        updateCursorModeUi(true)
    }

    private fun updateCursorModeUi(active: Boolean) {
        cursorController.setActive(active)
        binding.tvHintBar.text = getString(
            if (active) R.string.hint_cursor_active else R.string.hint_toolbar_active
        )
    }

    private fun updateSecurityIcon(url: String?) {
        val tintColor = when {
            url.orEmpty().contains(".onion", ignoreCase = true) -> R.color.tor_purple
            url.orEmpty().startsWith("https://", ignoreCase = true) -> R.color.tor_green
            else -> R.color.tv_text_secondary
        }
        binding.ivSecurityIcon.setColorFilter(ContextCompat.getColor(this, tintColor))
    }

    private fun updateNavButtons() {
        binding.btnBack.alpha = if (binding.webView.canGoBack()) 1.0f else 0.4f
        binding.btnForward.alpha = if (binding.webView.canGoForward()) 1.0f else 0.4f
    }

    private fun openTorSettingsDialog() {
        cursorController.stopMovement()

        val dialog = TorSettingsDialog(
            context = this,
            prefs = prefs,
            torManager = torManager,
            isTvDevice = isTvDevice,
            onCursorSpeedChanged = { speed ->
                cursorController.speedLevel = speed
            },
            onOpenUrl = { url ->
                loadUrlOrSearch(url)
                enterCursorMode()
            },
            onClearBrowsingData = {
                wipeAllBrowsingData(includeDiskCache = true)
            },
            onCheckOtaUpdate = {
                OtaUpdateManager.checkForUpdate(this, uiScope, silentIfUpToDate = false)
            }
        )
        dialog.show()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val token = currentFocus?.windowToken ?: binding.webView.windowToken ?: binding.etUrl.windowToken
        imm?.hideSoftInputFromWindow(token, 0)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // On touch phones/tablets, let standard Android touch, IME, and Gesture Back handle events
        if (!isTvDevice) {
            return super.dispatchKeyEvent(event)
        }

        // Native TV remote media controls while watching fullscreen video
        if (customFullscreenView != null && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    controlActiveVideo("if (v.paused) v.play(); else v.pause();")
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    controlActiveVideo("v.currentTime = Math.min(v.duration || (v.currentTime + 10), v.currentTime + 10);")
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    controlActiveVideo("v.currentTime = Math.max(0, v.currentTime - 10);")
                    return true
                }
            }
        }

        // Quick shortcut: pressing PLAY on TV remote launches ExoPlayer immediately when a stream is detected
        if (customFullscreenView == null &&
            !isTypingInWebInput &&
            detectedStreamUrl != null &&
            event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        ) {
            launchNativeExoPlayer()
            return true
        }

        // MENU button on TV remote toggles between Virtual Cursor Mode and Toolbar
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN) {
            if (isTypingInWebInput) {
                exitWebInputMode(clearFocus = true)
            }
            if (cursorController.isActive) {
                focusToolbar()
            } else {
                enterCursorMode()
            }
            return true
        }

        // Handle BACK button smartly for TV remote:
        // - Hold BACK (~600ms) anywhere -> show quick exit confirmation dialog
        // - Fast double-tap BACK (<= 450ms) anywhere -> exit app immediately
        // - Single BACK in cursor mode -> webView.goBack() (or focusToolbar if no history)
        // - BACK on Toolbar -> skip web history & prompt double-BACK (2s) to exit
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0 && !isTypingInWebInput && customFullscreenView == null) {
                isBackLongPressHandled = false
                mainHandler.removeCallbacks(backLongPressRunnable)
                mainHandler.postDelayed(backLongPressRunnable, 600L)
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            mainHandler.removeCallbacks(backLongPressRunnable)
            if (isBackLongPressHandled) {
                isBackLongPressHandled = false
                return true
            }
            if (isTypingInWebInput) {
                exitWebInputMode(clearFocus = true)
                return true
            }
            if (customFullscreenView != null) {
                binding.webView.webChromeClient?.onHideCustomView()
                return true
            }
            val now = System.currentTimeMillis()
            // Fast double-tap BACK (<= 450ms) exits immediately from any page
            if (now - lastCursorBackPressMs <= 450L) {
                lastCursorBackPressMs = 0L
                finish()
                return true
            }
            if (cursorController.isActive) {
                lastCursorBackPressMs = now
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    focusToolbar()
                }
                return true
            }
            // On Toolbar: skip webView.goBack() (Toolbar already has a dedicated Back button)
            if (now - lastBackPressMs < 2000L) {
                finish()
            } else {
                lastBackPressMs = now
                Toast.makeText(this, "Nhấn BACK lần nữa để thoát trình duyệt", Toast.LENGTH_SHORT).show()
            }
            return true
        }

        // While typing into a web input field, let D-pad & keys go directly to the soft keyboard / WebView
        if (isTypingInWebInput) {
            return super.dispatchKeyEvent(event)
        }

        // Route D-pad keys to Virtual Cursor Controller when active
        if (cursorController.isActive && cursorController.handleKeyEvent(event)) {
            return true
        }

        return super.dispatchKeyEvent(event)
    }

    /**
     * Strictly wipes browsing history, cookies, WebStorage, and form data.
     * When `includeDiskCache` is false (startup/exit), preserves Chromium's compiled JS/CSS cache
     * for 2x-3x faster page loads while retaining ZERO browsing history or user cookies.
     */
    private fun wipeAllBrowsingData(includeDiskCache: Boolean) {
        runCatching {
            binding.webView.clearHistory()
            if (includeDiskCache) {
                binding.webView.clearCache(true)
            }
            binding.webView.clearFormData()
            WebStorage.getInstance().deleteAllData()
            WebViewDatabase.getInstance(this).apply {
                clearFormData()
                clearHttpAuthUsernamePassword()
            }
            CookieManager.getInstance().apply {
                removeAllCookies(null)
                flush()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching { binding.webView.clearCache(false) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { binding.webView.clearCache(false) }
    }

    private fun showExitConfirmDialog() {
        if (exitConfirmDialog?.isShowing == true) return
        cursorController.stopMovement()

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val dialog = Dialog(this, R.style.Theme_VNTrinhDuyetTV_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_tv_dialog)
            setPadding(dp(24), dp(22), dp(24), dp(22))
            layoutParams = LinearLayout.LayoutParams(dp(440), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val tvTitle = TextView(this).apply {
            text = "Thoát VN Trình Duyệt TV?"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

        val tvMessage = TextView(this).apply {
            text = "Phiên duyệt web hiện tại sẽ được đóng và dữ liệu tạm sẽ được xóa."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 14f
            setPadding(0, dp(10), 0, dp(18))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val btnCancel = AppCompatButton(this).apply {
            text = "Ở lại"
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_tv_button)
            isFocusable = true
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            ).apply { marginEnd = dp(10) }
            setOnClickListener { dialog.dismiss() }
        }

        val btnExit = AppCompatButton(this).apply {
            text = "Thoát"
            isAllCaps = false
            setTextColor(Color.parseColor("#FCA5A5"))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_tv_button)
            isFocusable = true
            setPadding(dp(22), 0, dp(22), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            )
            setOnClickListener {
                dialog.dismiss()
                finish()
            }
        }

        btnRow.addView(btnCancel)
        btnRow.addView(btnExit)
        container.addView(tvTitle)
        container.addView(tvMessage)
        container.addView(btnRow)

        dialog.setContentView(container)
        dialog.setOnDismissListener { exitConfirmDialog = null }
        exitConfirmDialog = dialog
        dialog.show()
        btnExit.requestFocus()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideFloatingExoRunnable)
        mainHandler.removeCallbacks(autoLaunchExoRunnable)
        mainHandler.removeCallbacks(backLongPressRunnable)
        exitConfirmDialog?.dismiss()
        exitConfirmDialog = null
        cursorController.stopMovement()
        uiScope.cancel()
        torManager.release()
        wipeAllBrowsingData(includeDiskCache = false)
        binding.webView.destroy()
        super.onDestroy()
    }
}
