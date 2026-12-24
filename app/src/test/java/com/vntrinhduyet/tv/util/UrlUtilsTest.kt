package com.vntrinhduyet.tv.util

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlUtilsTest {

    @Test
    fun keepsExplicitHttpAndHttpsSchemes() {
        assertEquals("https://example.com", UrlUtils.normalizeInput("https://example.com"))
        assertEquals("http://example.com/test", UrlUtils.normalizeInput("http://example.com/test"))
    }

    @Test
    fun addsHttpToOnionDomains() {
        assertEquals(
            "http://duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion",
            UrlUtils.normalizeInput("duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion")
        )
        assertEquals(
            "http://testsite.onion/login",
            UrlUtils.normalizeInput("testsite.onion/login")
        )
    }

    @Test
    fun addsHttpsToBareDomains() {
        assertEquals("https://check.torproject.org", UrlUtils.normalizeInput("check.torproject.org"))
        assertEquals("https://youtube.com/watch?v=123", UrlUtils.normalizeInput("youtube.com/watch?v=123"))
    }

    @Test
    fun convertsSearchQueriesToDuckDuckGo() {
        assertEquals(
            "https://duckduckgo.com/?q=phim+hay+2026",
            UrlUtils.normalizeInput("phim hay 2026")
        )
        assertEquals(
            "https://duckduckgo.com/?q=youtube",
            UrlUtils.normalizeInput("youtube")
        )
    }
}
