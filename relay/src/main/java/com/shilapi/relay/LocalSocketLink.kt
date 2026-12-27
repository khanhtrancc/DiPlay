package com.shilapi.relay

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.InputStream
import java.io.OutputStream

/** A [RelayUsbLink] over a local (Unix domain) socket between the hub and a source app. */
class LocalSocketLink(val socket: LocalSocket) : RelayUsbLink {
    override val input: InputStream = socket.inputStream
    override val output: OutputStream = Unflushed(socket.outputStream)

    /** Uid of the app on the other end. */
    val peerUid: Int get() = socket.peerCredentials.uid

    override fun close() {
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        socket.close()
    }

    /**
     * Android's own flush of a local socket sleeps 10 ms at a time until the other side has read everything, which
     * held a source to about 95 messages a second. Writes go straight to the kernel, so there is nothing to flush.
     */
    private class Unflushed(private val output: OutputStream) : OutputStream() {
        override fun write(b: Int) = output.write(b)

        override fun write(b: ByteArray, off: Int, len: Int) = output.write(b, off, len)

        override fun flush() = Unit

        override fun close() = output.close()
    }

    companion object {
        fun connect(name: String): LocalSocketLink {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
            } catch (error: Throwable) {
                socket.close()
                throw error
            }
            return LocalSocketLink(socket)
        }
    }
}
