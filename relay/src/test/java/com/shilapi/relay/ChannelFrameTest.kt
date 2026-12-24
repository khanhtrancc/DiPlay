package com.shilapi.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

class ChannelFrameTest {
    private fun written(vararg frames: ChannelFrame): ByteArray {
        val bytes = ByteArrayOutputStream()
        val writer = ChannelFrameWriter(bytes)
        frames.forEach(writer::write)
        return bytes.toByteArray()
    }

    private fun readAll(bytes: ByteArray, input: InputStream = ByteArrayInputStream(bytes)): List<ChannelFrame> {
        val reader = ChannelFrameReader(input)
        return generateSequence { reader.read() }.toList()
    }

    @Test
    fun framesRoundTrip() {
        val frames = listOf(
            ChannelFrame(0, byteArrayOf(1, 2, 3)),
            ChannelFrame(1, ByteArray(0)),
            ChannelFrame(254, ByteArray(100_000) { it.toByte() }),
        )
        assertEquals(frames, readAll(written(*frames.toTypedArray())))
    }

    @Test
    fun headerIsMagicChannelAndBigEndianLength() {
        val bytes = written(ChannelFrame(3, ByteArray(0x0102)))
        assertEquals(0xD5, bytes[0].toInt() and 0xFF)
        assertEquals(0x52, bytes[1].toInt() and 0xFF)
        assertEquals(3, bytes[2].toInt())
        assertEquals(listOf(0, 0, 1, 2), bytes.slice(3..6).map { it.toInt() })
    }

    @Test
    fun writeEndingOnPacketBoundaryGetsPaddingThatReaderSkips() {
        // 7-byte header + 57-byte payload = 64 bytes: exactly one full-speed packet.
        val frame = ChannelFrame(1, ByteArray(57) { 7 })
        val bytes = written(frame)
        assertNotEquals(0, bytes.size % 64)
        assertEquals(72, bytes.size)
        assertEquals(listOf(frame), readAll(bytes))
    }

    @Test
    fun noWriteEndsOnAPacketBoundary() {
        for (payload in 0..2048) {
            val bytes = written(ChannelFrame(1, ByteArray(payload)))
            assertNotEquals("payload $payload", 0, bytes.size % 64)
        }
    }

    @Test
    fun readerHandlesBytesArrivingOneAtATime() {
        val frames = listOf(ChannelFrame(0, byteArrayOf(9, 8)), ChannelFrame(2, ByteArray(57)))
        val bytes = written(*frames.toTypedArray())
        val trickle = object : InputStream() {
            var index = 0
            override fun read(): Int = if (index < bytes.size) bytes[index++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val value = read()
                if (value < 0) return -1
                b[off] = value.toByte()
                return 1
            }
        }
        assertEquals(frames, readAll(bytes, trickle))
    }

    @Test
    fun cleanEndBetweenFramesIsNull() {
        assertNull(ChannelFrameReader(ByteArrayInputStream(ByteArray(0))).read())
    }

    @Test
    fun endInsideAFrameThrows() {
        val bytes = written(ChannelFrame(1, ByteArray(10)))
        assertThrows(EOFException::class.java) { readAll(bytes.copyOf(bytes.size - 1)) }
        assertThrows(EOFException::class.java) { readAll(bytes.copyOf(1)) }
    }

    @Test
    fun damagedBytesAreSkippedUpToTheNextFrame() {
        val good = listOf(ChannelFrame(1, ByteArray(300) { 9 }), ChannelFrame(0, byteArrayOf(4, 5)))
        val garbage = ByteArray(1000) { (it * 31).toByte() }
        // Half a magic just before a real header, and a header with an impossible length.
        val traps = byteArrayOf(0xD5.toByte(), 0x52, 1, 0x7F, 0, 0, 0, 0xD5.toByte())
        var skipped = 0
        val reader = ChannelFrameReader(ByteArrayInputStream(garbage + traps + written(*good.toTypedArray()))) { skipped += it }
        assertEquals(good, generateSequence { reader.read() }.toList())
        assertEquals(garbage.size + traps.size, skipped)
    }

    @Test
    fun aLostChunkCostsFramesButNotTheLink() {
        val frames = List(50) { ChannelFrame(1, ByteArray(1000) { index -> (it + index).toByte() }) }
        val bytes = written(*frames.toTypedArray())
        val damaged = bytes.copyOfRange(0, 10_300) + bytes.copyOfRange(20_000, bytes.size)
        val read = readAll(damaged)
        assertEquals(frames.takeLast(25), read.takeLast(25))
        assertEquals(frames.take(10), read.take(10))
    }

    @Test
    fun endlessGarbageEndsTheLink() {
        val garbage = object : InputStream() {
            override fun read(): Int = 1
        }
        assertThrows(RelayProtocolException::class.java) { ChannelFrameReader(garbage).read() }
    }

    @Test
    fun frameRejectsOutOfRangeChannel() {
        assertThrows(IllegalArgumentException::class.java) { ChannelFrame(256, ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { ChannelFrame(-1, ByteArray(0)) }
    }
}
