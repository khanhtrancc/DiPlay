package com.shilapi.relay

import java.io.Closeable
import java.util.ArrayDeque

/**
 * Writes one USB link on its own thread, so that no other thread ever waits in the kernel for the cable.
 * Control messages (pings, source states) go first. Session frames keep their order.
 *
 * A write that fails loses its frame; [maxFailures] failures in a row end the link through [onError].
 */
class LinkSender(
    private val write: (channel: Int, payload: ByteArray) -> Unit,
    private val maxFailures: Int = 1,
    private val maxSessionBytes: Int = DEFAULT_MAX_SESSION_BYTES,
    /** Called once, on the sender's thread; nothing is sent after it. */
    private val onError: (Throwable) -> Unit = {},
) : Closeable {
    private class Frame(val channel: Int, val payload: ByteArray)

    private val lock = Object()
    private val control = ArrayDeque<ByteArray>()
    private val session = ArrayDeque<Frame>()
    private var sessionBytes = 0
    private var closed = false

    /** Whether the link is gone: nothing is sent any more. */
    val isClosed: Boolean get() = synchronized(lock) { closed }

    init {
        Thread(::run, "relay-link-sender").apply { isDaemon = true }.start()
    }

    /** Queues [message] ahead of session frames; never waits. False when the link is gone. */
    fun sendControl(message: ControlMessage): Boolean {
        val payload = message.encode()
        synchronized(lock) {
            if (closed) return false
            // A stuck link is closed within seconds; the limit only guards the memory until then.
            if (control.size >= MAX_CONTROL_FRAMES) control.removeFirst()
            control.addLast(payload)
            lock.notifyAll()
            return true
        }
    }

    /** Queues a session frame, waiting while too much is queued. False when the link is gone. */
    fun send(channel: Int, payload: ByteArray): Boolean {
        synchronized(lock) {
            while (!closed && session.isNotEmpty() && sessionBytes + payload.size > maxSessionBytes) lock.wait()
            return add(channel, payload)
        }
    }

    /** Queues a session frame without waiting, whatever is queued already. For small messages. */
    fun offer(channel: Int, payload: ByteArray): Boolean = synchronized(lock) { add(channel, payload) }

    private fun add(channel: Int, payload: ByteArray): Boolean {
        if (closed) return false
        session.addLast(Frame(channel, payload))
        sessionBytes += payload.size
        lock.notifyAll()
        return true
    }

    private fun next(): Frame? {
        synchronized(lock) {
            while (true) {
                if (closed) return null
                control.pollFirst()?.let { return Frame(RelayProtocol.CONTROL_CHANNEL, it) }
                session.pollFirst()?.let {
                    sessionBytes -= it.payload.size
                    lock.notifyAll()
                    return it
                }
                lock.wait()
            }
        }
    }

    private fun run() {
        var failures = 0
        while (true) {
            val frame = next() ?: return
            try {
                write(frame.channel, frame.payload)
                failures = 0
            } catch (error: Exception) {
                if (++failures < maxFailures) continue
                synchronized(lock) {
                    if (closed) return
                    closed = true
                    lock.notifyAll()
                }
                onError(error)
                return
            }
        }
    }

    /** Drops what is queued and wakes every waiting [send]. A write already in the kernel ends with its link. */
    override fun close() {
        synchronized(lock) {
            closed = true
            control.clear()
            session.clear()
            sessionBytes = 0
            lock.notifyAll()
        }
    }

    companion object {
        /** Small, so that a source notices a slow link soon and drops video up to a keyframe itself. */
        const val DEFAULT_MAX_SESSION_BYTES = 256 * 1024
        private const val MAX_CONTROL_FRAMES = 256
    }
}
