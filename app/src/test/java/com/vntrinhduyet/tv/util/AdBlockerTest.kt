package com.vntrinhduyet.tv.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockerTest {

    @Test
    fun blocksExactAndSubdomainAdHosts() {
        assertTrue(AdBlocker.isAdHost("doubleclick.net"))
        assertTrue(AdBlocker.isAdHost("pubads.g.doubleclick.net"))
        assertTrue(AdBlocker.isAdHost("pagead2.googlesyndication.com"))
        assertTrue(AdBlocker.isAdHost("cdn.admicro.vn"))
        assertTrue(AdBlocker.isAdHost("POPADS.NET"))
    }

    @Test
    fun allowsLegitimateAndOnionHosts() {
        assertFalse(AdBlocker.isAdHost("youtube.com"))
        assertFalse(AdBlocker.isAdHost("www.youtube.com"))
        assertFalse(AdBlocker.isAdHost("check.torproject.org"))
        assertFalse(AdBlocker.isAdHost("vnexpress.net"))
        assertFalse(AdBlocker.isAdHost("duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion"))
        assertFalse(AdBlocker.isAdHost(null))
    }
}
