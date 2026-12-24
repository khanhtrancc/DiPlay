package com.shilapi.xcertplay.relay

import org.junit.Assert.assertEquals
import org.junit.Test

class RelayCarPlayTest {
    @Test fun failedAttemptsSlowDownUpToALimit() {
        assertEquals(listOf(3_000L, 3_000L, 6_000L, 9_000L, 12_000L, 15_000L, 15_000L), (0..6).map(RelayCarPlay::restartDelayMs))
        assertEquals(15_000L, RelayCarPlay.restartDelayMs(Int.MAX_VALUE))
    }
}
