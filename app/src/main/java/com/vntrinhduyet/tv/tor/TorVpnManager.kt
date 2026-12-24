package com.vntrinhduyet.tv.tor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.torproject.jni.TorService
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

sealed class TorState {
    data object Off : TorState()
    data class Starting(val message: String = "Đang khởi động dịch vụ Tor…") : TorState()
    data class Bootstrapping(val progress: Int, val summary: String) : TorState()
    data class Connected(val socksPort: Int, val httpBridgePort: Int, val mode: TorMode) : TorState()
    data class Error(val message: String) : TorState()
}

/**
 * Coordinates the isolated TorService (android:process=":tor") or external Tor SOCKS5 proxy,
 * manages the local HTTP-to-SOCKS5 bridge, and applies/clears WebView ProxyController rules.
 *
 * Crash-isolated & no-logging:
 * - Runs TorService in its own `:tor` process so native Tor memory spikes never close the browser.
 * - Never kills Tor mid-bootstrap; waits cleanly for TorService STATUS_ON broadcasts.
 */
class TorVpnManager(
    context: Context,
    private val prefs: TorPrefs
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridge = LocalHttpToSocksBridge()

    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state.asStateFlow()

    private var receiverRegistered = false
    private var monitorJob: Job? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                TorService.ACTION_STATUS -> {
                    val status = intent.getStringExtra(TorService.EXTRA_STATUS) ?: return
                    when (status) {
                        TorService.STATUS_ON -> {
                            monitorJob?.cancel()
                            onEmbeddedTorReady()
                        }
                        TorService.STATUS_STARTING -> {
                            if (_state.value !is TorState.Connected) {
                                _state.value = TorState.Bootstrapping(25, "Đang kết nối tới mạng Tor…")
                            }
                        }
                        TorService.STATUS_STOPPING -> {
                            if (prefs.torEnabled && _state.value !is TorState.Connected) {
                                monitorJob?.cancel()
                                _state.value = TorState.Error(
                                    "Dịch vụ Tor đã dừng đột ngột. Hãy thử nhấn 'Xóa cache Tor & Kết nối lại'."
                                )
                            }
                        }
                        TorService.STATUS_OFF -> {
                            if (!prefs.torEnabled) {
                                _state.value = TorState.Off
                            }
                        }
                    }
                }
                TorService.ACTION_ERROR -> {
                    val err = intent.getStringExtra(Intent.EXTRA_TEXT) ?: "Lỗi kết nối Tor"
                    monitorJob?.cancel()
                    _state.value = TorState.Error(err)
                }
            }
        }
    }

    fun startTor() {
        prefs.torEnabled = true
        monitorJob?.cancel()

        when (prefs.torMode) {
            TorMode.EMBEDDED -> startEmbeddedTor(usePort443Only = prefs.firewallMode)
            TorMode.EXTERNAL_PROXY -> startExternalTorProxy()
        }
    }

    fun stopTor() {
        prefs.torEnabled = false
        monitorJob?.cancel()
        monitorJob = null

        bridge.stop()
        clearWebViewProxy()
        stopEmbeddedServiceOnly()
        _state.value = TorState.Off
    }

    /**
     * Safely stops Tor, waits for clean shutdown, clears stale consensus/cert cache, and reconnects.
     */
    fun resetTorCacheAndReconnect() {
        prefs.torEnabled = true
        monitorJob?.cancel()
        bridge.stop()
        clearWebViewProxy()
        stopEmbeddedServiceOnly()

        monitorJob = scope.launch {
            _state.value = TorState.Starting("Đang dừng Tor và làm mới dữ liệu chứng chỉ…")
            delay(2_200L)
            clearTorDirectoryCache()
            delay(400L)
            if (prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                startEmbeddedTor(usePort443Only = prefs.firewallMode)
            }
        }
    }

    fun requestNewIdentity(onResult: (Boolean, String) -> Unit) {
        if (_state.value !is TorState.Connected) {
            onResult(false, "VPN TOR chưa kết nối.")
            return
        }
        if (prefs.torMode == TorMode.EXTERNAL_PROXY) {
            onResult(true, "Đang dùng Proxy ngoài — hãy đổi mạch trong ứng dụng Orbot/Tor.")
            return
        }
        resetTorCacheAndReconnect()
        onResult(true, "Đang khởi tạo lại mạch Tor (IP mới)…")
    }

    private fun stopEmbeddedServiceOnly() {
        runCatching {
            val stopIntent = Intent(appContext, TorService::class.java).apply {
                action = TorService.ACTION_STOP
            }
            appContext.startService(stopIntent)
            appContext.stopService(Intent(appContext, TorService::class.java))
        }
        unregisterStatusReceiver()
    }

    private fun startEmbeddedTor(usePort443Only: Boolean) {
        _state.value = TorState.Starting(
            if (usePort443Only) {
                "Đang khởi chạy Tor (cổng 80/443, IPv4)…"
            } else {
                "Đang khởi chạy nhân Tor tích hợp…"
            }
        )

        writeOptimizedTorrc(usePort443Only)
        registerStatusReceiver()

        val intent = Intent(appContext, TorService::class.java).apply {
            action = TorService.ACTION_START
        }
        runCatching {
            appContext.startService(intent)
        }.onFailure { e ->
            _state.value = TorState.Error("Không thể khởi động Tor: ${e.message}")
            return
        }

        // Gentle progress monitor (never kills Tor mid-download!)
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var elapsedSec = 0
            while (isActive && prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                if (_state.value is TorState.Connected) break

                delay(1_000L)
                elapsedSec++

                // Update friendly progress estimate while waiting for TorService STATUS_ON
                val stage = when {
                    elapsedSec < 5 -> 15 to "Đang khởi tạo tiến trình Tor riêng biệt…"
                    elapsedSec < 12 -> 35 to "Đang tải chứng chỉ & danh sách nút mạng Tor…"
                    elapsedSec < 22 -> 60 to "Đang đồng bộ danh sách nút mạng Tor…"
                    elapsedSec < 38 -> 80 to "Đang thiết lập mạch mã hóa Tor…"
                    else -> 90 to "Đang hoàn tất kết nối Tor (${elapsedSec}s)…"
                }
                if (_state.value !is TorState.Connected && _state.value !is TorState.Error) {
                    _state.value = TorState.Bootstrapping(stage.first, stage.second)
                }

                // After 120s, report timeout cleanly without crashing
                if (elapsedSec >= 120) {
                    _state.value = TorState.Error(
                        "Kết nối Tor quá thời gian (120 giây). Hãy thử tắt/bật chế độ vượt tường lửa hoặc nhấn 'Xóa cache Tor & Kết nối lại'."
                    )
                    break
                }
            }
        }
    }

    /**
     * Minimal, 100% Tor 0.4.9-valid, low-RAM torrc:
     * - Caps queue memory (MaxMemInQueues 64 MB) for low-RAM Google TV devices
     * - Forces IPv4 to avoid broken IPv6 on TV Wi-Fi routers
     * - Uses ONLY `FascistFirewall 1` when firewallMode is enabled (never combined with
     *   ReachableAddresses/ReachableORAddresses, which causes Tor 0.4.9 config validation to fail!)
     */
    private fun writeOptimizedTorrc(usePort443Only: Boolean) {
        runCatching {
            val torrc = TorService.getTorrc(appContext)
            torrc.parentFile?.mkdirs()

            val sb = StringBuilder()
            sb.appendLine("ClientUseIPv4 1")
            sb.appendLine("ClientUseIPv6 0")
            sb.appendLine("MaxMemInQueues 64 MB")
            sb.appendLine("AvoidDiskWrites 1")
            if (usePort443Only) {
                sb.appendLine("FascistFirewall 1")
            }
            torrc.writeText(sb.toString())
        }
    }

    private fun readConfiguredSocksPort(): Int {
        return runCatching {
            val defaults = TorService.getDefaultsTorrc(appContext)
            if (defaults.exists()) {
                defaults.readLines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("SOCKSPort", ignoreCase = true)) {
                        val portStr = trimmed.substringAfter(" ").trim().substringAfterLast(":")
                        portStr.toIntOrNull()?.let { if (it in 1..65535) return it }
                    }
                }
            }
            9050
        }.getOrDefault(9050)
    }

    private fun clearTorDirectoryCache() {
        runCatching {
            val torDir: File = TorService.getTorrc(appContext).parentFile ?: return
            val dirs = listOf(torDir, File(torDir, "data"))
            dirs.forEach { dir ->
                if (dir.exists() && dir.isDirectory) {
                    dir.listFiles()?.forEach { file ->
                        val name = file.name
                        if (name.startsWith("cached-") ||
                            name.startsWith("unverified-") ||
                            name == "state" ||
                            name == "lock"
                        ) {
                            file.deleteRecursively()
                        }
                    }
                }
            }
        }
    }

    private fun onEmbeddedTorReady() {
        scope.launch {
            val socksPort = readConfiguredSocksPort()
            try {
                // Verify SOCKS5 port is accepting connections
                var connected = false
                for (attempt in 1..6) {
                    try {
                        Socket().use { s ->
                            s.connect(InetSocketAddress("127.0.0.1", socksPort), 2_000)
                        }
                        connected = true
                        break
                    } catch (_: Exception) {
                        delay(500L)
                    }
                }
                if (!connected) {
                    _state.value = TorState.Error("Tor đã khởi chạy nhưng cổng SOCKS5 ($socksPort) chưa phản hồi.")
                    return@launch
                }

                val httpPort = bridge.start("127.0.0.1", socksPort)
                applyWebViewProxy("127.0.0.1", httpPort)
                _state.value = TorState.Connected(
                    socksPort = socksPort,
                    httpBridgePort = httpPort,
                    mode = TorMode.EMBEDDED
                )
            } catch (e: Exception) {
                _state.value = TorState.Error("Lỗi cầu nối proxy: ${e.message}")
            }
        }
    }

    private fun startExternalTorProxy() {
        val host = prefs.externalHost
        val port = prefs.externalSocksPort
        _state.value = TorState.Starting("Đang kết nối tới Proxy Tor $host:$port…")

        monitorJob = scope.launch {
            try {
                Socket().use { testSocket ->
                    testSocket.connect(InetSocketAddress(host, port), 5_000)
                }
                val httpPort = bridge.start(host, port)
                applyWebViewProxy("127.0.0.1", httpPort)
                _state.value = TorState.Connected(
                    socksPort = port,
                    httpBridgePort = httpPort,
                    mode = TorMode.EXTERNAL_PROXY
                )
            } catch (e: Exception) {
                val msg = "Không thể kết nối tới $host:$port. Hãy chắc chắn Orbot/Tor đang chạy."
                _state.value = TorState.Error(msg)
            }
        }
    }

    private fun applyWebViewProxy(host: String, port: Int) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            return
        }
        val config = ProxyConfig.Builder()
            .addProxyRule("http://$host:$port")
            .build()

        ProxyController.getInstance().setProxyOverride(
            config,
            { runnable -> runnable.run() },
            { /* applied */ }
        )
    }

    private fun clearWebViewProxy() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        ProxyController.getInstance().clearProxyOverride(
            { runnable -> runnable.run() },
            { /* cleared */ }
        )
    }

    private fun registerStatusReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(TorService.ACTION_STATUS)
            addAction(TorService.ACTION_ERROR)
        }
        ContextCompat.registerReceiver(
            appContext,
            statusReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    private fun unregisterStatusReceiver() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(statusReceiver) }
        receiverRegistered = false
    }

    fun release() {
        stopTor()
        scope.cancel()
    }
}
