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
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.network.CarPlayVpnService
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.io.File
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
    private var sink: AndroidMediaSink? = null
    private lateinit var progress: DongleProgress
    private lateinit var rootHost: DongleRootHost
    private lateinit var link: DongleCarPlayLink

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
        val usb = DongleUsbConfig(ncmInterface = intent.getStringExtra("iface") ?: "usb0")
        // This screen is not CarPlayHostActivity, so that screen is disabled while the dongle runs.
        rootHost = DongleRootHost(this, progress, usb, disableHostScreenWhileRunning = true)
        link = DongleCarPlayLink(rootHost, progress, usb)

        bindService(Intent(this, CarPlayVpnService::class.java), connection, Context.BIND_AUTO_CREATE)
        Thread({ runDongle() }, "dongle-test").start()
    }

    override fun onDestroy() {
        link.close()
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

    // --- Bring-up (the shared flow in DongleCarPlayLink; this screen only renders and attaches AirPlay) ---

    private fun runDongle() {
        progress.log("dongle bring-up starting (app-driven, root)")
        try {
            val socket = link.openBridge() ?: return
            val mfi = loadMfi()
            progress.log("MFi loaded: protocolMajor=${mfi.protocolMajor()}")
            val session = link.openIap2(socket) ?: return
            if (!link.authenticate(session, mfi, identificationConfig())) return
            val identity = AirPlayIdentity.generate()
            link.runControl(session, startAirPlay = { startAirPlayServer(identity, mfi) })
        } catch (e: Exception) {
            progress.log("FATAL ${e.javaClass.simpleName}: ${e.message}")
            Log.e(DongleProgress.TAG, "bring-up failed", e)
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
        return LocalMfiAuthenticationClient.load(directory) { size -> progress.log("mfi signature requested size=$size") }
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

    /** Step AIRPLAY_BIND: binds the AirPlay listener to the gadget's NCM address. */
    private fun startAirPlayServer(identity: AirPlayIdentity, mfi: LocalMfiAuthenticationClient): DongleAirPlayEndpoint? {
        progress.start(DongleStep.AIRPLAY_BIND)
        if (!surfaceReady.await(10, TimeUnit.SECONDS)) {
            progress.fail(DongleStep.AIRPLAY_BIND, "no surface (is the screen unlocked?)")
            return null
        }
        if (!serviceReady.await(10, TimeUnit.SECONDS)) {
            progress.fail(DongleStep.AIRPLAY_BIND, "CarPlayVpnService not bound")
            return null
        }
        val address = link.ncmAddress() ?: return null
        val config = airPlayConfig(identity)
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
        return DongleAirPlayEndpoint(port, identity.publicKeyHex, config.sourceVersion, config.deviceId)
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
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        private const val LOG_TAIL = 14
    }
}
