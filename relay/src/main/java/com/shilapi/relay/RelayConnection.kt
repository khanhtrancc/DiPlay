package com.shilapi.relay

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Frames over a [RelayUsbLink]: one reader thread calls [read]; [send] and [sendControl] may be
 * called from any thread.
 */
class RelayConnection(private val link: RelayUsbLink) : Closeable {
    private val skippedBytes = AtomicLong()
    private val reader = ChannelFrameReader(link.input) { skippedBytes.addAndGet(it.toLong()) }
    private val writer = ChannelFrameWriter(link.output)
    @Volatile var closed = false
        private set

    private val framesIn = AtomicLong()
    private val bytesIn = AtomicLong()
    private val framesOut = AtomicLong()
    private val bytesOut = AtomicLong()
    private val slowestWriteNanos = AtomicLong()

    fun read(): ChannelFrame? = reader.read()?.also {
        framesIn.incrementAndGet()
        bytesIn.addAndGet(it.payload.size.toLong())
    }

    fun send(channel: Int, payload: ByteArray) {
        if (closed) throw IOException("relay connection closed")
        val started = System.nanoTime()
        writer.write(channel, payload)
        val took = System.nanoTime() - started
        // A compare-and-set loop: AtomicLong.accumulateAndGet needs Android 7.
        while (true) {
            val slowest = slowestWriteNanos.get()
            if (took <= slowest || slowestWriteNanos.compareAndSet(slowest, took)) break
        }
        framesOut.incrementAndGet()
        bytesOut.addAndGet(payload.size.toLong())
    }

    /** Counters since the link opened, for test logs; reading them resets the slowest write. */
    fun stats(): String =
        "in ${framesIn.get()} frames/${bytesIn.get()} B, out ${framesOut.get()} frames/${bytesOut.get()} B, " +
            "slowest write ${slowestWriteNanos.getAndSet(0) / 1000} µs"

    fun sendControl(message: ControlMessage) = send(RelayProtocol.CONTROL_CHANNEL, message.encode())

    /** Sends without throwing; false when the link is gone. */
    fun trySendControl(message: ControlMessage): Boolean =
        try {
            sendControl(message)
            true
        } catch (_: IOException) {
            false
        }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { link.close() }
    }
}
