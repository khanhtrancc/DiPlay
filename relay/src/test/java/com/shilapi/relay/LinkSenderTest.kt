package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LinkSenderTest {
    private val written = CopyOnWriteArrayList<Int>()

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    @Test
    fun pingsOvertakeMediaOnASlowLink() {
        val gate = CountDownLatch(1)
        val sender = LinkSender({ channel, _ -> gate.await(); written += channel })
        repeat(5) { sender.send(1, ByteArray(10)) }
        Thread.sleep(50)
        sender.sendControl(ControlMessage.Ping(1, 1))
        gate.countDown()
        eventually { written.size == 6 }
        // The first frame was already being written.
        assertEquals(listOf(1, 0, 1, 1, 1, 1), written.toList())
        sender.close()
    }

    @Test
    fun aStuckLinkHoldsTheSourceOnlyUntilItCloses() {
        val sender = LinkSender({ _, _ -> Thread.sleep(60_000) }, maxSessionBytes = 100)
        sender.send(1, ByteArray(90))
        eventually { sender.offer(1, ByteArray(0)) }
        val results = CopyOnWriteArrayList<Boolean>()
        val waiting = thread { repeat(3) { results += sender.send(1, ByteArray(90)) } }
        waiting.join(200)
        assertTrue(waiting.isAlive)
        assertTrue("control never waits", sender.sendControl(ControlMessage.StopSource))
        sender.close()
        waiting.join(2000)
        assertFalse(waiting.isAlive)
        assertFalse(results.last())
    }

    @Test
    fun onlyFailuresInARowEndTheLink() {
        val ended = CountDownLatch(1)
        var attempt = 0
        // Two failures, one success, then only failures.
        val sender = LinkSender({ channel, _ -> if (++attempt != 3) throw IOException("noise") else written += channel }, maxFailures = 3) { ended.countDown() }
        repeat(5) { sender.offer(7, ByteArray(1)) }
        eventually { attempt == 5 }
        assertFalse(ended.await(50, TimeUnit.MILLISECONDS))
        sender.offer(7, ByteArray(1))
        assertTrue(ended.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(7), written.toList())
        assertFalse(sender.offer(7, ByteArray(1)))
    }
}
