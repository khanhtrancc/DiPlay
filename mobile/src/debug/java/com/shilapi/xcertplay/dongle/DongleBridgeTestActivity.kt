package com.shilapi.xcertplay.dongle

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.system.Os
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.iap2.message.Iap2AuthenticationMessages
import com.shilapi.xcertplay.iap2.message.Iap2CarPlayMessages
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.transport.Iap2IdentificationClient
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WiredControlClient
import com.shilapi.xcertplay.transport.SocketDuplexByteStream
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Debug-only end-to-end test of a CarPlay dongle: iAP2 through `cpbridge` on localhost, AirPlay on
 * the kernel CDC-NCM interface of the USB gadget, and the CarPlay picture on this screen.
 */
@android.annotation.TargetApi(26) // Os.if_nametoindex; this test needs a rooted phone with FunctionFS anyway.
class DongleBridgeTestActivity : Activity() {
    private val surfaceReady = CountDownLatch(1)
    private val serviceReady = CountDownLatch(1)
    private lateinit var surfaceView: SurfaceView
    @Volatile private var service: CarPlayVpnService? = null
    @Volatile private var airPlaySession: AirPlaySession? = null
    @Volatile private var iapSession: Iap2Session? = null
    private var sink: AndroidMediaSink? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as CarPlayVpnService.LocalBinder).service
            serviceReady.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(WIDTH, HEIGHT)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = surfaceReady.countDown()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        surfaceView.setOnTouchListener { view, event -> onSurfaceTouch(view.width, view.height, event) }
        setContentView(surfaceView)
        bindService(Intent(this, CarPlayVpnService::class.java), connection, Context.BIND_AUTO_CREATE)
        val port = intent.getIntExtra("port", 19876)
        Thread({ runTest(port) }, "dongle-test").start()
    }

    override fun onDestroy() {
        iapSession?.close()
        service?.detach()
        unbindService(connection)
        sink?.close()
        super.onDestroy()
    }

    private fun onSurfaceTouch(width: Int, height: Int, event: MotionEvent): Boolean {
        val session = airPlaySession ?: return true
        val lifted = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        val contact = AirPlayContact(
            id = 0,
            x = (event.x / width).toDouble().coerceIn(0.0, 1.0),
            y = (event.y / height).toDouble().coerceIn(0.0, 1.0),
            down = !lifted,
        )
        // The HID report is written to a socket, which must not happen on the main thread.
        Thread { session.sendTouch(listOf(contact)) }.start()
        return true
    }

    private fun runTest(port: Int) {
        log("dongle bridge test starting, connecting to localhost:$port")
        try {
            val mfi = loadMfi()
            log("MFi loaded: protocolMajor=${mfi.protocolMajor()}")

            val socket = Socket("127.0.0.1", port)
            socket.tcpNoDelay = true
            log("connected to bridge socket")

            val session = Iap2Session.openWireless(
                underlying = SocketDuplexByteStream(socket),
                traceContext = "dongle-bridge",
                onTrace = { log("iap2: $it") },
            )
            iapSession = session
            check(session.awaitReady(60_000)) { "iAP2 link not ready after 60s" }
            log("iAP2 link ready")

            authenticate(session, mfi)
            log("*** MFi AUTHENTICATION SUCCEEDED ***")
            runCarPlayControl(session, mfi)
        } catch (e: Exception) {
            Log.e(TAG, "ERROR: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    private fun loadMfi(): LocalMfiAuthenticationClient {
        val directory = File(noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY)
        if (!directory.isDirectory) {
            check(directory.mkdirs()) { "cannot create $directory" }
            for (name in listOf("identity.pk8", "certificate.p7b")) {
                assets.open("${LocalMfiAuthenticationClient.DIRECTORY}/$name").use { input ->
                    File(directory, name).outputStream().use(input::copyTo)
                }
            }
        }
        return LocalMfiAuthenticationClient.load(directory) { size -> log("mfi signature requested size=$size") }
    }

    private fun authenticate(session: Iap2Session, mfi: LocalMfiAuthenticationClient) {
        val first = session.recv(30_000) ?: error("no message from dongle after 30s")
        log("first message: id=0x${first.messageId.hex()} payload=${first.payload.size}B")
        when (first.messageId) {
            Iap2IdentificationClient.START_IDENTIFICATION -> {
                session.send(Iap2IdentificationClient.identificationInformation(identificationConfig()), 10_000)
                val response = session.recv(15_000) ?: error("no identification response")
                log("identification response: 0x${response.messageId.hex()}")
                check(response.messageId != Iap2IdentificationClient.IDENTIFICATION_REJECTED) { "identification rejected" }
                Iap2MfiAuthenticationClient(mfi).run(session, 30_000) { log("mfi: $it") }
            }

            REQUEST_CERTIFICATE -> authenticateWithoutIdentification(session, mfi)
            else -> error("unexpected first message: 0x${first.messageId.hex()}")
        }
    }

    private fun authenticateWithoutIdentification(session: Iap2Session, mfi: LocalMfiAuthenticationClient) {
        session.send(Iap2AuthenticationMessages.accessoryCertificate(mfi.readCertificate(4096)), 10_000)
        while (true) {
            val msg = session.recv(30_000) ?: error("timeout waiting for MFi")
            when (msg.messageId) {
                REQUEST_CHALLENGE -> {
                    val challenge = msg.body().asList().firstOrNull()?.payload ?: error("no challenge data")
                    session.send(Iap2AuthenticationMessages.response(mfi.signChallenge(challenge)), 10_000)
                }

                AUTHENTICATION_SUCCEEDED -> return
                AUTHENTICATION_FAILED -> error("MFi authentication FAILED")
            }
        }
    }

    private fun runCarPlayControl(session: Iap2Session, mfi: LocalMfiAuthenticationClient) {
        session.send(Iap2WiredControlClient.powerSourceUpdate(500), 10_000)
        for (subscription in Iap2WiredControlClient.subscriptions()) session.send(subscription, 10_000)
        log("power update and subscriptions sent")

        val identity = AirPlayIdentity.generate()
        var startSessionSent = false
        while (!session.isClosed) {
            val msg = session.recv(5_000) ?: continue
            log("rx 0x${msg.messageId.hex()} payload=${msg.payload.size}B")
            if (msg.messageId != CARPLAY_AVAILABILITY) continue
            log("  ${Iap2WiredControlClient.carPlayAvailabilitySummary(msg.payload)}")
            if (startSessionSent) continue

            val config = airPlayConfig(identity)
            val boundPort = startAirPlayServer(config, identity, mfi)
            session.send(
                Iap2CarPlayMessages.startSession(
                    wiredIpv6Addresses = listOf(LINK_LOCAL),
                    airPlayPort = boundPort,
                    publicKey = identity.publicKeyHex,
                    sourceVersion = config.sourceVersion,
                    deviceIdentifier = config.deviceId,
                ),
                10_000,
            )
            startSessionSent = true
            log("*** SENT CarPlayStartSession: [$LINK_LOCAL]:$boundPort ***")
        }
        log("iAP2 session closed")
    }

    private fun airPlayConfig(identity: AirPlayIdentity): AirPlayConfig {
        val deviceId = identity.publicKey.take(6).toByteArray()
            .also { it[0] = ((it[0].toInt() and 0xfc) or 0x02).toByte() }
            .joinToString(":") { "%02X".format(it.toInt() and 0xff) }
        return AirPlayConfig(
            deviceName = "DiPlay",
            deviceId = deviceId,
            btMac = deviceId,
            sourceVersion = "950.7.1",
            main = AirPlayDisplayConfig(
                widthPixels = WIDTH,
                heightPixels = HEIGHT,
                widthPhysicalMm = 200,
                heightPhysicalMm = 112,
                fps = 30,
            ),
            manufacturer = "DiPlay",
            model = "DiPlay",
            oemLabel = "DiPlay",
            // What a car head unit offers: the dongle opened no audio stream with 48 kHz and no microphone.
            entertainmentSampleRate = 44_100,
            microphone = true,
        )
    }

    /** Binds the AirPlay listener to the gadget's NCM address and returns the bound port. */
    private fun startAirPlayServer(
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        mfi: LocalMfiAuthenticationClient,
    ): Int {
        check(surfaceReady.await(10, TimeUnit.SECONDS)) { "no surface (is the screen unlocked?)" }
        check(serviceReady.await(10, TimeUnit.SECONDS)) { "CarPlayVpnService not bound" }
        val address = ncmAddress()
        val mediaSink = AndroidMediaSink(
            surface = surfaceView.holder.surface,
            videoWidth = WIDTH,
            videoHeight = HEIGHT,
            context = applicationContext,
        )
        sink = mediaSink
        val carPlay = checkNotNull(service)
        val result = carPlay.attachWireless(
            bindAddress = address,
            config = config,
            identity = identity,
            pairings = PairingStore(),
            mfi = mfi,
            listener = listener,
            media = CarPlayMediaEngine(mediaSink),
        )
        check(result is CarPlayVpnService.AttachResult.Started) { "AirPlay listener failed: $result" }
        return checkNotNull(carPlay.boundPort())
    }

    // NetworkInterface does not list the gadget interface to an app, so ask for its index by name.
    private fun ncmAddress(): InetAddress {
        val name = intent.getStringExtra("iface") ?: "usb0"
        val index = Os.if_nametoindex(name)
        check(index > 0) { "no interface $name" }
        log("NCM interface $name index=$index")
        return Inet6Address.getByAddress(null, InetAddress.getByName(LINK_LOCAL).address, index)
    }

    private val listener = object : AirPlaySessionListener {
        override fun onTcpAccepted(event: AirPlayTcpAccepted) = log("*** iPhone connected over TCP: $event ***")
        override fun onSessionActive(session: AirPlaySession) {
            airPlaySession = session
            log("*** AirPlay session active ***")
        }

        override fun onSessionEnded(session: AirPlaySession) {
            if (airPlaySession === session) airPlaySession = null
            log("AirPlay session ended")
        }

        override fun onVideoFrameRendered(session: AirPlaySession) = log("*** video frame rendered ***")
        override fun onTransportError(message: String) = log("transport error: $message")
        override fun onDebugLog(message: String) = log("airplay: $message")
    }

    private fun identificationConfig() = Iap2IdentificationConfig(
        name = "DiPlay",
        modelIdentifier = "DiPlay1,1",
        manufacturer = "DiPlay",
        serialNumber = "DIPLAY0001",
        firmwareVersion = "1.0",
        hardwareVersion = "1.0",
        carPlayUsbInterfaceNumber = 0,
    )

    companion object {
        private const val TAG = "DongleBridge"
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val LINK_LOCAL = "fe80::2"
        private const val REQUEST_CERTIFICATE = 0xaa00
        private const val REQUEST_CHALLENGE = 0xaa02
        private const val AUTHENTICATION_SUCCEEDED = 0xaa05
        private const val AUTHENTICATION_FAILED = 0xaa04
        private const val CARPLAY_AVAILABILITY = 0x4300

        private fun log(msg: String) {
            Log.i(TAG, msg)
        }

        private fun Int.hex() = toString(16).padStart(4, '0')
    }
}
