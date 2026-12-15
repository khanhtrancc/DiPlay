package com.shilapi.xcertplay.dongle

import android.system.Os
import com.shilapi.xcertplay.iap2.message.Iap2AuthenticationMessages
import com.shilapi.xcertplay.iap2.message.Iap2CarPlayMessages
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.transport.Iap2ArtworkTransfer
import com.shilapi.xcertplay.transport.Iap2IdentificationClient
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WiredControlClient
import com.shilapi.xcertplay.transport.SocketDuplexByteStream
import java.io.Closeable
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket

/** What the dongle is told to connect AirPlay to in CarPlayStartSession (0x4301). */
data class DongleAirPlayEndpoint(
    val port: Int,
    val publicKeyHex: String,
    val sourceVersion: String,
    val deviceIdentifier: String,
)

/**
 * The CarPlay bring-up over a wireless CarPlay dongle on a rooted phone, shared by the CarPlay
 * screen ([com.shilapi.xcertplay.orchestration.CarPlayController]) and the debug test screen. It
 * follows dongle/PROTOCOL.md: the USB gadget and cpbridge ([DongleRootHost]), then iAP2 over the
 * cpbridge TCP socket (§2), and the CarPlay invitation that sends the dongle to AirPlay on the NCM
 * link (§3, §4). The caller starts the AirPlay listener itself, because the two screens attach it
 * differently.
 *
 * Every step is reported through [progress]; a `false`/`null` return means that step has already
 * been reported as failed.
 */
