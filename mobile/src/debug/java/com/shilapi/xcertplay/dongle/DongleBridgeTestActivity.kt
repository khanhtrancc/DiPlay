package com.shilapi.xcertplay.dongle

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.system.Os
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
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
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Debug-only end-to-end run of a CarPlay dongle on a rooted phone, driven entirely by the app: it
 * checks root, builds the USB gadget, runs `cpbridge`, and then speaks iAP2/MFi/AirPlay, showing
 * the CarPlay picture on this screen. No PC or adb scripts are needed — [DongleRootHost] does what
 * run.sh/setup.sh/stop.sh did. Every step is logged under tag "DiPlay-Dongle" and shown on screen.
 */
@android.annotation.TargetApi(26) // Os.if_nametoindex; this test needs a rooted phone with FunctionFS anyway.
class DongleBridgeTestActivity : Activity(), DongleProgressListener {
    private val surfaceReady = CountDownLatch(1)
    private val serviceReady = CountDownLatch(1)
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusView: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logTail = ArrayDeque<String>()
    @Volatile private var currentStepLine: String = "Đang khởi động…"
    @Volatile private var service: CarPlayVpnService? = null
    @Volatile private var airPlaySession: AirPlaySession? = null
    @Volatile private var iapSession: Iap2Session? = null
    private var sink: AndroidMediaSink? = null
    private lateinit var progress: DongleProgress
    private lateinit var rootHost: DongleRootHost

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

        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(WIDTH, HEIGHT)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = surfaceReady.countDown()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        surfaceView.setOnTouchListener { view, event -> onSurfaceTouch(view.width, view.height, event) }
        root.addView(surfaceView, FrameLayout.LayoutParams(MATCH, MATCH))

        statusView = TextView(this).apply {
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(24, 24, 24, 24)
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(statusView, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)

        progress = DongleProgress(this)
        rootHost = DongleRootHost(this, progress)

        bindService(Intent(this, CarPlayVpnService::class.java), connection, Context.BIND_AUTO_CREATE)
        Thread({ runDongle() }, "dongle-test").start()
    }

    override fun onDestroy() {
        iapSession?.close()
        service?.detach()
        unbindService(connection)
        sink?.close()
        try {
            rootHost.stop()
        } catch (e: Exception) {
            Log.w(DongleProgress.TAG, "teardown failed", e)
        }
        super.onDestroy()
    }

    // --- Progress UI (callbacks arrive on the worker thread) ---

    override fun onStep(step: DongleStep, state: DongleStepState, detail: String?) {
        val line = when (state) {
            DongleStepState.START -> "Bước ${step.number}/${DongleStep.count}: ${step.label}…"
            DongleStepState.OK -> "Bước ${step.number}/${DongleStep.count}: ${step.label} ✓" +
                (detail?.let { "  ($it)" } ?: "")
            DongleStepState.FAIL -> "LỖI ở bước ${step.number}/${DongleStep.count}: ${step.label}\n" +
                "→ ${step.hint}" + (detail?.let { "\n($it)" } ?: "")
        }
        currentStepLine = line
        pushLog(if (state == DongleStepState.FAIL) "✗ ${step.name}: ${detail ?: ""}" else "• ${step.name} ${state.name}")
        render(isFailure = state == DongleStepState.FAIL)
    }

    override fun onLog(line: String) {
        pushLog(line)
        render(isFailure = false)
    }

    private fun pushLog(line: String) {
        synchronized(logTail) {
            logTail.addLast(line)
            while (logTail.size > LOG_TAIL) logTail.removeFirst()
        }
    }

    private fun render(isFailure: Boolean) {
        val header = currentStepLine
        val tail = synchronized(logTail) { logTail.toList() }
        val text = buildString {
            append(header)
            append("\n\n")
            append(tail.joinToString("\n"))
        }
        mainHandler.post {
            statusView.setTextColor(if (isFailure) Color.rgb(255, 120, 120) else Color.WHITE)
            statusView.text = text
        }
    }

