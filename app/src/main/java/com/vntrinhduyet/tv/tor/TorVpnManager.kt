package com.vntrinhduyet.tv.tor

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.IBinder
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
 * Coordinates the embedded TorService (tor-android) or external Tor SOCKS5 proxy,
 * manages the local HTTP-to-SOCKS5 bridge, and applies/clears WebView ProxyController rules.
 *
 * Strictly no-logging: does not persist or record browsing/connection logs.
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

    @Volatile
    private var torService: TorService? = null
    private var isBound = false
    private var receiverRegistered = false
    private var pollJob: Job? = null
    private var stallRetryCount = 0

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                TorService.ACTION_STATUS -> {
                    val status = intent.getStringExtra(TorService.EXTRA_STATUS) ?: return
                    when (status) {
                        TorService.STATUS_ON -> onEmbeddedTorReady()
                        TorService.STATUS_STARTING -> {
                            if (_state.value !is TorState.Bootstrapping) {
                                _state.value = TorState.Bootstrapping(10, "Đang kết nối tới mạng Tor…")
                            }
                        }
                        TorService.STATUS_OFF -> {
                            if (prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED &&
                                _state.value !is TorState.Starting
                            ) {
                                _state.value = TorState.Off
                            }
                        }
                    }
                }
                TorService.ACTION_ERROR -> {
                    val err = intent.getStringExtra(Intent.EXTRA_TEXT) ?: "Lỗi kết nối Tor"
                    _state.value = TorState.Error(err)
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? TorService.LocalBinder
            torService = binder?.service
            isBound = torService != null
            startBootstrapPolling()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            torService = null
            isBound = false
        }
    }

    fun startTor() {
        prefs.torEnabled = true
        stallRetryCount = 0
        pollJob?.cancel()

        when (prefs.torMode) {
            TorMode.EMBEDDED -> startEmbeddedTor(usePort443Only = prefs.firewallMode, cleanCache = false)
            TorMode.EXTERNAL_PROXY -> startExternalTorProxy()
        }
    }

    fun stopTor() {
        prefs.torEnabled = false
        pollJob?.cancel()
        pollJob = null

        bridge.stop()
        clearWebViewProxy()
        stopEmbeddedServiceOnly()
        _state.value = TorState.Off
    }

    /**
     * Clears stale Tor consensus/certificate cache files (fixes 40% authority-key-cert stalls)
     * and restarts Tor cleanly.
     */
    fun resetTorCacheAndReconnect() {
        prefs.torEnabled = true
        stallRetryCount = 0
        pollJob?.cancel()
        bridge.stop()
        clearWebViewProxy()
        stopEmbeddedServiceOnly()

        scope.launch {
            _state.value = TorState.Starting("Đang làm mới dữ liệu chứng chỉ Tor…")
            clearTorDirectoryCache()
            delay(500L)
            if (prefs.torEnabled) {
                startEmbeddedTor(usePort443Only = prefs.firewallMode, cleanCache = false)
            }
        }
    }

    fun requestNewIdentity(onResult: (Boolean, String) -> Unit) {
        scope.launch {
            if (_state.value !is TorState.Connected) {
                onResult(false, "VPN TOR chưa kết nối.")
                return@launch
            }
            if (prefs.torMode == TorMode.EXTERNAL_PROXY) {
                onResult(true, "Đang dùng Proxy ngoài — hãy đổi mạch trong ứng dụng Orbot/Tor.")
                return@launch
            }
            val control = torService?.torControlConnection
            if (control != null) {
                runCatching {
                    control.signal("NEWNYM")
                }.onSuccess {
                    onResult(true, "Đã đổi mạch Tor (IP mới) thành công!")
                }.onFailure { e ->
                    onResult(false, "Lỗi đổi mạch Tor: ${e.message}")
                }
            } else {
                resetTorCacheAndReconnect()
                onResult(true, "Đang khởi động lại Tor để tạo mạch mới…")
            }
        }
    }

    private fun stopEmbeddedServiceOnly() {
        if (isBound) {
            runCatching { appContext.unbindService(serviceConnection) }
            isBound = false
        }
        torService = null

        runCatching {
            val stopIntent = Intent(appContext, TorService::class.java).apply {
                action = TorService.ACTION_STOP
            }
            appContext.startService(stopIntent)
            appContext.stopService(Intent(appContext, TorService::class.java))
        }
        unregisterStatusReceiver()
    }

    private fun startEmbeddedTor(usePort443Only: Boolean, cleanCache: Boolean) {
        _state.value = TorState.Starting(
            if (usePort443Only) {
                "Đang khởi chạy Tor (cổng 80/443, IPv4)…"
            } else {
                "Đang khởi chạy nhân Tor tích hợp…"
            }
        )

        if (cleanCache) {
            clearTorDirectoryCache()
        }

        writeOptimizedTorrc(usePort443Only)
        registerStatusReceiver()

        val intent = Intent(appContext, TorService::class.java).apply {
            action = TorService.ACTION_START
        }
        runCatching {
            appContext.startService(intent)
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.onFailure { e ->
            _state.value = TorState.Error("Không thể khởi động Tor: ${e.message}")
        }
    }

    /**
     * Writes an Android TV optimized torrc to prevent 40% (loading_keys / authority certs) hangs:
     * - Forces IPv4 (avoids broken IPv6 on TV routers)
     * - Uses microdescriptors + fast circuit timeout
     * - Optionally restricts to ports 80/443 (FascistFirewall) to bypass ISP/router filtering
     * - Leaves SOCKSPort / HTTPTunnelPort to TorService's torrc-defaults
     */
    private fun writeOptimizedTorrc(usePort443Only: Boolean) {
        runCatching {
            val torrc = TorService.getTorrc(appContext)
            torrc.parentFile?.mkdirs()

            val sb = StringBuilder()
            sb.appendLine("ClientOnly 1")
            sb.appendLine("ClientUseIPv4 1")
            sb.appendLine("ClientUseIPv6 0")
            sb.appendLine("UseMicrodescriptors 1")
            sb.appendLine("AvoidDiskWrites 1")
            sb.appendLine("ConnectionPadding 0")
            sb.appendLine("ReducedConnectionPadding 1")
            sb.appendLine("CircuitBuildTimeout 20")
            sb.appendLine("LearnCircuitBuildTimeout 0")
            sb.appendLine("FetchDirInfoEarly 1")
            sb.appendLine("FetchDirInfoExtraEarly 1")
            sb.appendLine("NumEntryGuards 3")
            sb.appendLine("KeepalivePeriod 60")
            if (usePort443Only) {
                sb.appendLine("FascistFirewall 1")
                sb.appendLine("ReachableAddresses *:80,*:443")
                sb.appendLine("ReachableORAddresses *:443")
                sb.appendLine("ReachableDirAddresses *:80,*:443")
            }
            torrc.writeText(sb.toString())
        }
    }

    private fun clearTorDirectoryCache() {
        runCatching {
            val torDir: File = TorService.getTorrc(appContext).parentFile ?: return
            torDir.listFiles()?.forEach { file ->
                val name = file.name
                if (name.startsWith("cached-") ||
                    name.startsWith("unverified-") ||
                    name == "state" ||
                    name == "lock"
                ) {
                    file.deleteRecursively()
                }
            }
            // Also clean app_torservice/data if TorService stores data in a subdirectory
            val dataDir = File(torDir, "data")
            if (dataDir.exists() && dataDir.isDirectory) {
                dataDir.listFiles()?.forEach { file ->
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

    private fun startBootstrapPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var lastProgress = -1
            var stuckSeconds = 0

            while (isActive && prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                val svc = torService
                if (svc != null) {
                    val bootstrapInfo = runCatching { svc.getInfo("status/bootstrap-phase") }.getOrNull()
                    if (!bootstrapInfo.isNullOrBlank()) {
                        val progress = Regex("PROGRESS=(\\d+)").find(bootstrapInfo)
                            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                        val summary = Regex("SUMMARY=\"([^\"]+)\"").find(bootstrapInfo)
                            ?.groupValues?.getOrNull(1) ?: "Đang thiết lập mạch Tor…"

                        if (progress >= 100 && svc.socksPort > 0) {
                            onEmbeddedTorReady()
                            break
                        } else if (progress > 0) {
                            _state.value = TorState.Bootstrapping(progress, translateBootstrapSummary(summary))
                        }

                        if (progress == lastProgress && progress < 100) {
                            stuckSeconds++
                        } else {
                            lastProgress = progress
                            stuckSeconds = 0
                        }

                        // Auto-recover if stuck at 40% (loading_keys) or any phase for >= 22 seconds
                        if (stuckSeconds >= 22) {
                            if (stallRetryCount < 2) {
                                stallRetryCount++
                                val nextPort443 = if (stallRetryCount == 1) !prefs.firewallMode else true
                                _state.value = TorState.Starting(
                                    "Kết nối bị chậm ở $progress%, đang xóa cache & thử lại (lần $stallRetryCount)…"
                                )
                                stopEmbeddedServiceOnly()
                                clearTorDirectoryCache()
                                delay(800L)
                                if (prefs.torEnabled) {
                                    startEmbeddedTor(usePort443Only = nextPort443, cleanCache = false)
                                }
                                break
                            } else {
                                _state.value = TorState.Error(
                                    "Mạng hiện tại có thể đang chặn kết nối Tor trực tiếp (dừng ở $progress%). " +
                                        "Hãy thử nhấn 'Xóa cache & Kết nối lại' hoặc dùng chế độ Proxy Tor/Orbot ngoài."
                                )
                                break
                            }
                        }
                    } else if (svc.socksPort > 0) {
                        onEmbeddedTorReady()
                        break
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun translateBootstrapSummary(raw: String): String {
        return when {
            raw.contains("authority", ignoreCase = true) || raw.contains("keys", ignoreCase = true) ->
                "Đang tải chứng chỉ máy chủ Tor…"
            raw.contains("networkstatus", ignoreCase = true) || raw.contains("consensus", ignoreCase = true) ->
                "Đang tải danh sách nút mạng Tor…"
            raw.contains("descriptors", ignoreCase = true) ->
                "Đang tải thông tin định tuyến Tor…"
            raw.contains("circuit", ignoreCase = true) ->
                "Đang xây dựng mạch mã hóa Tor…"
            raw.contains("handshake", ignoreCase = true) ->
                "Đang bắt tay mã hóa với nút Tor…"
            else -> raw
        }
    }

    private fun onEmbeddedTorReady() {
        scope.launch {
            val svc = torService
            val socksPort = svc?.socksPort?.takeIf { it > 0 } ?: 9050
            try {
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

        pollJob = scope.launch {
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
