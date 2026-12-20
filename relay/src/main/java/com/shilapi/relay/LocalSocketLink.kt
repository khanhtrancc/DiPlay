package com.shilapi.relay

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.InputStream
import java.io.OutputStream

/** A [RelayUsbLink] over a local (Unix domain) socket between the hub and a source app. */
class LocalSocketLink(val socket: LocalSocket) : RelayUsbLink {
    override val input: InputStream = socket.inputStream
    override val output: OutputStream = socket.outputStream

    /** Uid of the app on the other end. */
    val peerUid: Int get() = socket.peerCredentials.uid

    override fun close() {
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        socket.close()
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
