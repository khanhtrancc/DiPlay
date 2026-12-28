package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMediaMessageTest {
    private fun roundTrip(message: SessionMessage) = assertEquals(message, SessionMessage.decode(message.encode()))

    @Test
    fun mediaAndInputMessagesRoundTrip() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte(), 0x3c, 0x80.toByte())
        roundTrip(SessionMessage.VideoConfig("video/avc", 1280, 720, listOf(sps, pps)))
        roundTrip(SessionMessage.VideoConfig("video/hevc", 1920, 720, emptyList()))
        roundTrip(SessionMessage.VideoFrame(0x0123_4567_89ab_cdefL, true, byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)))
        roundTrip(SessionMessage.VideoFrame(-1L, false, ByteArray(0)))
        SessionMessage.AudioKind.entries.forEach { kind ->
            roundTrip(SessionMessage.AudioStart(kind.code, kind, 48_000, 2))
        }
        roundTrip(SessionMessage.AudioPcm(200, ByteArray(3840) { it.toByte() }))
        roundTrip(SessionMessage.AudioStop(7))
        roundTrip(SessionMessage.AudioDuck(true))
        roundTrip(SessionMessage.AudioDuck(false))
        roundTrip(SessionMessage.Touch(emptyList()))
        roundTrip(
            SessionMessage.Touch(
                listOf(SessionMessage.Contact(0, 0, 719, true), SessionMessage.Contact(1, 1279, 0, false)),
            ),
        )
        SessionMessage.KeyAction.entries.forEach { action ->
            roundTrip(SessionMessage.Key(action, down = true))
            roundTrip(SessionMessage.Key(action, down = false))
        }
        roundTrip(SessionMessage.KeyframeRequest)
        roundTrip(SessionMessage.Appearance(true))
        roundTrip(SessionMessage.Appearance(false))
        roundTrip(SessionMessage.Picture(true))
        roundTrip(SessionMessage.Picture(false))
    }

    @Test
    fun codesAreStable() {
        // Other apps (open-headunit) speak these numbers: changing one breaks them.
        assertEquals(6, SessionMessage.KeyAction.VOICE.code)
        assertEquals(17, SessionMessage.KeyAction.HOME.code)
        assertEquals(1, SessionMessage.AudioKind.MEDIA.code)
        assertEquals(3, SessionMessage.AudioKind.CALL.code)
        val frame = SessionMessage.VideoFrame(1L, true, byteArrayOf(9)).encode()
        assertEquals(listOf(6, 1, 0, 0, 0, 0, 0, 0, 0, 1, 9), frame.map { it.toInt() })
        val pcm = SessionMessage.AudioPcm(2, byteArrayOf(5, 6)).encode()
        assertEquals(listOf(8, 0, 2, 5, 6), pcm.map { it.toInt() })
    }

    @Test
    fun unknownKeysAndAudioKindsDecodeAsOther() {
        val key = SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_KEY.toByte(), 1, 99))
        assertTrue(key is SessionMessage.Other)
        val audio = SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_AUDIO_START.toByte(), 0, 1, 77, 0, 0, 0xbb.toByte(), 0x80.toByte(), 2))
        assertTrue(audio is SessionMessage.Other)
    }

    @Test
    fun rejectsTruncatedMedia() {
        assertThrows(RelayProtocolException::class.java) {
            SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_VIDEO_FRAME.toByte(), 0, 0, 0, 0))
        }
        assertThrows(RelayProtocolException::class.java) {
            SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_AUDIO_PCM.toByte(), 0))
        }
        assertThrows(RelayProtocolException::class.java) {
            SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_VIDEO_CONFIG.toByte(), 0, 0, 1, 0x61, 0, 0, 0, 1, 0, 0, 0, 1, 1, 0, 0, 0, 9, 1))
        }
        assertThrows(RelayProtocolException::class.java) {
            SessionMessage.decode(byteArrayOf(SessionMessage.TYPE_TOUCH.toByte(), 0, 1, 0, 1, 0, 0))
        }
    }
}
