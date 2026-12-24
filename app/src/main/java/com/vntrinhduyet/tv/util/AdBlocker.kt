package com.vntrinhduyet.tv.util

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Ultra-fast O(1) ad & tracker blocker for WebView.shouldInterceptRequest.
 * Cuts RAM usage and prevents ad scripts from causing video frame drops on low-spec Google TV.
 */
object AdBlocker {

    private val blockedHosts = hashSetOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "google-analytics.com",
        "googletagmanager.com",
        "googletagservices.com",
        "ads.youtube.com",
        "adclick.g.doubleclick.net",
        "facebook.net",
        "connect.facebook.net",
        "an.facebook.com",
        "pixel.facebook.com",
        "ads-twitter.com",
        "analytics.tiktok.com",
        "taboola.com",
        "outbrain.com",
        "mgid.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "exoclick.com",
        "exosrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "adsterra.com",
        "highperformanceformat.com",
        "effectivegatecpm.com",
        "onclickperformance.com",
        "adnxs.com",
        "criteo.com",
        "criteo.net",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "casalemedia.com",
        "amazon-adsystem.com",
        "scorecardresearch.com",
        "quantserve.com",
        "hotjar.com",
        "clarity.ms",
        "mc.yandex.ru",
        "admicro.vn",
        "vcmedia.vn",
        "ants.vn",
        "eclick.vn",
        "blueseed.tv",
        "adnetwork.vn",
        "novanet.vn",
        "ureach.vn",
        "histats.com",
        "statcounter.com"
    )

    fun isAdUrl(uri: Uri?): Boolean {
        return isAdHost(uri?.host)
    }

    fun isAdHost(rawHost: String?): Boolean {
        val host = rawHost?.lowercase(Locale.ROOT) ?: return false
        if (blockedHosts.contains(host)) return true

        // Walk parent domain suffixes (e.g. a.b.doubleclick.net -> b.doubleclick.net -> doubleclick.net)
        var dotIndex = host.indexOf('.')
        while (dotIndex > 0 && dotIndex < host.length - 1) {
            val parent = host.substring(dotIndex + 1)
            if (blockedHosts.contains(parent)) return true
            dotIndex = host.indexOf('.', dotIndex + 1)
        }
        return false
    }

    fun emptyResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0))
        )
    }
}
