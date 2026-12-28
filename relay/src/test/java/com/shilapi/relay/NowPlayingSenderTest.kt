package com.shilapi.relay

import com.shilapi.relay.SessionMessage.NowPlaying
import com.shilapi.relay.SessionMessage.NowPlayingArt
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Test

class NowPlayingSenderTest {
    private val sent = CopyOnWriteArrayList<SessionMessage>()
    private val sender = NowPlayingSender { sent += it }

    @Test
    fun onlyChangesGoOut() {
        sender.show(" Song ", null, true, null)
        sender.show("Song", "", true, null)
        sender.show("Song", "", false, null)
        assertEquals(listOf(NowPlaying("Song", "", true), NowPlaying("Song", "", false)), sent.toList())
    }

    @Test
    fun withoutATitleThereIsNothing() {
        sender.show("", "Artist", true, null)
        assertEquals(emptyList<SessionMessage>(), sent.toList())
        sender.show("Song", "Artist", true, null)
        sender.clear()
        assertEquals(NowPlaying(""), sent.last())
    }

    @Test
    fun aPictureThatCannotBeReadIsNone() {
        val art = Any()
        sender.show("Song", "", true, art)
        sender.show("Song", "", false, art)
        val deadline = System.currentTimeMillis() + 2000
        while (sent.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertEquals(1, sent.count { it == NowPlayingArt(ByteArray(0)) })
        assertEquals(3, sent.size)
    }

    @Test
    fun largePicturesAreReadSmaller() {
        assertEquals(1, NowPlayingSender.sample(500, 400))
        assertEquals(4, NowPlayingSender.sample(1200, 1100))
    }
}
