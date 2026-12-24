package com.vntrinhduyet.tv.util

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.Locale

enum class StreamVerdict {
    MOVIE_MASTER,
    MOVIE,
    SHORT_AD,
    UNKNOWN
}

sealed class HlsProbeResult {
    data object MasterPlaylist : HlsProbeResult()
    data object LiveStream : HlsProbeResult()
    data class MediaPlaylist(val totalDurationSeconds: Double) : HlsProbeResult()
    data object Unknown : HlsProbeResult()
}

/**
 * Identifies real movie/episode streams (.m3u8 / .mp4) and filters out pre-roll ads (e.g. 5s-30s
 * commercials) using URL heuristics + lightweight HLS playlist duration / MP4 Content-Length probing.
 */
object VideoStreamDetector {

    const val MIN_MOVIE_DURATION_SECONDS = 45.0
    const val MIN_MOVIE_DURATION_MS = 45_000L
    const val MIN_MP4_MOVIE_BYTES = 5L * 1024L * 1024L // 5 MB

    private val adKeywords = listOf(
        "/ads/",
        "/ad/",
        "/adv/",
        "/advert",
        "/adserver",
        "/adsystem",
        "preroll",
        "pre-roll",
        "pre_roll",
        "midroll",
        "mid-roll",
        "postroll",
        "post-roll",
        "/vast",
        "/vpaid",
        "ima3",
        "/tvc/",
        "/tvc-",
        "/tvc_",
        "_tvc.",
        "-tvc.",
        "quangcao",
        "quang-cao",
        "quang_cao",
        "/promo/",
        "commercial",
        "sponsor",
        "/banner/",
        "intro_ad",
        "ad_video",
        "advideo",
        "ad-video",
        "/bumper/",
        "preview",
        "thumb",
        "teaser",
        "trailer"
    )

