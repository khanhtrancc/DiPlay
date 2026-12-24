package com.shilapi.relay

import java.io.IOException

/**
 * A USB bulk read that gets over short disturbances: a failed read is tried again for up to [patienceMs] before
 * the link counts as broken. Unplugging closes the link, so it does not wait here.
 */
class RetryingRead(
    private val closed: () -> Boolean,
    private val patienceMs: Long = PATIENCE_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: (Long) -> Unit = Thread::sleep,
    /** Reads into the buffer and returns the count, or a negative number on failure. */
    private val read: (ByteArray) -> Int,
) : (ByteArray) -> Int {
    /** The byte count, or -1 once the link is closed. */
    override fun invoke(buffer: ByteArray): Int {
        var failingSince = -1L
        while (true) {
            val count = read(buffer)
            if (count >= 0) return count
            if (closed()) return -1
            val now = clockMs()
            if (failingSince < 0) failingSince = now
            if (now - failingSince >= patienceMs) throw IOException("USB bulk read failed for ${now - failingSince} ms")
            sleep(RETRY_MS)
        }
    }

    companion object {
        const val PATIENCE_MS = 1000L
        const val RETRY_MS = 20L
    }
}
