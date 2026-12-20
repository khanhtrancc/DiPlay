package com.shilapi.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbChunkInputStreamTest {
    @Test
    fun everyReadAsksForAWholeChunk() {
        val sizes = mutableListOf<Int>()
        val chunks = ArrayDeque(listOf(byteArrayOf(1, 2, 3), byteArrayOf(4), byteArrayOf(5, 6)))
        val stream = UsbChunkInputStream(chunkSize = 16) { buffer ->
            sizes += buffer.size
            val chunk = chunks.removeFirstOrNull() ?: return@UsbChunkInputStream -1
            chunk.copyInto(buffer)
            chunk.size
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), stream.readBytes())
        assertTrue(sizes.all { it == 16 })
    }

    @Test
    fun emptyChunksAreSkippedAndEndIsSticky() {
        var calls = 0
        val stream = UsbChunkInputStream(chunkSize = 8) { buffer ->
            calls++
            when (calls) {
                1 -> 0
                2 -> { buffer[0] = 9; 1 }
                else -> -1
            }
        }
        assertEquals(9, stream.read())
        assertEquals(-1, stream.read())
        assertEquals(-1, stream.read(ByteArray(4), 0, 4))
        assertEquals(3, calls)
    }

    @Test
    fun framesSurviveChunkBoundaries() {
        val frames = (0 until 20).map { ChannelFrame(it % 3, ByteArray(it * 37) { b -> b.toByte() }) }
        val bytes = java.io.ByteArrayOutputStream().also { out ->
            val writer = ChannelFrameWriter(out)
            frames.forEach(writer::write)
        }.toByteArray()
        var offset = 0
        val stream = UsbChunkInputStream(chunkSize = 13) { buffer ->
            if (offset >= bytes.size) return@UsbChunkInputStream -1
            val count = minOf(buffer.size, bytes.size - offset)
            bytes.copyInto(buffer, 0, offset, offset + count)
            offset += count
            count
        }
        val reader = ChannelFrameReader(stream)
        assertEquals(frames, generateSequence { reader.read() }.toList())
    }
}
