package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SessionMessageTest {
    private fun roundTrip(message: SessionMessage) = assertEquals(message, SessionMessage.decode(message.encode()))

    @Test
    fun everyMessageRoundTrips() {
        roundTrip(SessionMessage.Hello(RelayProtocol.VERSION, "carplay", "DiPlay"))
        roundTrip(SessionMessage.DisplayCaps(1280, 720, 254, 143, 160, listOf("video/avc", "video/hevc"), true, "vi-VN"))
        roundTrip(SessionMessage.DisplayCaps(800, 480, 0, 0, 120, emptyList(), false, ""))
        SessionMessage.SourceStatus.entries.forEach { status ->
            roundTrip(SessionMessage.Status(status, inCall = status.code % 2 == 0, text = "Waiting for the iPhone… café ✓"))
        }
        roundTrip(SessionMessage.End("hub stopped the source"))
        roundTrip(SessionMessage.WifiConfig(SessionMessage.WifiLinkMode.entries, SessionMessage.WifiLinkMode.SOURCE_HOTSPOT))
        roundTrip(SessionMessage.WifiConfig(emptyList(), null))
        roundTrip(
            SessionMessage.WifiConfig(
                SessionMessage.WifiLinkMode.entries, SessionMessage.WifiLinkMode.COMMON_WIFI,
                listOf(SessionMessage.WifiLinkMode.COMMON_WIFI, SessionMessage.WifiLinkMode.SOURCE_HOTSPOT), "Car café ✓",
            ),
        )
        SessionMessage.WifiLinkMode.entries.forEach { roundTrip(SessionMessage.SetWifiMode(it)) }
        roundTrip(SessionMessage.SetWifiMode(SessionMessage.WifiLinkMode.SOURCE_HOTSPOT, "CarNet", "pässword1"))
        SessionMessage.ConnectionMode.entries.forEach { roundTrip(SessionMessage.SetConnectionMode(it)) }
        roundTrip(SessionMessage.ConnectionModes(SessionMessage.ConnectionMode.entries, SessionMessage.ConnectionMode.NATIVE))
        roundTrip(SessionMessage.ConnectionModes(emptyList(), null))
        roundTrip(SessionMessage.NowPlaying("Nắng ấm xa dần", "Sơn Tùng", playing = true))
        roundTrip(SessionMessage.NowPlaying(""))
        roundTrip(SessionMessage.NowPlayingWanted(true))
        roundTrip(SessionMessage.NowPlayingWanted(false))
        assertEquals(listOf<Byte>(20, 1), SessionMessage.NowPlayingWanted(true).encode().toList())
        roundTrip(SessionMessage.NowPlayingArt(byteArrayOf(1, 2, 3)))
        roundTrip(SessionMessage.NowPlayingArt(ByteArray(0)))
        assertEquals(listOf<Byte>(18, 1, 0, 1, 'A'.code.toByte(), 0, 1, 'B'.code.toByte()), SessionMessage.NowPlaying("A", "B", true).encode().toList())
        assertEquals(listOf<Byte>(19, 0, 7), SessionMessage.NowPlayingArt(byteArrayOf(7)).encode().toList())
        roundTrip(SessionMessage.Other(199, 3, byteArrayOf(0, 0, 0, 1, 0x65)))
        roundTrip(SessionMessage.Other(200, 0, ByteArray(0)))
    }

    @Test
    fun unknownWifiModesAreIgnored() {
        val config = SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_WIFI_CONFIG.toByte(), 0, 99, 2, 1, 98, 0, 0, 0))
        assertEquals(SessionMessage.WifiConfig(listOf(SessionMessage.WifiLinkMode.COMMON_WIFI), null), config)
        val set = SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_SET_WIFI_MODE.toByte(), 0, 99))
        assertEquals(SessionMessage.Other(SessionMessage.TYPE_SET_WIFI_MODE, 0, byteArrayOf(99)), set)
    }

    @Test
    fun unknownConnectionModesAreIgnored() {
        val modes = SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_CONNECTION_MODES.toByte(), 0, 99, 2, 98, 2))
        assertEquals(SessionMessage.ConnectionModes(listOf(SessionMessage.ConnectionMode.NATIVE), null), modes)
        val set = SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_SET_CONNECTION_MODE.toByte(), 0, 99))
        assertEquals(SessionMessage.Other(SessionMessage.TYPE_SET_CONNECTION_MODE, 0, byteArrayOf(99)), set)
    }

    @Test
    fun headerIsTypeThenFlags() {
        val bytes = SessionMessage.Status(SessionMessage.SourceStatus.RUNNING, true, "").encode()
        assertEquals(SessionMessage.TYPE_STATUS, bytes[0].toInt())
        assertEquals(1, bytes[1].toInt())
    }

    @Test
    fun rejectsTruncatedAndUnknownValues() {
        assertThrows(RelayProtocolException::class.java) { SessionMessage.decode(byteArrayOf(1)) }
        assertThrows(RelayProtocolException::class.java) { SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_HELLO.toByte(), 0, 0)) }
        assertThrows(RelayProtocolException::class.java) {
            SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_STATUS.toByte(), 0, 99, 0, 0))
        }
    }
}
