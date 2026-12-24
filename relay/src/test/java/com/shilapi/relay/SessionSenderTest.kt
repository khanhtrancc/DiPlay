package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SessionSenderTest {
    private fun frame(pts: Long, keyframe: Boolean, size: Int = 100) = SessionMessage.VideoFrame(pts, keyframe, ByteArray(size))

    /** A link that holds every write until [open] counts down, then records what was sent. */
    private class GatedLink {
        val open = CountDownLatch(1)
        private val writing = CountDownLatch(1)
        val sent = LinkedBlockingQueue<SessionMessage>()
        fun write(bytes: ByteArray) {
            writing.countDown()
            open.await()
            sent.put(SessionMessage.decode(bytes))
        }

        /** Waits until the first message has left the queue, however busy the machine is. */
        fun awaitFirstWrite() = assertTrue("nothing was written", writing.await(5, TimeUnit.SECONDS))

        fun take(count: Int): List<SessionMessage> = List(count) { sent.poll(5, TimeUnit.SECONDS)!! }
    }

    @Test
    fun controlGoesBeforeAudioAndAudioBeforeVideo() {
        val link = GatedLink()
        val sender = SessionSender(link::write)
        // The first write takes the thread; the rest queue behind it.
        sender.sendVideo(frame(0, true))
        link.awaitFirstWrite()
        sender.sendVideo(frame(1, false))
        sender.sendAudio(SessionMessage.AudioPcm(1, byteArrayOf(1)))
        sender.send(SessionMessage.Status(SessionMessage.SourceStatus.RUNNING, false, "x"))
        link.open.countDown()
        val order = link.take(4).map { it.javaClass.simpleName }
        assertEquals(listOf("VideoFrame", "Status", "AudioPcm", "VideoFrame"), order)
        sender.close()
    }

    @Test
    fun aSlowLinkDropsVideoUpToTheNextKeyframeAndKeepsConfigs() {
        val link = GatedLink()
        val keyframeRequests = AtomicInteger()
        val sender = SessionSender(link::write, maxVideoBytes = 1000, onVideoDropped = { keyframeRequests.incrementAndGet() })
        sender.sendVideo(frame(0, true))
        link.awaitFirstWrite()
        val config = SessionMessage.VideoConfig("video/avc", 1280, 720, listOf(byteArrayOf(0, 0, 0, 1, 0x67)))
        sender.sendVideo(config)
        for (pts in 1L..20L) sender.sendVideo(frame(pts, false))
        assertEquals(1, keyframeRequests.get())
        // Frames before the next keyframe are dropped; the keyframe and those after it go.
        sender.sendVideo(frame(21, false))
        sender.sendVideo(frame(22, true))
        sender.sendVideo(frame(23, false))
        link.open.countDown()
        val sent = link.take(4)
        assertEquals(0L, (sent[0] as SessionMessage.VideoFrame).ptsMicros)
        assertEquals(config, sent[1])
        assertEquals(22L, (sent[2] as SessionMessage.VideoFrame).ptsMicros)
        assertEquals(23L, (sent[3] as SessionMessage.VideoFrame).ptsMicros)
        assertTrue(sender.droppedVideoFrames >= 10)
        sender.close()
    }

    @Test
    fun aSlowLinkDropsTheOldestAudio() {
        val link = GatedLink()
        val sender = SessionSender(link::write, maxAudioBytes = 300)
        sender.send(SessionMessage.AudioDuck(false))
        link.awaitFirstWrite()
        for (i in 0 until 10) sender.sendAudio(SessionMessage.AudioPcm(1, ByteArray(100) { i.toByte() }))
        link.open.countDown()
        val sent = link.take(3)
        assertTrue(sent[0] is SessionMessage.AudioDuck)
        assertEquals(8.toByte(), (sent[1] as SessionMessage.AudioPcm).data[0])
        assertEquals(9.toByte(), (sent[2] as SessionMessage.AudioPcm).data[0])
        sender.close()
    }

    /** What a session that ends with [failure] sends over a slow link before it closes. */
    private fun lastMessage(failure: Throwable?): SessionMessage {
        val sent = LinkedBlockingQueue<SessionMessage>()
        val sender = SessionSender({ Thread.sleep(100); sent.put(SessionMessage.decode(it)) })
        sender.finish("App stopped", failure, 5_000)
        // Nothing to wait for: it was written before finish returned.
        return sent.single()
    }

    @Test
    fun aSessionThatEndsSaysSoBeforeItCloses() = assertEquals(SessionMessage.End("App stopped"), lastMessage(null))

    @Test
    fun aSessionThatFailsReportsTheErrorAndNoEnd() = assertEquals(
        SessionMessage.Status(SessionMessage.SourceStatus.ERROR, false, "App stopped: not allowed"),
        lastMessage(IllegalStateException("not allowed")),
    )

    @Test
    fun aFailedWriteIsReportedOnceAndStopsSending() {
        val errors = LinkedBlockingQueue<Throwable>()
        val writes = AtomicInteger()
        val sender = SessionSender({ writes.incrementAndGet(); throw IOException("gone") }, onError = { errors.put(it) })
        sender.send(SessionMessage.KeyframeRequest)
        assertTrue(errors.poll(5, TimeUnit.SECONDS) is IOException)
        sender.send(SessionMessage.KeyframeRequest)
        Thread.sleep(100)
        assertEquals(1, writes.get())
        assertEquals(0, errors.size)
    }
}