    private fun hideStatusSoon() {
        mainHandler.postDelayed({ statusView.visibility = View.GONE }, 1_500)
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

    // --- Bring-up ---

    private fun runDongle() {
        progress.log("dongle bring-up starting (app-driven, root)")
        try {
            if (!rootHost.checkRoot()) return
            if (!rootHost.prepareHelper()) return
            if (!rootHost.resetUsb()) return
            rootHost.disableHostScreen()
            if (!rootHost.awaitDonglePresent(DONGLE_WAIT_MS)) return
            if (!rootHost.setupGadget()) return
            if (!rootHost.startBridge()) return

            val socket = connectBridge() ?: return
            // cpbridge performs the 0x51 role switch right after we connect; the bridge log marks
            // ROLE_SWITCH and USB_ENABLE for us.
            progress.start(DongleStep.ROLE_SWITCH)

            val mfi = loadMfi()
            progress.log("MFi loaded: protocolMajor=${mfi.protocolMajor()}")

            progress.start(DongleStep.IAP2_LINK)
            val session = Iap2Session.openWireless(
                underlying = SocketDuplexByteStream(socket),
                traceContext = "dongle-bridge",
                onTrace = { progress.log("iap2: $it") },
            )
            iapSession = session
            if (!session.awaitReady(60_000)) {
                progress.fail(DongleStep.IAP2_LINK, "link not ready after 60s")
                return
            }
            progress.ok(DongleStep.IAP2_LINK)

            if (!authenticate(session, mfi)) return
            runCarPlayControl(session, mfi)
        } catch (e: Exception) {
            progress.log("FATAL ${e.javaClass.simpleName}: ${e.message}")
            Log.e(DongleProgress.TAG, "bring-up failed", e)
        }
    }

    private fun connectBridge(): Socket? {
        progress.start(DongleStep.BRIDGE_CONNECT)
        val deadline = System.currentTimeMillis() + BRIDGE_CONNECT_MS
        var last: Exception? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                val socket = Socket("127.0.0.1", DongleRootHost.PORT)
                socket.tcpNoDelay = true
                progress.ok(DongleStep.BRIDGE_CONNECT, "127.0.0.1:${DongleRootHost.PORT}")
                return socket
            } catch (e: Exception) {
                last = e
                Thread.sleep(250)
            }
        }
        progress.fail(DongleStep.BRIDGE_CONNECT, last?.message ?: "timeout")
        return null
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
        return LocalMfiAuthenticationClient.load(directory) { size -> progress.log("mfi signature requested size=$size") }
    }

    private fun authenticate(session: Iap2Session, mfi: LocalMfiAuthenticationClient): Boolean {
        progress.start(DongleStep.IDENTIFICATION)
        val first = session.recv(30_000) ?: run {
            progress.fail(DongleStep.IDENTIFICATION, "no message from dongle after 30s")
            return false
        }
        progress.log("first message: id=0x${first.messageId.hex()} payload=${first.payload.size}B")
        return when (first.messageId) {
            Iap2IdentificationClient.START_IDENTIFICATION -> {
                session.send(Iap2IdentificationClient.identificationInformation(identificationConfig()), 10_000)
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

    private fun runMfi(session: Iap2Session, mfi: LocalMfiAuthenticationClient): Boolean {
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

    private fun authenticateWithoutIdentification(session: Iap2Session, mfi: LocalMfiAuthenticationClient): Boolean {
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

    private fun runCarPlayControl(session: Iap2Session, mfi: LocalMfiAuthenticationClient) {
        session.send(Iap2WiredControlClient.powerSourceUpdate(500), 10_000)
        for (subscription in Iap2WiredControlClient.subscriptions()) session.send(subscription, 10_000)
        progress.log("power update and subscriptions sent")

        progress.start(DongleStep.CARPLAY_AVAILABLE)
        val identity = AirPlayIdentity.generate()
        var startSessionSent = false
        while (!session.isClosed) {
            val msg = session.recv(5_000) ?: continue
            progress.log("rx 0x${msg.messageId.hex()} payload=${msg.payload.size}B")
            if (msg.messageId != CARPLAY_AVAILABILITY) continue
            progress.log("  ${Iap2WiredControlClient.carPlayAvailabilitySummary(msg.payload)}")
            if (startSessionSent) continue
            progress.ok(DongleStep.CARPLAY_AVAILABLE)

            val config = airPlayConfig(identity)
            val boundPort = startAirPlayServer(config, identity, mfi) ?: return

            progress.start(DongleStep.START_SESSION)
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
            progress.ok(DongleStep.START_SESSION, "[$LINK_LOCAL]:$boundPort")
            progress.start(DongleStep.AIRPLAY_ACTIVE)
        }
        progress.log("iAP2 session closed")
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

    /** Binds the AirPlay listener to the gadget's NCM address and returns the bound port, or null. */
    private fun startAirPlayServer(
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        mfi: LocalMfiAuthenticationClient,
    ): Int? {
        progress.start(DongleStep.AIRPLAY_BIND)
        if (!surfaceReady.await(10, TimeUnit.SECONDS)) {
            progress.fail(DongleStep.AIRPLAY_BIND, "no surface (is the screen unlocked?)")
            return null
        }
        if (!serviceReady.await(10, TimeUnit.SECONDS)) {
            progress.fail(DongleStep.AIRPLAY_BIND, "CarPlayVpnService not bound")
            return null
        }
        val address = ncmAddress() ?: return null
        val mediaSink = AndroidMediaSink(
            surface = surfaceView.holder.surface,
            videoWidth = WIDTH,
            videoHeight = HEIGHT,
            context = applicationContext,
        )
        sink = mediaSink
        val carPlay = service ?: run {
            progress.fail(DongleStep.AIRPLAY_BIND, "service lost")
            return null
        }
        val result = carPlay.attachWireless(
            bindAddress = address,
            config = config,
            identity = identity,
            pairings = PairingStore(),
            mfi = mfi,
            listener = listener,
            media = CarPlayMediaEngine(mediaSink),
        )
        if (result !is CarPlayVpnService.AttachResult.Started) {
            progress.fail(DongleStep.AIRPLAY_BIND, "attach failed: $result")
            return null
        }
        val port = carPlay.boundPort()
        if (port == null) {
            progress.fail(DongleStep.AIRPLAY_BIND, "no bound port")
            return null
        }
        progress.ok(DongleStep.AIRPLAY_BIND, "port $port")
        return port
    }

    // NetworkInterface does not list the gadget interface to an app, so ask for its index by name.
    private fun ncmAddress(): InetAddress? {
        val name = intent.getStringExtra("iface") ?: "usb0"
        val index = Os.if_nametoindex(name)
        if (index <= 0) {
            progress.fail(DongleStep.AIRPLAY_BIND, "no interface $name")
            return null
        }
        progress.log("NCM interface $name index=$index")
        return Inet6Address.getByAddress(null, InetAddress.getByName(LINK_LOCAL).address, index)
    }

    private val listener = object : AirPlaySessionListener {
        override fun onTcpAccepted(event: AirPlayTcpAccepted) = progress.log("iPhone connected over TCP: $event")
        override fun onSessionActive(session: AirPlaySession) {
            airPlaySession = session
            progress.ok(DongleStep.AIRPLAY_ACTIVE)
            progress.start(DongleStep.FIRST_FRAME)
        }

        override fun onSessionEnded(session: AirPlaySession) {
            if (airPlaySession === session) airPlaySession = null
            progress.log("AirPlay session ended")
        }

        override fun onVideoFrameRendered(session: AirPlaySession) {
            progress.ok(DongleStep.FIRST_FRAME)
            hideStatusSoon()
        }

        override fun onTransportError(message: String) = progress.log("transport error: $message")
        override fun onDebugLog(message: String) = progress.log("airplay: $message")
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
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val LINK_LOCAL = "fe80::2"
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        private const val LOG_TAIL = 14
        private const val DONGLE_WAIT_MS = 30_000L
        private const val BRIDGE_CONNECT_MS = 8_000L
        private const val REQUEST_CERTIFICATE = 0xaa00
        private const val REQUEST_CHALLENGE = 0xaa02
        private const val AUTHENTICATION_SUCCEEDED = 0xaa05
        private const val AUTHENTICATION_FAILED = 0xaa04
        private const val CARPLAY_AVAILABILITY = 0x4300

        private fun Int.hex() = toString(16).padStart(4, '0')
    }
}
