package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class RetryingReadTest {
    private var now = 0L
    private var closed = false

    private fun reading(vararg results: Int): (ByteArray) -> Int {
        val left = results.toMutableList()
        return RetryingRead({ closed }, clockMs = { now }, sleep = { now += it }) { if (left.size > 1) left.removeAt(0) else left[0] }
    }

    @Test
    fun aShortDisturbanceIsNotTheEnd() {
        assertEquals(12, reading(-1, -1, -1, 12)(ByteArray(16)))
    }

    @Test
    fun aLastingFailureEndsTheLink() {
        assertThrows(IOException::class.java) { reading(-1)(ByteArray(16)) }
        assertEquals(RetryingRead.PATIENCE_MS, now)
    }

    @Test
    fun aClosedLinkEndsAtOnce() {
        closed = true
        assertEquals(-1, reading(-1)(ByteArray(16)))
        assertEquals(0L, now)
    }
}
