package com.vntrinhduyet.tv.tor

import IPtProxy.Controller
import IPtProxy.IPtProxy
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.IBinder
import androidx.localbroadcastmanager.content.LocalBroadcastManager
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
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlin.math.abs

sealed class TorState {
    data object Off : TorState()
    data class Starting(val message: String = "Đang khởi động dịch vụ Tor…") : TorState()
    data class Bootstrapping(val progress: Int, val summary: String) : TorState()
    data class Connected(
        val socksPort: Int,
        val httpBridgePort: Int,
        val mode: TorMode,
        val isNativeHttpTunnel: Boolean = false
    ) : TorState()
    data class Error(val message: String) : TorState()
}

/**
 * Coordinates the embedded TorService (tor-android) via LocalBinder + LocalBroadcastManager,
 * or an external Tor/Orbot SOCKS5 proxy, routes WebView traffic through LocalHttpToSocksBridge,
 * and applies/clears WebView ProxyController rules.
 *
 * Strictly no-logging & safe lifecycle (never kills libtor.so mid-bootstrap).
 */
class TorVpnManager(
    context: Context,
    private val prefs: TorPrefs
) {
    private val appContext = context.applicationContext
    private val localBroadcast = LocalBroadcastManager.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridge = LocalHttpToSocksBridge()

    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state.asStateFlow()

    @Volatile
    private var torService: TorService? = null
    private var ptController: Controller? = null
    private var isSnowflakeRunning = false
    private var isBound = false
    private var receiverRegistered = false
    private var pollJob: Job? = null

    val activeHttpBridgePort: Int
        get() = (_state.value as? TorState.Connected)?.httpBridgePort ?: -1

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                TorService.ACTION_STATUS -> {
                    val status = intent.getStringExtra(TorService.EXTRA_STATUS) ?: return
                    when (status) {
                        TorService.STATUS_ON -> {
                            pollJob?.cancel()
                            onEmbeddedTorReady()
                        }
                        TorService.STATUS_STARTING -> {
                            if (_state.value !is TorState.Connected && _state.value !is TorState.Bootstrapping) {
                                _state.value = TorState.Bootstrapping(5, "Đang khởi tạo kết nối Tor…")
                            }
                        }
                        TorService.STATUS_STOPPING -> {
                            if (prefs.torEnabled && _state.value !is TorState.Connected) {
                                pollJob?.cancel()
                                _state.value = TorState.Error(
                                    "Dịch vụ Tor đã dừng. Hãy thử nhấn 'Xóa cache Tor & Kết nối lại'."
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
                    pollJob?.cancel()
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
            if (isBound) {
                startBootstrapPolling()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            torService = null
            isBound = false
        }
    }

    fun startTor() {
        prefs.torEnabled = true
        pollJob?.cancel()

        when (prefs.torMode) {
            TorMode.EMBEDDED -> startEmbeddedTor(usePort443Only = prefs.firewallMode)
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
     * Cleanly stops Tor, waits for TorService runLock release, clears Tor cache, and restarts.
     */
    fun resetTorCacheAndReconnect() {
        prefs.torEnabled = true
        pollJob?.cancel()
        bridge.stop()
        clearWebViewProxy()
        stopEmbeddedServiceOnly()

        pollJob = scope.launch {
            _state.value = TorState.Starting("Đang dừng Tor và làm mới bộ đệm chứng chỉ…")
            delay(2_500L)
            clearTorDirectoryCache()
            delay(400L)
            if (prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                startEmbeddedTor(usePort443Only = prefs.firewallMode)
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
                onResult(true, "Đang khởi tạo lại mạch Tor (IP mới)…")
            }
        }
    }

    private fun stopEmbeddedServiceOnly() {
        stopSnowflakeTransport()
        if (isBound) {
            runCatching { appContext.unbindService(serviceConnection) }
            isBound = false
        }
        torService = null
        runCatching {
            appContext.stopService(Intent(appContext, TorService::class.java))
        }
        unregisterStatusReceiver()
    }

    private fun startSnowflakeTransport(): Long {
        stopSnowflakeTransport()
        val stateDir = File(appContext.filesDir, "pt_state").apply { mkdirs() }.absolutePath
        val controller = IPtProxy.newController(stateDir, false, false, "ERROR", null).apply {
            snowflakeIceServers = SNOWFLAKE_ICE_SERVERS
            snowflakeBrokerUrl = SNOWFLAKE_BROKER_URL
            snowflakeFrontDomains = SNOWFLAKE_FRONTS
            snowflakeMaxPeers = 2L
        }
        controller.start(IPtProxy.Snowflake, "")
        ptController = controller
        isSnowflakeRunning = true
        return controller.port(IPtProxy.Snowflake)
    }

    private fun stopSnowflakeTransport() {
        if (isSnowflakeRunning) {
            runCatching { ptController?.stop(IPtProxy.Snowflake) }
            isSnowflakeRunning = false
        }
        ptController = null
    }

    private fun startEmbeddedTor(usePort443Only: Boolean) {
        val useSnowflake = prefs.snowflakeBridge
        _state.value = TorState.Starting(
            when {
                useSnowflake -> "Đang khởi chạy cầu nối Snowflake & Tor…"
                usePort443Only -> "Đang khởi chạy Tor (cổng 80/443, IPv4)…"
                else -> "Đang khởi chạy nhân Tor tích hợp…"
            }
        )

        // Check device clock skew asynchronously so it NEVER delays TorService startup
        scope.launch {
            val skewMinutes = checkClockSkewMinutes()
            if (skewMinutes != null && abs(skewMinutes) > 15L &&
                prefs.torEnabled && _state.value !is TorState.Connected
            ) {
                val skewDesc = formatSkewDuration(abs(skewMinutes))
                pollJob?.cancel()
                stopEmbeddedServiceOnly()
                _state.value = TorState.Error(
                    "Đồng hồ TV đang bị lệch $skewDesc so với giờ thực tế! " +
                        "Mạng Tor bắt buộc ngày giờ chính xác mới xác thực được chứng chỉ. " +
                        "Hãy vào Cài đặt TV → Hệ thống → Ngày & Giờ → bật 'Ngày giờ tự động' rồi bật lại Tor."
                )
            }
        }

        pollJob = scope.launch {
            var snowflakePort = 0L
            if (useSnowflake) {
                snowflakePort = runCatching { startSnowflakeTransport() }.getOrElse { err ->
                    _state.value = TorState.Error("Không thể khởi chạy cầu nối Snowflake: ${err.message}")
                    return@launch
                }
            }

            writeOptimizedTorrc(usePort443Only, snowflakePort)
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
    }

    /**
     * Checks device clock against real internet time via HTTP Date header.
     * Tor cryptographically rejects consensus documents when device clock skew exceeds ~2 hours.
     */
    private fun checkClockSkewMinutes(): Long? {
        return runCatching {
            val conn = (URL("https://clients3.google.com/generate_204").openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 4_000
                readTimeout = 4_000
                useCaches = false
            }
            try {
                val serverDateMs = conn.date
                if (serverDateMs <= 0L) return null
                (System.currentTimeMillis() - serverDateMs) / 60_000L
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun formatSkewDuration(minutes: Long): String {
        return when {
            minutes >= 1440L -> "${minutes / 1440L} ngày"
            minutes >= 60L -> "${minutes / 60L} giờ"
            else -> "$minutes phút"
        }
    }

    /**
     * Minimal, 100% Tor 0.4.9-valid, low-RAM torrc:
     * - Caps queue memory (MaxMemInQueues 64 MB) for low-RAM Google TV
     * - Forces IPv4 to avoid broken IPv6 on TV routers
     * - Supports Snowflake pluggable transport bridge via IPtProxy when enabled
     * - Uses ONLY `FascistFirewall 1` when firewallMode is enabled (never combined with bridges/ReachableAddresses)
     */
    private fun writeOptimizedTorrc(usePort443Only: Boolean, snowflakePort: Long = 0L) {
        runCatching {
            val torrc = TorService.getTorrc(appContext)
            torrc.parentFile?.mkdirs()

            val sb = StringBuilder()
            sb.appendLine("ClientUseIPv4 1")
            sb.appendLine("ClientUseIPv6 0")
            sb.appendLine("MaxMemInQueues 64 MB")
            sb.appendLine("AvoidDiskWrites 1")
            if (snowflakePort > 0L) {
                sb.appendLine("UseBridges 1")
                sb.appendLine("ClientTransportPlugin snowflake socks5 127.0.0.1:$snowflakePort")
                sb.appendLine(
                    "Bridge snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
                        "fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
                        "url=$SNOWFLAKE_BROKER_URL fronts=$SNOWFLAKE_FRONTS " +
                        "ice=$SNOWFLAKE_ICE_SERVERS utls-imitate=hellorandomizedalpn"
                )
                sb.appendLine(
                    "Bridge snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA " +
                        "fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA " +
                        "url=$SNOWFLAKE_BROKER_URL fronts=$SNOWFLAKE_FRONTS " +
                        "ice=$SNOWFLAKE_ICE_SERVERS utls-imitate=hellorandomizedalpn"
                )
            } else if (usePort443Only) {
                sb.appendLine("FascistFirewall 1")
            }
            torrc.writeText(sb.toString())
        }
    }

    private fun clearTorDirectoryCache() {
        runCatching {
            val torDataDir: File? = TorService.getTorrc(appContext).parentFile
            val torCacheDir = File(appContext.cacheDir, "TorService")
            listOfNotNull(torDataDir, torCacheDir).forEach { dir ->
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

    private fun startBootstrapPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var elapsedSec = 0
            while (isActive && prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                if (_state.value is TorState.Connected) break

                val svc = torService
                if (svc != null) {
                    val circuitReady = runCatching { svc.getInfo("status/circuit-established") }
                        .getOrNull()?.trim() == "1"

                    if (circuitReady && svc.socksPort > 0) {
                        onEmbeddedTorReady()
                        break
                    }

                    val bootstrapInfo = runCatching { svc.getInfo("status/bootstrap-phase") }.getOrNull()
                    if (!bootstrapInfo.isNullOrBlank()) {
                        val progress = Regex("PROGRESS=(\\d+)").find(bootstrapInfo)
                            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                        val summary = Regex("SUMMARY=\"([^\"]+)\"").find(bootstrapInfo)
                            ?.groupValues?.getOrNull(1) ?: "Đang thiết lập mạch Tor…"
                        val warning = Regex("WARNING=\"([^\"]+)\"").find(bootstrapInfo)
                            ?.groupValues?.getOrNull(1)

                        if (progress >= 100 && svc.socksPort > 0) {
                            onEmbeddedTorReady()
                            break
                        } else if (progress > 0) {
                            val translated = translateBootstrapSummary(summary)
                            val detail = if (!warning.isNullOrBlank()) "$translated ($warning)" else translated
                            _state.value = TorState.Bootstrapping(progress, detail)
                        }
                    }
                }

                delay(1_200L)
                elapsedSec++

                if (elapsedSec >= 100) {
                    val curProgress = (_state.value as? TorState.Bootstrapping)?.progress ?: 0
                    _state.value = TorState.Error(
                        "Kết nối Tor quá thời gian (đang ở $curProgress%). Mạng hiện tại có thể đang chặn Tor trực tiếp — hãy thử bật 'Chế độ vượt tường lửa' hoặc dùng Proxy Tor/Orbot ngoài."
                    )
                    break
                }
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
        if (_state.value is TorState.Connected) return
        scope.launch {
            val svc = torService
            val socksPort = svc?.socksPort?.takeIf { it > 0 } ?: 9050
            val nativeHttpPort = svc?.httpTunnelPort?.takeIf { it > 0 }
            try {
                // Prefer Tor's native C HTTPTunnelPort directly (zero Java relay threads, zero GC churn!)
                val targetHttpPort: Int
                val usingNativeTunnel: Boolean
                if (nativeHttpPort != null) {
                    bridge.stop()
                    targetHttpPort = nativeHttpPort
                    usingNativeTunnel = true
                } else {
                    targetHttpPort = bridge.start("127.0.0.1", socksPort)
                    usingNativeTunnel = false
                }
                applyWebViewProxy("127.0.0.1", targetHttpPort)
                _state.value = TorState.Connected(
                    socksPort = socksPort,
                    httpBridgePort = targetHttpPort,
                    mode = TorMode.EMBEDDED,
                    isNativeHttpTunnel = usingNativeTunnel
                )
            } catch (e: Exception) {
                _state.value = TorState.Error("Lỗi thiết lập proxy Tor: ${e.message}")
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
        localBroadcast.registerReceiver(statusReceiver, filter)
        receiverRegistered = true
    }

    private fun unregisterStatusReceiver() {
        if (!receiverRegistered) return
        runCatching { localBroadcast.unregisterReceiver(statusReceiver) }
        receiverRegistered = false
    }

    fun release() {
        stopTor()
        scope.cancel()
    }

    companion object {
        private const val SNOWFLAKE_BROKER_URL = "https://1098762253.rsc.cdn77.org/"
        private const val SNOWFLAKE_FRONTS = "www.cdn77.com,www.phpmyadmin.net"
        private const val SNOWFLAKE_ICE_SERVERS =
            "stun:stun.l.google.com:19302,stun:stun.antisip.com:3478,stun:stun.bluesip.net:3478," +
                "stun:stun.dus.net:3478,stun:stun.epygi.com:3478,stun:stun.sonetel.com:3478," +
                "stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.voys.nl:3478"
    }
}
