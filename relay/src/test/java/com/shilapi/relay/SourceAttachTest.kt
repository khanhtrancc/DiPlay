package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SourceAttachTest {
    private fun roundTrip(message: SourceAttach) = assertEquals(message, SourceAttach.decode(message.encode()))

    @Test
    fun everyMessageRoundTrips() {
        roundTrip(SourceAttach.Attach(RelayProtocol.VERSION, "0f3c9a"))
        roundTrip(SourceAttach.Attached(254))
        roundTrip(SourceAttach.Refused("wrong token"))
    }

    @Test
    fun rejectsUnknownAndTruncated() {
        assertThrows(RelayProtocolException::class.java) { SourceAttach.decode(ByteArray(0)) }
        assertThrows(RelayProtocolException::class.java) { SourceAttach.decode(byteArrayOf(9)) }
        assertThrows(RelayProtocolException::class.java) { SourceAttach.decode(byteArrayOf(1, 0, 0)) }
    }
}
