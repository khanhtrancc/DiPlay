package com.shilapi.relay

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * One frame on the USB link: `magic:2 | channel:1 | length:4 | payload`, big-endian.
 * Channel 0 is control; 1..254 are source sessions; 255 is padding and never reaches callers.
 */
class ChannelFrame(val channel: Int, val payload: ByteArray) {
    init {
        require(channel in 0..255) { "channel $channel out of range" }
        require(payload.size <= RelayProtocol.MAX_PAYLOAD) { "payload of ${payload.size} bytes is too large" }
    }

    override fun equals(other: Any?): Boolean =
        other is ChannelFrame && other.channel == channel && other.payload.contentEquals(payload)

    override fun hashCode(): Int = 31 * channel + payload.contentHashCode()

    override fun toString(): String = "ChannelFrame(channel=$channel, ${payload.size} bytes)"

    companion object {
        const val MAGIC_0 = 0xD5
        const val MAGIC_1 = 0x52
        const val HEADER_SIZE = 7
    }
}

/** Reads [ChannelFrame]s; skips padding frames. Not thread-safe: one reader thread. */
class ChannelFrameReader(input: InputStream) {
    private val data = DataInputStream(input)

    /** The next frame, or null at a clean end of stream (between frames). */
    fun read(): ChannelFrame? {
        while (true) {
            val first = data.read()
            if (first < 0) return null
            val second = data.read()
            if (second < 0) throw EOFException("stream ended inside a frame header")
            if (first != ChannelFrame.MAGIC_0 || second != ChannelFrame.MAGIC_1) {
                throw RelayProtocolException("bad frame magic %02x %02x".format(first, second))
            }
            val channel = data.readUnsignedByte()
            val length = data.readInt()
            if (length < 0 || length > RelayProtocol.MAX_PAYLOAD) {
                throw RelayProtocolException("frame length $length out of range")
            }
            val payload = ByteArray(length)
            data.readFully(payload)
            if (channel == RelayProtocol.PAD_CHANNEL) continue
            return ChannelFrame(channel, payload)
        }
    }
}

/**
 * Writes [ChannelFrame]s, one `write` per frame, from any thread.
 *
 * A USB bulk read on the other side ends only on a short packet or a full buffer, and neither the
 * AOA gadget nor the host API sends a zero-length packet. A write that is an exact multiple of the
 * packet size would therefore sit unread until more data came. The writer appends a small padding
 * frame whenever a write would end on a packet boundary.
 */
class ChannelFrameWriter(private val output: OutputStream, private val packetSize: Int = FULL_SPEED_PACKET) {
    fun write(frame: ChannelFrame) {
        val size = ChannelFrame.HEADER_SIZE + frame.payload.size
        val padded = size % packetSize == 0
        val bytes = ByteArray(if (padded) size + PADDING.size else size)
        putHeader(bytes, 0, frame.channel, frame.payload.size)
        frame.payload.copyInto(bytes, ChannelFrame.HEADER_SIZE)
        if (padded) PADDING.copyInto(bytes, size)
        synchronized(this) {
            output.write(bytes)
            output.flush()
        }
    }

    fun write(channel: Int, payload: ByteArray) = write(ChannelFrame(channel, payload))

    companion object {
        /** 64 divides both the full-speed (64) and high-speed (512) bulk packet sizes. */
        const val FULL_SPEED_PACKET = 64

        private val PADDING = ByteArray(ChannelFrame.HEADER_SIZE + 1).also {
            putHeader(it, 0, RelayProtocol.PAD_CHANNEL, 1)
        }

        private fun putHeader(bytes: ByteArray, offset: Int, channel: Int, length: Int) {
            bytes[offset] = ChannelFrame.MAGIC_0.toByte()
            bytes[offset + 1] = ChannelFrame.MAGIC_1.toByte()
            bytes[offset + 2] = channel.toByte()
            bytes[offset + 3] = (length ushr 24).toByte()
            bytes[offset + 4] = (length ushr 16).toByte()
            bytes[offset + 5] = (length ushr 8).toByte()
            bytes[offset + 6] = length.toByte()
        }
    }
}