@android.annotation.TargetApi(26) // Os.if_nametoindex; the dongle mode needs a rooted modern phone.
class DongleCarPlayLink(
    private val rootHost: DongleRootHost,
    private val progress: DongleProgress,
    private val usb: DongleUsbConfig = DongleUsbConfig(),
) : Closeable {
    @Volatile private var socket: Socket? = null
    @Volatile var session: Iap2Session? = null
        private set
    @Volatile private var closed = false

    /** Steps ROOT_CHECK … BRIDGE_CONNECT: USB gadget up, cpbridge running, the app connected to it. */
    fun openBridge(dongleWaitMillis: Long = DONGLE_WAIT_MS, isCancelled: () -> Boolean = { false }): Socket? {
        if (!rootHost.checkRoot() || isCancelled()) return null
        if (!rootHost.prepareHelper() || isCancelled()) return null
        if (!rootHost.resetUsb() || isCancelled()) return null
        rootHost.disableHostScreen()
        if (!rootHost.awaitDonglePresent(dongleWaitMillis) { isCancelled() || closed } || isCancelled()) return null
        if (!rootHost.setupGadget() || isCancelled()) return null
        if (!rootHost.startBridge() || isCancelled()) return null
        return connectBridge(isCancelled)
    }

    private fun connectBridge(isCancelled: () -> Boolean): Socket? {
        progress.start(DongleStep.BRIDGE_CONNECT)
        val deadline = System.currentTimeMillis() + BRIDGE_CONNECT_MS
        var last: Exception? = null
        while (System.currentTimeMillis() < deadline && !isCancelled() && !closed) {
            try {
                val connected = Socket(InetAddress.getByName("127.0.0.1"), usb.bridgePort)
                connected.tcpNoDelay = true
                socket = connected
                if (closed) {
                    runCatching { connected.close() }
                    return null
                }
                progress.ok(DongleStep.BRIDGE_CONNECT, "127.0.0.1:${usb.bridgePort}")
                // cpbridge performs the 0x51 role switch right after we connect; its log marks
                // ROLE_SWITCH and USB_ENABLE.
                progress.start(DongleStep.ROLE_SWITCH)
                return connected
            } catch (e: Exception) {
                last = e
                Thread.sleep(250)
            }
        }
        progress.fail(DongleStep.BRIDGE_CONNECT, last?.message ?: "timeout")
        return null
    }

    /** STEP IAP2_LINK. Opens the iAP2 link layer on the cpbridge socket. */
    fun openIap2(
        socket: Socket,
        onTrace: (String) -> Unit = { progress.log("iap2: $it") },
        onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
    ): Iap2Session? {
        progress.start(DongleStep.IAP2_LINK)
        val opened = Iap2Session.openWireless(
            underlying = SocketDuplexByteStream(socket),
            traceContext = "dongle-bridge",
            onTrace = onTrace,
            onArtwork = onArtwork,
        )
        session = opened
        if (closed) {
            opened.close()
            return null
        }
        if (!opened.awaitReady(IAP2_READY_MS)) {
            progress.fail(DongleStep.IAP2_LINK, "link not ready after ${IAP2_READY_MS / 1000}s")
            return null
        }
        progress.ok(DongleStep.IAP2_LINK)
        return opened
    }

    /**
     * Steps IDENTIFICATION and MFI_AUTH. The dongle either asks for identification first or skips
     * straight to the MFi certificate request (0xAA00); both are handled.
     */
    fun authenticate(session: Iap2Session, mfi: MfiAuthenticator, identification: Iap2IdentificationConfig): Boolean {
        progress.start(DongleStep.IDENTIFICATION)
        val first = session.recv(30_000) ?: run {
            progress.fail(DongleStep.IDENTIFICATION, "no message from dongle after 30s")
            return false
        }
        progress.log("first message: id=0x${first.messageId.hex()} payload=${first.payload.size}B")
        return when (first.messageId) {
            Iap2IdentificationClient.START_IDENTIFICATION -> {
                session.send(Iap2IdentificationClient.identificationInformation(identification), 10_000)
                val response = session.recv(15_000) ?: run {
                    progress.fail(DongleStep.IDENTIFICATION, "no identification response")
                    return false
                }
                progress.log("identification response: 0x${response.messageId.hex()}")
                if (response.messageId == Iap2IdentificationClient.IDENTIFICATION_REJECTED) {
                    progress.fail(DongleStep.IDENTIFICATION, "rejected")
                    return false
                }
                progress.ok(DongleStep.IDENTIFICATION)
                runMfi(session, mfi)
            }

            REQUEST_CERTIFICATE -> {
                progress.ok(DongleStep.IDENTIFICATION, "dongle skipped to MFi (0xAA00)")
                authenticateWithoutIdentification(session, mfi)
            }

            else -> {
                progress.fail(DongleStep.IDENTIFICATION, "unexpected first message 0x${first.messageId.hex()}")
                false
            }
        }
    }

    private fun runMfi(session: Iap2Session, mfi: MfiAuthenticator): Boolean {
        progress.start(DongleStep.MFI_AUTH)
        return try {
            Iap2MfiAuthenticationClient(mfi).run(session, 30_000) { progress.log("mfi: $it") }
            progress.ok(DongleStep.MFI_AUTH)
            true
        } catch (e: Exception) {
            progress.fail(DongleStep.MFI_AUTH, "${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun authenticateWithoutIdentification(session: Iap2Session, mfi: MfiAuthenticator): Boolean {
        progress.start(DongleStep.MFI_AUTH)
        try {
            session.send(Iap2AuthenticationMessages.accessoryCertificate(mfi.readCertificate(4096)), 10_000)
            while (true) {
                val msg = session.recv(30_000) ?: error("timeout waiting for MFi")
                when (msg.messageId) {
                    REQUEST_CHALLENGE -> {
                        val challenge = msg.body().asList().firstOrNull()?.payload ?: error("no challenge data")
                        session.send(Iap2AuthenticationMessages.response(mfi.signChallenge(challenge)), 10_000)
                    }

                    AUTHENTICATION_SUCCEEDED -> {
                        progress.ok(DongleStep.MFI_AUTH)
                        return true
                    }

                    AUTHENTICATION_FAILED -> error("MFi authentication FAILED")
                }
            }
        } catch (e: Exception) {
            progress.fail(DongleStep.MFI_AUTH, "${e.javaClass.simpleName}: ${e.message}")
            return false
        }
    }

    /**
     * Steps CARPLAY_AVAILABLE, AIRPLAY_BIND (through [startAirPlay]) and START_SESSION, then keeps
     * the iAP2 control channel alive until it closes or [isCancelled]. Every other control message
     * goes to [onIncoming] (Now Playing, route guidance, …). Returns how the control ended.
     */
    fun runControl(
        session: Iap2Session,
        startAirPlay: () -> DongleAirPlayEndpoint?,
        onIncoming: (Iap2Frame) -> Unit = {},
        onStartSessionSent: () -> Unit = {},
        isCancelled: () -> Boolean = { false },
        availableCurrentMilliAmps: Int = DONGLE_POWER_MILLI_AMPS,
    ): ControlEnd {
        session.send(Iap2WiredControlClient.powerSourceUpdate(availableCurrentMilliAmps), 10_000)
        for (subscription in Iap2WiredControlClient.subscriptions()) session.send(subscription, 10_000)
        progress.log("power update and subscriptions sent")

        progress.start(DongleStep.CARPLAY_AVAILABLE)
        var startSessionSent = false
        while (!session.isClosed && !isCancelled() && !closed) {
            val msg = session.recv(5_000) ?: continue
            if (msg.messageId != CARPLAY_AVAILABILITY) {
                onIncoming(msg)
                continue
            }
            progress.log("rx 0x4300 ${Iap2WiredControlClient.carPlayAvailabilitySummary(msg.payload)}")
            if (startSessionSent) continue
            progress.ok(DongleStep.CARPLAY_AVAILABLE)

            val endpoint = startAirPlay() ?: return ControlEnd.FAILED

            progress.start(DongleStep.START_SESSION)
            session.send(
                Iap2CarPlayMessages.startSession(
                    wiredIpv6Addresses = listOf(LINK_LOCAL),
                    airPlayPort = endpoint.port,
                    publicKey = endpoint.publicKeyHex,
                    sourceVersion = endpoint.sourceVersion,
                    deviceIdentifier = endpoint.deviceIdentifier,
                ),
                10_000,
            )
            startSessionSent = true
            progress.ok(DongleStep.START_SESSION, "[$LINK_LOCAL]:${endpoint.port}")
            onStartSessionSent()
            progress.start(DongleStep.AIRPLAY_ACTIVE)
        }
        progress.log("iAP2 control ended closed=${session.isClosed} cancelled=${isCancelled() || closed}")
        return if (session.isClosed && !isCancelled() && !closed) ControlEnd.CHANNEL_CLOSED else ControlEnd.CANCELLED
    }

    /**
     * The scoped NCM link-local address the AirPlay listener binds to. NetworkInterface does not
     * list the gadget interface to an app, so its index is asked for by name. Reports AIRPLAY_BIND
     * as failed and returns null when the interface is missing.
     */
    fun ncmAddress(): InetAddress? {
        val name = usb.ncmInterface
        val index = try {
            Os.if_nametoindex(name)
        } catch (e: Exception) {
            0
        }
        if (index <= 0) {
            progress.fail(DongleStep.AIRPLAY_BIND, "no interface $name")
            return null
        }
        progress.log("NCM interface $name index=$index")
        return Inet6Address.getByAddress(null, InetAddress.getByName(LINK_LOCAL).address, index)
    }

    /** Closes the iAP2 link and the cpbridge socket; the USB state is handed back by [DongleRootHost.stop]. */
    override fun close() {
        closed = true
        runCatching { session?.close() }
        runCatching { socket?.close() }
        session = null
        socket = null
    }

    enum class ControlEnd { CHANNEL_CLOSED, CANCELLED, FAILED }

    companion object {
        /** The AirPlay listener's address on the NCM link, fixed by the CarPlay wired protocol. */
        const val LINK_LOCAL = "fe80::2"
        const val DONGLE_WAIT_MS = 30_000L
        private const val BRIDGE_CONNECT_MS = 8_000L
        private const val IAP2_READY_MS = 60_000L
        /** What the verified bring-up announced; a dongle draws its power from the USB port anyway. */
        private const val DONGLE_POWER_MILLI_AMPS = 500
        private const val REQUEST_CERTIFICATE = 0xaa00
        private const val REQUEST_CHALLENGE = 0xaa02
        private const val AUTHENTICATION_SUCCEEDED = 0xaa05
        private const val AUTHENTICATION_FAILED = 0xaa04
        private const val CARPLAY_AVAILABILITY = 0x4300

        private fun Int.hex() = toString(16).padStart(4, '0')
    }
}
