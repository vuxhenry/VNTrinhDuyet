package com.vntrinhduyet.tv.tor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalHttpToSocksBridgeTest {

    @Test
    fun startsBindsLocalPortAndStopsCleanly() {
        val bridge = LocalHttpToSocksBridge()
        assertFalse(bridge.isRunning)

        val port = bridge.start("127.0.0.1", 9050)
        assertTrue("Expected valid ephemeral port, got $port", port in 1024..65535)
        assertTrue(bridge.isRunning)

        bridge.stop()
        assertFalse(bridge.isRunning)
    }
}
