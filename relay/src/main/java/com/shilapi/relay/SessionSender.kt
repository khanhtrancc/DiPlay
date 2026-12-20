package com.shilapi.relay

import java.io.Closeable
import java.util.ArrayDeque

/**
 * Sends a source's session messages on one thread, in priority order: control and input first, then
 * audio, then video (docs/PHONE_RELAY.md, 3.3). Callers never block on the link.
 *
 * When the link falls behind, video waiting longer than [maxVideoBytes] is dropped up to the next
 * keyframe and [onVideoDropped] asks the encoder for one. [SessionMessage.VideoConfig] is never
 * dropped and keeps its place among the frames. Audio beyond [maxAudioBytes] drops its oldest data.
 */
class SessionSender(
    private val write: (ByteArray) -> Unit,
    private val maxVideoBytes: Int = DEFAULT_MAX_VIDEO_BYTES,
    private val maxAudioBytes: Int = DEFAULT_MAX_AUDIO_BYTES,
    private val onVideoDropped: () -> Unit = {},
    /** Called once, on the sender thread, when a write fails; nothing is sent after it. */
    private val onError: (Throwable) -> Unit = {},
) : Closeable {
    private val lock = Object()
    private val control = ArrayDeque<ByteArray>()
    private val audio = ArrayDeque<ByteArray>()
    private val video = ArrayDeque<Pair<SessionMessage, ByteArray>>()
    private var audioBytes = 0
    private var videoBytes = 0
    private var waitingForKeyframe = false
    private var closed = false

    @Volatile var droppedVideoFrames = 0L
        private set
    @Volatile var droppedAudioBytes = 0L
        private set
    @Volatile var sentBytes = 0L
        private set

    private val thread = Thread(::run, "relay-session-sender").apply {
        isDaemon = true
        start()
    }

    /** A control or input message: sent before any media. */
    fun send(message: SessionMessage) = enqueue { control.addLast(message.encode()) }

    fun sendAudio(message: SessionMessage) {
        val bytes = message.encode()
        enqueue {
            audio.addLast(bytes)
            audioBytes += bytes.size
            while (audioBytes > maxAudioBytes && audio.size > 1) {
                val dropped = audio.removeFirst()
                audioBytes -= dropped.size
                droppedAudioBytes += dropped.size
            }
        }
    }

    /** A [SessionMessage.VideoFrame] or [SessionMessage.VideoConfig]. */
    fun sendVideo(message: SessionMessage) {
        var dropped = false
        val bytes = message.encode()
        enqueue {
            if (message is SessionMessage.VideoFrame) {
                if (waitingForKeyframe && !message.keyframe) {
                    droppedVideoFrames++
                    return@enqueue
                }
                if (message.keyframe) waitingForKeyframe = false
                if (!message.keyframe && videoBytes + bytes.size > maxVideoBytes) {
                    // Too far behind: keep the configs, drop the frames, wait for a fresh keyframe.
                    val kept = video.filter { it.first !is SessionMessage.VideoFrame }
                    droppedVideoFrames += video.size - kept.size + 1
                    video.clear()
                    video.addAll(kept)
                    videoBytes = kept.sumOf { it.second.size }
                    waitingForKeyframe = true
                    dropped = true
                    return@enqueue
                }
            }
            video.addLast(message to bytes)
            videoBytes += bytes.size
        }
        if (dropped) onVideoDropped()
    }

    private inline fun enqueue(action: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            action()
            lock.notifyAll()
        }
    }

    private fun next(): ByteArray? {
        synchronized(lock) {
            while (true) {
                if (closed) return null
                control.pollFirst()?.let { return it }
                audio.pollFirst()?.let {
                    audioBytes -= it.size
                    return it
                }
                video.pollFirst()?.let {
                    videoBytes -= it.second.size
                    return it.second
                }
                lock.wait()
            }
        }
    }

    private fun run() {
        try {
            while (true) {
                val bytes = next() ?: return
                write(bytes)
                sentBytes += bytes.size
            }
        } catch (_: InterruptedException) {
            // Closed.
        } catch (error: Throwable) {
            synchronized(lock) {
                if (closed) return
                closed = true
            }
            onError(error)
        }
    }

    /** Sends what is queued for control, waiting at most [timeoutMillis]; for a last message such as End. */
    fun flushControl(timeoutMillis: Long) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        synchronized(lock) {
            while (!closed && control.isNotEmpty()) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return
                lock.wait(minOf(left, 20))
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
        thread.interrupt()
    }

    companion object {
        const val DEFAULT_MAX_VIDEO_BYTES = 2 * 1024 * 1024
        const val DEFAULT_MAX_AUDIO_BYTES = 512 * 1024
    }
}
