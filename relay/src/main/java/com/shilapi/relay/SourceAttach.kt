package com.shilapi.relay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * How a source app joins the hub (docs/PHONE_RELAY.md, 3.5 and 3.6).
 *
 * The hub binds the source's service with [EXTRA_SOCKET] and a one-time [EXTRA_TOKEN]. The source
 * connects to that local socket (abstract namespace, never the network) and speaks [ChannelFrame]s:
 * channel 0 carries [SourceAttach] messages, [SESSION_CHANNEL] carries its [SessionMessage]s.
 * The hub maps [SESSION_CHANNEL] to the session's USB channel.
 */
sealed class SourceAttach {
    /** Source → hub, first frame: the token from the bind intent. */
    data class Attach(val version: Int, val token: String) : SourceAttach()

    /** Hub → source: accepted; session messages may flow. */
    data class Attached(val usbChannel: Int) : SourceAttach()

    /** Hub → source: refused; the hub closes the socket. */
    data class Refused(val reason: String) : SourceAttach()

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            when (this) {
                is Attach -> {
                    out.writeByte(TYPE_ATTACH); out.writeInt(version); out.writeUTF(token)
                }
                is Attached -> {
                    out.writeByte(TYPE_ATTACHED); out.writeByte(usbChannel)
                }
                is Refused -> {
                    out.writeByte(TYPE_REFUSED); out.writeUTF(reason)
                }
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        const val SESSION_CHANNEL = 1

        /** Intent extras of the hub's bind intent. */
        const val EXTRA_SOCKET = "com.shilapi.relay.extra.SOCKET"
        const val EXTRA_TOKEN = "com.shilapi.relay.extra.TOKEN"

        const val HUB_PACKAGE = "com.shilapi.relayhub"

        private const val TYPE_ATTACH = 1
        private const val TYPE_ATTACHED = 2
        private const val TYPE_REFUSED = 3

        fun decode(payload: ByteArray): SourceAttach {
            if (payload.isEmpty()) throw RelayProtocolException("empty attach message")
            try {
                DataInputStream(ByteArrayInputStream(payload)).use { input ->
                    return when (val type = input.readUnsignedByte()) {
                        TYPE_ATTACH -> Attach(input.readInt(), input.readUTF())
                        TYPE_ATTACHED -> Attached(input.readUnsignedByte())
                        TYPE_REFUSED -> Refused(input.readUTF())
                        else -> throw RelayProtocolException("unknown attach message $type")
                    }
                }
            } catch (_: EOFException) {
                throw RelayProtocolException("truncated attach message")
            }
        }
    }
}
