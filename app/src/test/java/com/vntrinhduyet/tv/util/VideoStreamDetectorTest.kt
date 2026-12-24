package com.vntrinhduyet.tv.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStreamDetectorTest {

    @Test
    fun rejectsPreRollAdAndPreviewUrls() {
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://cdn.example.com/ads/preroll-5s.mp4"))
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://cdn.example.com/vast/tvc_2026.m3u8"))
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://video.example.com/quangcao/intro.mp4"))
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://pubads.g.doubleclick.net/stream.m3u8"))
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://cdn.example.com/movie/trailer.mp4"))
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://rr1.googlevideo.com/videoplayback?mime=video/mp4"))
        assertFalse(VideoStreamDetector.isCandidateVideoUrl("https://cdn.example.com/poster.jpg?ref=movie.mp4"))
    }

    @Test
    fun acceptsLegitimateMovieStreams() {
        assertTrue(VideoStreamDetector.isCandidateVideoUrl("https://cdn.phimhay.net/2026/ep01/master.m3u8"))
        assertTrue(VideoStreamDetector.isCandidateVideoUrl("https://stream.example.com/hls/movie-1080p/index.m3u8?token=abc"))
        assertTrue(VideoStreamDetector.isCandidateVideoUrl("https://cdn.example.com/movies/full-hd.mp4"))
    }

    @Test
    fun detectsMasterHlsPlaylist() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
            1080p/index.m3u8
        """.trimIndent()

        assertEquals(HlsProbeResult.MasterPlaylist, VideoStreamDetector.parseHlsPlaylist(master))
    }

    @Test
    fun detectsShortPreRollAdHlsPlaylist() {
        val shortAd = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:5.000,
            seg0.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = VideoStreamDetector.parseHlsPlaylist(shortAd)
        assertTrue(result is HlsProbeResult.MediaPlaylist)
        val duration = (result as HlsProbeResult.MediaPlaylist).totalDurationSeconds
        assertTrue("Expected < 45s, got $duration", duration < VideoStreamDetector.MIN_MOVIE_DURATION_SECONDS)
    }

    @Test
    fun detectsFullMovieHlsPlaylist() {
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n")
        repeat(10) { i ->
            sb.append("#EXTINF:10.0,\nseg").append(i).append(".ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")

        val result = VideoStreamDetector.parseHlsPlaylist(sb.toString())
        assertTrue(result is HlsProbeResult.MediaPlaylist)
        val duration = (result as HlsProbeResult.MediaPlaylist).totalDurationSeconds
        assertTrue("Expected >= 45s, got $duration", duration >= VideoStreamDetector.MIN_MOVIE_DURATION_SECONDS)
    }

    @Test
    fun detectsLiveStreamHlsPlaylistWithoutEndList() {
        val live = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA-SEQUENCE:1042
            #EXTINF:6.0,
            live_1042.ts
            #EXTINF:6.0,
            live_1043.ts
            #EXTINF:6.0,
            live_1044.ts
        """.trimIndent()

        assertEquals(HlsProbeResult.LiveStream, VideoStreamDetector.parseHlsPlaylist(live))
    }
}