    private val extInfRegex = Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)

    /**
     * Fast synchronous check for `WebViewClient.shouldInterceptRequest`.
     * Returns true if the URL looks like a candidate movie stream (.m3u8 or .mp4) and NOT an ad.
     */
    fun isCandidateVideoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val isHls = lower.contains(".m3u8")
        val isMp4 = lower.contains(".mp4")
        if (!isHls && !isMp4) return false

        // Ignore YouTube adaptive split streams (separate audio/video)
        if (lower.contains("googlevideo.com/videoplayback")) return false

        // Ignore obvious non-video assets whose query strings happen to mention .mp4/.m3u8
        val path = runCatching { URI(url).path?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        if (path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".vtt") ||
            path.endsWith(".srt") || path.endsWith(".js") || path.endsWith(".css") ||
            path.endsWith(".ts") || path.endsWith(".m4s")
        ) {
            return false
        }

        return !isLikelyAdUrl(url)
    }

    /**
     * Checks if a video URL belongs to an ad domain or contains pre-roll/ad path markers.
     */
    fun isLikelyAdUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()
        if (AdBlocker.isAdHost(host)) return true

        val lower = url.lowercase(Locale.ROOT)
        return adKeywords.any { lower.contains(it) }
    }

    /**
     * Parses an HLS (.m3u8) playlist body to distinguish master playlists, live streams,
     * full movies, and short pre-roll ad playlists.
     */
    fun parseHlsPlaylist(playlistText: String): HlsProbeResult {
        if (playlistText.isBlank()) return HlsProbeResult.Unknown
        if (playlistText.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            return HlsProbeResult.MasterPlaylist
        }
        var totalDuration = 0.0
        var segmentCount = 0
        extInfRegex.findAll(playlistText).forEach { match ->
            val sec = match.groupValues.getOrNull(1)?.toDoubleOrNull()
            if (sec != null && sec > 0.0) {
                totalDuration += sec
                segmentCount++
            }
        }
        if (segmentCount > 0) {
            val hasEndList = playlistText.contains("#EXT-X-ENDLIST", ignoreCase = true)
            val hasMediaSeq = playlistText.contains("#EXT-X-MEDIA-SEQUENCE", ignoreCase = true)
            if (!hasEndList && hasMediaSeq && totalDuration < MIN_MOVIE_DURATION_SECONDS) {
                // Live HLS sliding window playlists typically only list 3-6 segments (~15-30s) with no ENDLIST
                return HlsProbeResult.LiveStream
            }
            return HlsProbeResult.MediaPlaylist(totalDuration)
        }
        return HlsProbeResult.Unknown
    }

    /**
     * Probes the candidate stream over the network (call on Dispatchers.IO!) to detect whether it
     * is a full movie or a short pre-roll ad (e.g. 5s-30s commercial).
     */
    fun probeStream(
        url: String,
        referer: String?,
        userAgent: String?,
        cookie: String?,
        torHttpProxyPort: Int = -1
    ): StreamVerdict {
        if (isLikelyAdUrl(url)) return StreamVerdict.SHORT_AD
        val lower = url.lowercase(Locale.ROOT)
        return if (lower.contains(".m3u8")) {
            probeHlsStream(url, referer, userAgent, cookie, torHttpProxyPort)
        } else {
            probeMp4Stream(url, referer, userAgent, cookie, torHttpProxyPort)
        }
    }

    private fun openConnection(
        url: String,
        method: String,
        referer: String?,
        userAgent: String?,
        cookie: String?,
        torHttpProxyPort: Int
    ): HttpURLConnection {
        val target = URL(url)
        val conn = if (torHttpProxyPort > 0) {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", torHttpProxyPort))
            target.openConnection(proxy) as HttpURLConnection
        } else {
            target.openConnection() as HttpURLConnection
        }
        return conn.apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            instanceFollowRedirects = true
            useCaches = false
            if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
        }
    }

    private fun probeHlsStream(
        url: String,
        referer: String?,
        userAgent: String?,
        cookie: String?,
        torHttpProxyPort: Int
    ): StreamVerdict {
        return runCatching {
            val conn = openConnection(url, "GET", referer, userAgent, cookie, torHttpProxyPort)
            try {
                if (conn.responseCode !in 200..299) return StreamVerdict.UNKNOWN
                val maxBytes = 512 * 1024
                val text = conn.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(8192)
                    val sb = StringBuilder()
                    var total = 0
                    while (total < maxBytes) {
                        val read = reader.read(buf)
                        if (read <= 0) break
                        sb.append(buf, 0, read)
                        total += read
                    }
                    sb.toString()
                }
                when (val parsed = parseHlsPlaylist(text)) {
                    is HlsProbeResult.MasterPlaylist -> StreamVerdict.MOVIE_MASTER
                    is HlsProbeResult.LiveStream -> StreamVerdict.MOVIE
                    is HlsProbeResult.MediaPlaylist -> {
                        if (parsed.totalDurationSeconds >= MIN_MOVIE_DURATION_SECONDS) {
                            StreamVerdict.MOVIE
                        } else {
                            StreamVerdict.SHORT_AD
                        }
                    }
                    is HlsProbeResult.Unknown -> StreamVerdict.UNKNOWN
                }
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(StreamVerdict.UNKNOWN)
    }

    private fun probeMp4Stream(
        url: String,
        referer: String?,
        userAgent: String?,
        cookie: String?,
        torHttpProxyPort: Int
    ): StreamVerdict {
        return runCatching {
            val conn = openConnection(url, "HEAD", referer, userAgent, cookie, torHttpProxyPort)
            try {
                if (conn.responseCode !in 200..299) return StreamVerdict.UNKNOWN
                val length = conn.contentLengthLong
                when {
                    length in 1L until MIN_MP4_MOVIE_BYTES -> StreamVerdict.SHORT_AD
                    length >= MIN_MP4_MOVIE_BYTES -> StreamVerdict.MOVIE
                    else -> StreamVerdict.UNKNOWN
                }
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(StreamVerdict.UNKNOWN)
    }
}
