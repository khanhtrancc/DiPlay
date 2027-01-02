package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ControlMessageTest {
    private fun roundTrip(message: ControlMessage) = assertEquals(message, ControlMessage.decode(message.encode()))

    @Test
    fun everyMessageRoundTrips() {
        roundTrip(ControlMessage.HuHello(RelayProtocol.VERSION, "TS8-1234"))
        roundTrip(
            ControlMessage.HubHello(
                RelayProtocol.VERSION,
                listOf(
                    SourceInfo("com.shihab.diplay", "DiPlay", byteArrayOf(1, 2, 3)),
                    SourceInfo("com.example.aa", "Android Auto"),
                ),
            ),
        )
        roundTrip(ControlMessage.HubHello(RelayProtocol.VERSION, emptyList()))
        roundTrip(ControlMessage.StartSource("com.shihab.diplay"))
        roundTrip(ControlMessage.StopSource)
        ControlMessage.State.entries.forEach { state ->
            roundTrip(ControlMessage.SourceState("com.shihab.diplay", 1, state, 7, "Waiting for the iPhone… café ✓"))
        }
        roundTrip(ControlMessage.Ping(42, 123_456_789_000))
        roundTrip(ControlMessage.Pong(-1, Long.MAX_VALUE))
        ControlMessage.Network.entries.forEach { roundTrip(ControlMessage.PhoneState("OPPO CPH1912", it, "Quán cà phê", "Xe của tôi", "12345678", "Máy của tôi")) }
        assertEquals(
            listOf<Byte>(9, 0, 1, 'A'.code.toByte(), 5, 0, 0, 0, 0, 0, 0, 0, 0),
            ControlMessage.PhoneState("A", ControlMessage.Network.HOTSPOT).encode().toList(),
        )
        roundTrip(ControlMessage.JoinWifi("Quán cà phê", "12345678"))
        roundTrip(ControlMessage.WifiNetworks(listOf("Quán cà phê", "home"), "No answer"))
        assertEquals(listOf<Byte>(10, 0, 1, 'A'.code.toByte(), 0, 0), ControlMessage.JoinWifi("A").encode().toList())
        assertEquals(listOf<Byte>(11, 0, 1, 0, 1, 'A'.code.toByte(), 0, 0), ControlMessage.WifiNetworks(listOf("A")).encode().toList())
        roundTrip(ControlMessage.KeepScreenOn(false))
        assertEquals(listOf<Byte>(12, 1), ControlMessage.KeepScreenOn(true).encode().toList())
        assertEquals(listOf<Byte>(13, 0, 1, 'A'.code.toByte()), ControlMessage.PlaysBehind("A").encode().toList())
        assertEquals(listOf<Byte>(14, 0, 1, 'A'.code.toByte()), ControlMessage.StopOne("A").encode().toList())
        roundTrip(ControlMessage.PlaysBehind("com.shilapi.relaymedia"))
        roundTrip(ControlMessage.PlaysBehind(""))
        roundTrip(ControlMessage.StopOne("com.shilapi.relaymedia"))
        roundTrip(ControlMessage.Settings(mapOf("wifi.recent" to "Quán cà phê", "PC/audio.auto" to "true")))
        roundTrip(ControlMessage.Settings(emptyMap()))
        assertEquals(
            listOf<Byte>(15, 0, 1, 0, 1, 'A'.code.toByte(), 0, 1, 'B'.code.toByte()),
            ControlMessage.Settings(mapOf("A" to "B")).encode().toList(),
        )
        roundTrip(ControlMessage.LogPart("session-1.log", 70_000, false, ByteArray(ControlMessage.MAX_LOG_PART) { it.toByte() }))
        assertEquals(
            listOf<Byte>(16, 0, 1, 'A'.code.toByte(), 0, 0, 0, 2, 1, 0, 0, 0, 1, 7),
            ControlMessage.LogPart("A", 2, true, byteArrayOf(7)).encode().toList(),
        )
        roundTrip(ControlMessage.LogTaken("session-1.log", 70_000, "no space"))
        assertEquals(listOf<Byte>(17, 0, 1, 'A'.code.toByte(), 0, 0, 0, 3, 0, 0), ControlMessage.LogTaken("A", 3).encode().toList())
        roundTrip(ControlMessage.ClearRecents(-1))
        assertEquals(listOf<Byte>(18, 0, 0, 0, 3), ControlMessage.ClearRecents(3).encode().toList())
        roundTrip(ControlMessage.Log("hub", "non-ASCII text: café, Ünïcode and emoji 🚗"))
    }

    @Test
    fun phoneStateOfOlderHubsIsRead() {
        val state = ControlMessage.PhoneState("A", ControlMessage.Network.WIFI, "home")
        val bytes = state.encode()
        for (missing in listOf(2, 6)) assertEquals(state, ControlMessage.decode(bytes.copyOf(bytes.size - missing)))
    }

    @Test
    fun longLogLineIsCut() {
        val message = ControlMessage.decode(ControlMessage.Log("hub", "x".repeat(100_000)).encode())
        assertEquals(8000, (message as ControlMessage.Log).line.length)
    }

    @Test
    fun settingsAndLogPartsTellNoSecretsAndNoNonsense() {
        assertEquals("Settings(1 values)", ControlMessage.Settings(mapOf("wifi" to "secret")).toString())
        val tooLong = ControlMessage.LogPart("a", 0, true, ByteArray(ControlMessage.MAX_LOG_PART + 1)).encode()
        assertThrows(RelayProtocolException::class.java) { ControlMessage.decode(tooLong) }
    }

    @Test
    fun unknownTypeDecodesAsUnknown() {
        assertEquals(ControlMessage.Unknown(200), ControlMessage.decode(byteArrayOf(200.toByte(), 1, 2)))
    }

    @Test
    fun truncatedOrEmptyMessageThrows() {
        val bytes = ControlMessage.Ping(1, 2).encode()
        assertThrows(RelayProtocolException::class.java) { ControlMessage.decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(RelayProtocolException::class.java) { ControlMessage.decode(ByteArray(0)) }
    }

    @Test
    fun unknownSourceStateThrows() {
        val bytes = ControlMessage.SourceState("a", 1, ControlMessage.State.CONNECTED).encode()
        // type, then UTF "a" (2-byte length + 1 byte), then channel; the state code follows.
        bytes[5] = 99
        assertThrows(RelayProtocolException::class.java) { ControlMessage.decode(bytes) }
    }
}
