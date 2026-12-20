package com.shilapi.relay

import java.io.InputStream

/**
 * An [InputStream] over a USB bulk endpoint that always reads whole [chunkSize] buffers.
 * [readChunk] fills the array it is given and returns the byte count, or -1 at the end.
 */
class UsbChunkInputStream(
    chunkSize: Int = RelayProtocol.USB_CHUNK,
    private val readChunk: (ByteArray) -> Int,
) : InputStream() {
    private val buffer = ByteArray(chunkSize)
    private var position = 0
    private var limit = 0
    private var ended = false

    private fun fill(): Boolean {
        while (position >= limit) {
            if (ended) return false
            val count = readChunk(buffer)
            if (count < 0) {
                ended = true
                return false
            }
            position = 0
            limit = count
        }
        return true
    }

    override fun read(): Int = if (fill()) buffer[position++].toInt() and 0xFF else -1

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        if (!fill()) return -1
        val count = minOf(len, limit - position)
        buffer.copyInto(b, off, position, position + count)
        position += count
        return count
    }

    override fun available(): Int = limit - position
}
