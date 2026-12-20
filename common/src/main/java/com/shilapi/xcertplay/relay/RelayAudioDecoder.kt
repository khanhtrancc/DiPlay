package com.shilapi.xcertplay.relay

import android.media.MediaCodec
import android.media.MediaFormat
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.media.MediaCodecSupport
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodes one CarPlay audio stream's RTP packets to 16-bit little-endian PCM on its own thread, for the
 * head unit, which only plays PCM (docs/PHONE_RELAY.md, 3.7). AAC-LC and Opus go through MediaCodec,
 * set up as [com.shilapi.xcertplay.media.AndroidMediaSink] sets up its decoder; wired LPCM is
 * big-endian and only needs its bytes swapped.
 *
 * [onFormat] reports the decoded rate and channel count before the first PCM and whenever they change.
 */
internal class RelayAudioDecoder(
    private val format: AudioFormat,
    private val onFormat: (sampleRate: Int, channels: Int) -> Unit,
    private val onPcm: (ByteArray) -> Unit,
    private val log: (String) -> Unit,
) : Closeable {
    private val queue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED_PACKETS)
    @Volatile private var running = true
    private var codec: MediaCodec? = null
    private var outputRate = format.sampleRate
    private var outputChannels = format.channels.coerceIn(1, 2)
    private var reported = false
    private var dropped = 0
    private val thread = Thread(::run, "relay-audio-${format.audioType}").apply {
        isDaemon = true
        start()
    }

    fun submit(rtp: ByteArray) {
        if (!running) return
        if (!queue.offer(rtp)) {
            // The decoder fell behind: drop the oldest so the sound stays live.
            queue.poll()
            queue.offer(rtp)
            if (dropped++ % 100 == 0) log("audio ${format.audioType}: decoder behind, dropped $dropped packets")
        }
    }

    override fun close() {
        running = false
        thread.interrupt()
    }

    private fun run() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        try {
            when (format.codec) {
                AudioCodecKind.AAC_LC -> codec = createCodec(MediaFormat.MIMETYPE_AUDIO_AAC)
                AudioCodecKind.OPUS -> codec = createCodec(MediaFormat.MIMETYPE_AUDIO_OPUS)
                AudioCodecKind.LPCM -> Unit
            }
            while (running) {
                val rtp = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
                if (rtp != null && rtp.size > RTP_HEADER) handle(rtp.copyOfRange(RTP_HEADER, rtp.size))
                codec?.let(::drain)
            }
        } catch (_: InterruptedException) {
            // Closed.
        } catch (error: Exception) {
            if (running) log("audio ${format.audioType}: decoder failed: ${error.javaClass.simpleName} ${error.message}")
        } finally {
            codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
            codec = null
        }
    }

    private fun handle(payload: ByteArray) {
        when (format.codec) {
            AudioCodecKind.LPCM -> emit(swapBytes(payload))
            AudioCodecKind.AAC_LC -> {
                val frame = MediaCodecSupport.adtsFrame(payload, format.sampleRate, format.channels)
                if (frame.isNotEmpty()) feed(frame)
            }
            AudioCodecKind.OPUS -> if (payload.size >= MIN_OPUS_PACKET_BYTES) feed(payload)
        }
    }

    private fun feed(payload: ByteArray) {
        val codec = codec ?: return
        var index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) {
            drain(codec)
            index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index < 0) return
        }
        val input = codec.getInputBuffer(index) ?: return
        input.clear()
        if (payload.size > input.remaining()) {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            return
        }
        input.put(payload)
        codec.queueInputBuffer(index, 0, payload.size, 0, 0)
        drain(codec)
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val output = codec.outputFormat
                    outputRate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    outputChannels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    reported = false
                }
                index >= 0 -> {
                    if (info.size > 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = ByteArray(info.size)
                            buffer.get(pcm)
                            emit(pcm)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                }
                else -> return
            }
        }
    }

    private fun emit(pcm: ByteArray) {
        if (!reported) {
            reported = true
            onFormat(outputRate, outputChannels)
        }
        onPcm(pcm)
    }

    private fun createCodec(mime: String): MediaCodec {
        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_IS_ADTS, 1)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig()))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", littleEndianLong(OPUS_CODEC_DELAY_NANOS))
                setByteBuffer("csd-2", littleEndianLong(OPUS_SEEK_PRE_ROLL_NANOS))
            }
        }
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(mediaFormat, null, null, 0)
            codec.start()
        } catch (error: Exception) {
            codec.release()
            throw error
        }
        log("audio ${format.audioType}: ${format.codec} ${format.sampleRate} Hz × ${format.channels} decoding with ${codec.name}")
        return codec
    }

    private fun aacAudioSpecificConfig(): ByteArray {
        val value = (AAC_OBJECT_TYPE_LC shl 11) or
            (MediaCodecSupport.aacFrequencyIndex(format.sampleRate) shl 7) or
            (format.channels.coerceIn(1, 7) shl 3)
        return byteArrayOf((value ushr 8).toByte(), value.toByte())
    }

    private fun opusHead(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = format.channels.toByte()
        head[10] = 0x38
        head[11] = 0x01
        head[12] = format.sampleRate.toByte()
        head[13] = (format.sampleRate ushr 8).toByte()
        head[14] = (format.sampleRate ushr 16).toByte()
        head[15] = (format.sampleRate ushr 24).toByte()
        return head
    }

    private fun littleEndianLong(value: Long): ByteBuffer =
        ByteBuffer.wrap(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())

    companion object {
        private const val RTP_HEADER = 12
        private const val MAX_QUEUED_PACKETS = 400
        private const val POLL_MILLIS = 5L
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val MIN_OPUS_PACKET_BYTES = 4
        private const val AAC_OBJECT_TYPE_LC = 2
        private const val OPUS_CODEC_DELAY_NANOS = 6_500_000L
        private const val OPUS_SEEK_PRE_ROLL_NANOS = 80_000_000L

        /** Big-endian 16-bit samples to little-endian. */
        fun swapBytes(source: ByteArray): ByteArray {
            val out = ByteArray(source.size and 1.inv())
            var i = 0
            while (i + 1 < source.size) {
                out[i] = source[i + 1]
                out[i + 1] = source[i]
                i += 2
            }
            return out
        }
    }
}
