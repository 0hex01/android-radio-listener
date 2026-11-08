package com.hex01.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StationProtocolTest {
    @Test fun acceptsPublishedStatusWithTrailingNewlines() {
        assertEquals(StationStatus.LIVE, StationProtocol.parseStatus("LIVE\n"))
        assertEquals(StationStatus.OFFLINE, StationProtocol.parseStatus("OFFLINE\r\n"))
    }

    @Test fun invalidStatusCannotStopAnActiveStreamAsIfItWereOffline() {
        for (response in listOf("", "<html>Cloudflare error</html>", "live", "503 Service unavailable")) {
            assertEquals(StationStatus.UNKNOWN, StationProtocol.parseStatus(response))
        }
    }

    @Test fun retriesBackOffAndHaveAFiniteBudget() {
        assertEquals(2_000L, StationProtocol.retryDelay(1))
        assertEquals(4_000L, StationProtocol.retryDelay(2))
        assertEquals(8_000L, StationProtocol.retryDelay(3))
        assertNull(StationProtocol.retryDelay(4))
        assertNull(StationProtocol.retryDelay(0))
    }
}
