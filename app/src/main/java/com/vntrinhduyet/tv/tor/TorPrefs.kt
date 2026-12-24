package com.vntrinhduyet.tv.tor

import android.content.Context
import android.content.SharedPreferences

enum class TorMode {
    EMBEDDED,
    EXTERNAL_PROXY
}

class TorPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("vn_trinh_duyet_prefs", Context.MODE_PRIVATE)

    var torEnabled: Boolean
        get() = prefs.getBoolean(KEY_TOR_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_TOR_ENABLED, value).apply()

    var autoStartTor: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START_TOR, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START_TOR, value).apply()

    /** Restrict Tor to standard HTTP/HTTPS ports 80 & 443 (FascistFirewall 1) if ISP blocks default Tor ports */
    var firewallMode: Boolean
        get() = prefs.getBoolean(KEY_FIREWALL_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_FIREWALL_MODE, value).apply()

    var torMode: TorMode
        get() {
            val name = prefs.getString(KEY_TOR_MODE, TorMode.EMBEDDED.name)
            return runCatching { TorMode.valueOf(name ?: TorMode.EMBEDDED.name) }
                .getOrDefault(TorMode.EMBEDDED)
        }
        set(value) = prefs.edit().putString(KEY_TOR_MODE, value.name).apply()

    var externalHost: String
        get() = prefs.getString(KEY_EXTERNAL_HOST, "127.0.0.1") ?: "127.0.0.1"
        set(value) = prefs.edit().putString(KEY_EXTERNAL_HOST, value.trim().ifEmpty { "127.0.0.1" }).apply()

    var externalSocksPort: Int
        get() = prefs.getInt(KEY_EXTERNAL_SOCKS_PORT, 9050)
        set(value) = prefs.edit().putInt(KEY_EXTERNAL_SOCKS_PORT, value.coerceIn(1, 65535)).apply()

    var homeUrl: String
        get() = prefs.getString(KEY_HOME_URL, DEFAULT_HOME_URL) ?: DEFAULT_HOME_URL
        set(value) = prefs.edit().putString(KEY_HOME_URL, value.trim().ifEmpty { DEFAULT_HOME_URL }).apply()

    /** 1 = Chậm, 2 = Bình thường, 3 = Nhanh */
    var cursorSpeed: Int
        get() = prefs.getInt(KEY_CURSOR_SPEED, 2).coerceIn(1, 3)
        set(value) = prefs.edit().putInt(KEY_CURSOR_SPEED, value.coerceIn(1, 3)).apply()

    var desktopMode: Boolean
        get() = prefs.getBoolean(KEY_DESKTOP_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DESKTOP_MODE, value).apply()

    /** Lightweight GPU/DOM boost for smooth movie & YouTube playback on low-spec Google TV */
    var videoBoostMode: Boolean
        get() = prefs.getBoolean(KEY_VIDEO_BOOST, true)
        set(value) = prefs.edit().putBoolean(KEY_VIDEO_BOOST, value).apply()

    /** Prefer hardware-decoded H.264 by disabling software-decoded AV1/VP9 in WebView */
    var forceH264: Boolean
        get() = prefs.getBoolean(KEY_FORCE_H264, true)
        set(value) = prefs.edit().putBoolean(KEY_FORCE_H264, value).apply()

    /** Cap devicePixelRatio=1 and reject 50/60fps streams for butter-smooth 720p30 on weak TVs */
    var lowSpec720pMode: Boolean
        get() = prefs.getBoolean(KEY_LOW_SPEC_720P, true)
        set(value) = prefs.edit().putBoolean(KEY_LOW_SPEC_720P, value).apply()

    /** Block common ad & tracker domains to save RAM/CPU on low-spec Google TV */
    var adBlockEnabled: Boolean
        get() = prefs.getBoolean(KEY_AD_BLOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_AD_BLOCK, value).apply()

    /** Use Snowflake pluggable transport bridge (IPtProxy) to bypass ISP Tor blocks */
    var snowflakeBridge: Boolean
        get() = prefs.getBoolean(KEY_SNOWFLAKE_BRIDGE, false)
        set(value) = prefs.edit().putBoolean(KEY_SNOWFLAKE_BRIDGE, value).apply()

    /** Auto-hide toolbar & bookmarks bar in cursor mode for maximum TV screen space */
    var autoHideToolbar: Boolean
        get() = prefs.getBoolean(KEY_AUTO_HIDE_TOOLBAR, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_HIDE_TOOLBAR, value).apply()

    /** Route ExoPlayer streams through Tor when Tor is active (false = direct for max movie speed) */
    var exoPlayerViaTor: Boolean
        get() = prefs.getBoolean(KEY_EXO_VIA_TOR, false)
        set(value) = prefs.edit().putBoolean(KEY_EXO_VIA_TOR, value).apply()

    companion object {
        const val DEFAULT_HOME_URL = "https://duckduckgo.com"
        const val TOR_CHECK_URL = "https://check.torproject.org"

        private const val KEY_TOR_ENABLED = "tor_enabled"
        private const val KEY_AUTO_START_TOR = "auto_start_tor"
        private const val KEY_FIREWALL_MODE = "firewall_mode_v2"
        private const val KEY_TOR_MODE = "tor_mode"
        private const val KEY_EXTERNAL_HOST = "external_host"
        private const val KEY_EXTERNAL_SOCKS_PORT = "external_socks_port"
        private const val KEY_HOME_URL = "home_url"
        private const val KEY_CURSOR_SPEED = "cursor_speed"
        private const val KEY_DESKTOP_MODE = "desktop_mode_v2"
        private const val KEY_VIDEO_BOOST = "video_boost_mode"
        private const val KEY_FORCE_H264 = "force_h264_mode"
        private const val KEY_LOW_SPEC_720P = "low_spec_720p_mode"
        private const val KEY_AD_BLOCK = "ad_block_enabled"
        private const val KEY_SNOWFLAKE_BRIDGE = "snowflake_bridge_enabled"
        private const val KEY_AUTO_HIDE_TOOLBAR = "auto_hide_toolbar"
        private const val KEY_EXO_VIA_TOR = "exo_player_via_tor"
    }
}
