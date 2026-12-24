package com.shilapi.relay

import android.content.Context
import android.content.Intent
import java.io.Closeable
import java.io.IOException

/**
 * The source app's end of a session: connects to the hub named in the bind [Intent], proves itself
 * with the token, checks that the peer is the hub, then exchanges [SessionMessage]s with the head unit.
 */
class SourceClient private constructor(private val connection: RelayConnection) : Closeable {

    /** The next message from the head unit, or null when the hub closed the session. */
    fun read(): SessionMessage? {
        while (true) {
            val frame = connection.read() ?: return null
            if (frame.channel != SourceAttach.SESSION_CHANNEL) continue
            try {
                return SessionMessage.decode(frame.payload)
            } catch (_: RelayProtocolException) {
                // Damaged on the way; not worth ending CarPlay or Android Auto for.
            }
        }
    }

    fun send(message: SessionMessage) = connection.send(SourceAttach.SESSION_CHANNEL, message.encode())

    /** Sends media or input that is already encoded as a session message. */
    fun sendRaw(payload: ByteArray) = connection.send(SourceAttach.SESSION_CHANNEL, payload)

    override fun close() = connection.close()

    companion object {
        /**
         * Connects for the bind [intent]. [pinnedHubSha256] holds the SHA-256 of the hub's signing
         * certificate in lower-case hex; empty accepts any app installed as the hub's package.
         */
        fun connect(context: Context, intent: Intent, pinnedHubSha256: Set<String>): SourceClient {
            val socketName = intent.getStringExtra(SourceAttach.EXTRA_SOCKET)
                ?: throw IOException("bind intent has no hub socket")
            val token = intent.getStringExtra(SourceAttach.EXTRA_TOKEN)
                ?: throw IOException("bind intent has no token")
            val link = LocalSocketLink.connect(socketName)
            try {
                HubIdentity.problem(context, link.peerUid, pinnedHubSha256)?.let { throw IOException(it) }
                val connection = RelayConnection(link)
                connection.send(RelayProtocol.CONTROL_CHANNEL, SourceAttach.Attach(RelayProtocol.VERSION, token).encode())
                val answer = connection.read() ?: throw IOException("hub closed the socket before answering")
                when (val message = SourceAttach.decode(answer.payload)) {
                    is SourceAttach.Attached -> return SourceClient(connection)
                    is SourceAttach.Refused -> throw IOException("hub refused: ${message.reason}")
                    is SourceAttach.Attach -> throw IOException("unexpected attach from the hub")
                }
            } catch (error: Throwable) {
                link.close()
                throw error
            }
        }
    }
}
