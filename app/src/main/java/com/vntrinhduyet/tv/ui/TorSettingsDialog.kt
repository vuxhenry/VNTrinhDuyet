package com.vntrinhduyet.tv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.Window
import android.widget.Toast
import com.vntrinhduyet.tv.R
import com.vntrinhduyet.tv.databinding.DialogTorSettingsBinding
import com.vntrinhduyet.tv.ota.OtaUpdateManager
import com.vntrinhduyet.tv.tor.TorMode
import com.vntrinhduyet.tv.tor.TorPrefs
import com.vntrinhduyet.tv.tor.TorState
import com.vntrinhduyet.tv.tor.TorVpnManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * TV D-pad navigable dialog for configuring Tor VPN, Virtual Cursor speed, and browser options.
 * Features high-contrast gold focus ring + subtle focus scale feedback for effortless TV remote navigation.
 */
class TorSettingsDialog(
    context: Context,
    private val prefs: TorPrefs,
    private val torManager: TorVpnManager,
    private val onCursorSpeedChanged: (Int) -> Unit,
    private val onDesktopModeChanged: (Boolean) -> Unit,
    private val onOpenUrl: (String) -> Unit,
    private val onClearBrowsingData: () -> Unit,
    private val onCheckOtaUpdate: () -> Unit
) : Dialog(context, R.style.Theme_VNTrinhDuyetTV_Dialog) {

    private lateinit var binding: DialogTorSettingsBinding
    private var uiScope: CoroutineScope? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        binding = DialogTorSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = context.resources.displayMetrics
            val targetWidth = minOf((680 * dm.density).toInt(), (dm.widthPixels * 0.90f).toInt())
            setLayout(targetWidth, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        setupControls()
        syncPreferencesToUi()
        observeTorState()

        binding.cardTorToggle.requestFocus()
    }

    private fun setupControls() {
        binding.btnCloseSettings.setOnClickListener { dismiss() }

        // Master Tor VPN On/Off Toggle
        binding.cardTorToggle.setOnClickListener {
            val shouldEnable = !binding.switchTorVpn.isChecked
            binding.switchTorVpn.isChecked = shouldEnable
            if (shouldEnable) {
                torManager.startTor()
            } else {
                torManager.stopTor()
            }
        }

        // Tor Mode: Embedded vs External Proxy
        binding.btnModeEmbedded.setOnClickListener {
            selectTorMode(TorMode.EMBEDDED)
        }
        binding.btnModeExternal.setOnClickListener {
            selectTorMode(TorMode.EXTERNAL_PROXY)
        }

        binding.btnSaveExternalProxy.setOnClickListener {
            val host = binding.etExternalHost.text.toString().trim().ifEmpty { "127.0.0.1" }
            val port = binding.etExternalPort.text.toString().trim().toIntOrNull() ?: 9050
            prefs.externalHost = host
            prefs.externalSocksPort = port
            Toast.makeText(context, "Đã lưu Proxy: $host:$port", Toast.LENGTH_SHORT).show()
            if (prefs.torEnabled && prefs.torMode == TorMode.EXTERNAL_PROXY) {
                torManager.startTor()
            }
        }

        // Snowflake bridge mode (IPtProxy)
        binding.cardSnowflakeBridge.setOnClickListener {
            val next = !prefs.snowflakeBridge
            prefs.snowflakeBridge = next
            binding.switchSnowflakeBridge.isChecked = next
            if (prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                torManager.resetTorCacheAndReconnect()
            }
        }

        // Firewall bypass mode (ports 80/443 + IPv4)
        binding.cardFirewallMode.setOnClickListener {
            val next = !prefs.firewallMode
            prefs.firewallMode = next
            binding.switchFirewallMode.isChecked = next
            if (prefs.torEnabled && prefs.torMode == TorMode.EMBEDDED) {
                torManager.resetTorCacheAndReconnect()
            }
        }

        // Clear Tor Cache & Reconnect
        binding.btnResetTorCache.setOnClickListener {
            torManager.resetTorCacheAndReconnect()
            Toast.makeText(context, "Đang xóa cache Tor và kết nối lại…", Toast.LENGTH_SHORT).show()
        }

        // New Tor Identity
        binding.btnNewIdentity.setOnClickListener {
            torManager.requestNewIdentity { _, msg ->
                binding.root.post {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Test Tor Connection
        binding.btnTestTor.setOnClickListener {
            onOpenUrl(TorPrefs.TOR_CHECK_URL)
            dismiss()
        }

        // Auto start Tor
        binding.cardAutoStartTor.setOnClickListener {
            val next = !prefs.autoStartTor
            prefs.autoStartTor = next
            binding.switchAutoStartTor.isChecked = next
        }

        // Cursor Speed
        binding.btnSpeedSlow.setOnClickListener { setCursorSpeed(1) }
        binding.btnSpeedNormal.setOnClickListener { setCursorSpeed(2) }
        binding.btnSpeedFast.setOnClickListener { setCursorSpeed(3) }

        // Force H.264 hardware decoding
        binding.cardForceH264.setOnClickListener {
            val next = !prefs.forceH264
            prefs.forceH264 = next
            binding.switchForceH264.isChecked = next
            Toast.makeText(
                context,
                if (next) "Đã bật ưu tiên giải mã H.264 phần cứng (tải lại trang để áp dụng)."
                else "Đã tắt ép H.264 (dùng codec mặc định).",
                Toast.LENGTH_SHORT
            ).show()
        }

        // Lightweight AdBlock
        binding.cardAdBlock.setOnClickListener {
            val next = !prefs.adBlockEnabled
            prefs.adBlockEnabled = next
            binding.switchAdBlock.isChecked = next
            Toast.makeText(
                context,
                if (next) "Đã bật chặn quảng cáo & tracker nhẹ." else "Đã tắt chặn quảng cáo.",
                Toast.LENGTH_SHORT
            ).show()
        }

        // Low-spec 720p30 TV mode
        binding.cardLowSpec720p.setOnClickListener {
            val next = !prefs.lowSpec720pMode
            prefs.lowSpec720pMode = next
            binding.switchLowSpec720p.isChecked = next
            Toast.makeText(
                context,
                if (next) "Đã bật chế độ TV siêu yếu 720p30 (tải lại trang để áp dụng)."
                else "Đã tắt giới hạn 720p30.",
                Toast.LENGTH_SHORT
            ).show()
        }

        // Auto-hide Toolbar
        binding.cardAutoHideToolbar.setOnClickListener {
            val next = !prefs.autoHideToolbar
            prefs.autoHideToolbar = next
            binding.switchAutoHideToolbar.isChecked = next
        }

        // ExoPlayer via Tor
        binding.cardExoViaTor.setOnClickListener {
            val next = !prefs.exoPlayerViaTor
            prefs.exoPlayerViaTor = next
            binding.switchExoViaTor.isChecked = next
        }

        // Desktop Mode
        binding.cardDesktopMode.setOnClickListener {
            val next = !prefs.desktopMode
            prefs.desktopMode = next
            binding.switchDesktopMode.isChecked = next
            onDesktopModeChanged(next)
        }

        // Clear Browsing Data
        binding.btnClearData.setOnClickListener {
            onClearBrowsingData()
            Toast.makeText(context, "Đã xóa toàn bộ dữ liệu duyệt web & phiên làm việc.", Toast.LENGTH_SHORT).show()
        }

        // OTA Update Check
        binding.tvAppVersion.text =
            "Phiên bản hiện tại: v${OtaUpdateManager.getCurrentVersionName(context)} (OTA: MyApps)"
        binding.btnCheckOtaUpdate.setOnClickListener {
            dismiss()
            onCheckOtaUpdate()
        }
    }

    private fun selectTorMode(mode: TorMode) {
        if (prefs.torMode == mode) return
        prefs.torMode = mode
        updateModeButtons(mode)
        if (prefs.torEnabled) {
            torManager.stopTor()
            torManager.startTor()
        }
    }

    private fun setCursorSpeed(level: Int) {
        prefs.cursorSpeed = level
        updateSpeedButtons(level)
        onCursorSpeedChanged(level)
    }

    private fun syncPreferencesToUi() {
        binding.switchTorVpn.isChecked = prefs.torEnabled || torManager.state.value !is TorState.Off
        binding.switchSnowflakeBridge.isChecked = prefs.snowflakeBridge
        binding.switchFirewallMode.isChecked = prefs.firewallMode
        binding.switchAutoStartTor.isChecked = prefs.autoStartTor
        binding.switchForceH264.isChecked = prefs.forceH264
        binding.switchLowSpec720p.isChecked = prefs.lowSpec720pMode
        binding.switchAdBlock.isChecked = prefs.adBlockEnabled
        binding.switchAutoHideToolbar.isChecked = prefs.autoHideToolbar
        binding.switchExoViaTor.isChecked = prefs.exoPlayerViaTor
        binding.switchDesktopMode.isChecked = prefs.desktopMode
        binding.etExternalHost.setText(prefs.externalHost)
        binding.etExternalPort.setText(prefs.externalSocksPort.toString())
        updateModeButtons(prefs.torMode)
        updateSpeedButtons(prefs.cursorSpeed)
    }

    private fun updateModeButtons(mode: TorMode) {
        binding.btnModeEmbedded.isSelected = (mode == TorMode.EMBEDDED)
        binding.btnModeExternal.isSelected = (mode == TorMode.EXTERNAL_PROXY)
        binding.layoutExternalProxy.visibility =
            if (mode == TorMode.EXTERNAL_PROXY) View.VISIBLE else View.GONE
    }

    private fun updateSpeedButtons(level: Int) {
        binding.btnSpeedSlow.isSelected = (level == 1)
        binding.btnSpeedNormal.isSelected = (level == 2)
        binding.btnSpeedFast.isSelected = (level == 3)
    }

    private fun observeTorState() {
        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { scope ->
            scope.launch {
                torManager.state.collectLatest { state ->
                    renderTorState(state)
                }
            }
        }
    }

    private fun renderTorState(state: TorState) {
        when (state) {
            is TorState.Off -> {
                binding.switchTorVpn.isChecked = false
                binding.tvDialogTorBadge.text = "TOR: TẮT"
                binding.tvDialogTorBadge.setTextColor(Color.parseColor("#94A3B8"))
                binding.progressTorBootstrap.visibility = View.GONE
                binding.tvTorStateDetail.text = "Trạng thái: Đã tắt (đang dùng kết nối trực tiếp)"
            }
            is TorState.Starting -> {
                binding.switchTorVpn.isChecked = true
                binding.tvDialogTorBadge.text = "TOR: ĐANG BẬT…"
                binding.tvDialogTorBadge.setTextColor(Color.parseColor("#F59E0B"))
                binding.progressTorBootstrap.visibility = View.VISIBLE
                binding.progressTorBootstrap.isIndeterminate = true
                binding.tvTorStateDetail.text = state.message
            }
            is TorState.Bootstrapping -> {
                binding.switchTorVpn.isChecked = true
                binding.tvDialogTorBadge.text = "TOR: ${state.progress}%"
                binding.tvDialogTorBadge.setTextColor(Color.parseColor("#F59E0B"))
                binding.progressTorBootstrap.visibility = View.VISIBLE
                binding.progressTorBootstrap.isIndeterminate = false
                binding.progressTorBootstrap.progress = state.progress
                binding.tvTorStateDetail.text = "Đang kết nối (${state.progress}%): ${state.summary}"
            }
            is TorState.Connected -> {
                binding.switchTorVpn.isChecked = true
                binding.tvDialogTorBadge.text = "TOR: ĐÃ BẬT"
                binding.tvDialogTorBadge.setTextColor(Color.parseColor("#22C55E"))
                binding.progressTorBootstrap.visibility = View.GONE
                val modeName = if (state.mode == TorMode.EMBEDDED) {
                    if (state.isNativeHttpTunnel) "Tor tích hợp (Native C Tunnel)" else "Tor tích hợp"
                } else {
                    "Proxy ngoài"
                }
                binding.tvTorStateDetail.text =
                    "Đã kết nối ($modeName) • HTTP Tunnel: ${state.httpBridgePort}"
            }
            is TorState.Error -> {
                binding.switchTorVpn.isChecked = false
                binding.tvDialogTorBadge.text = "TOR: LỖI"
                binding.tvDialogTorBadge.setTextColor(Color.parseColor("#EF4444"))
                binding.progressTorBootstrap.visibility = View.GONE
                binding.tvTorStateDetail.text = "Lỗi: ${state.message}"
            }
        }
    }

    override fun dismiss() {
        uiScope?.cancel()
        uiScope = null
        super.dismiss()
    }
}
