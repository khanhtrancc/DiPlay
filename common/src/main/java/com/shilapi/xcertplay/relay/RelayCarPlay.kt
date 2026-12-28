package com.shilapi.xcertplay.relay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.shilapi.relay.NowPlayingSender
import com.shilapi.relay.SessionMessage
import com.shilapi.relay.SessionMessage.SourceStatus
import com.shilapi.relay.SessionSender
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.CarPlayBackgroundSession
import com.shilapi.xcertplay.DiPlayBluetooth
import com.shilapi.xcertplay.DiPlayBootstrap
import com.shilapi.xcertplay.DiPlayPreferences
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.forTransport
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.OpusEncoderSupport
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.UsbDeviceId
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig

/**
 * Runs wireless CarPlay for the head unit at the other end of the relay (docs/PHONE_RELAY.md, 3.7):
 * the display is the head unit's ([SessionMessage.DisplayCaps]), the media goes to [RelayMediaSink].
 * Connection settings (MFi, Wi-Fi mode, the paired iPhone) are DiPlay's own; the display, picture
 * and dock settings are not used. A failed or ended session starts again until [close].
 * Everything runs on the main thread.
 */
internal class RelayCarPlay(
    context: Context,
    private val caps: SessionMessage.DisplayCaps,
    private val sender: SessionSender,
    private val status: (SourceStatus, String) -> Unit,
    private val log: (String) -> Unit,
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    /** Writes to the iPhone (day/night) off the main thread, which may not touch the network. */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "relay-carplay-io").apply { isDaemon = true } }
    private val width = caps.widthPx and 1.inv()
    private val height = caps.heightPx and 1.inv()
    private var controller: CarPlayController? = null
    /** While the head unit shows what plays. */
    private var nowPlaying: NowPlayingSender? = null
    private var sink: RelayMediaSink? = null
    private var microphone: AndroidMediaSink? = null
    private var generation = 0
    private var closed = false
    /** The iPhone's session is up: connection progress no longer reaches the head unit. */
    private var sessionActive = false
    /** Attempts in a row that ended before the iPhone's session was up. */
    private var failures = 0
    private val stuck = Runnable {
        if (closed || sessionActive || controller == null) return@Runnable
        log("no CarPlay session ${STUCK_AFTER_MS / 1000} s after the iPhone answered; starting again")
        failures++
        status(SourceStatus.CONNECTING, "Connecting to the iPhone again")
        stopController()
        restartLater(generation)
    }

    val inputTarget = object : RelayInputRouter.Target {
        override fun sendTouch(contacts: List<AirPlayContact>) = controller?.sendTouch(contacts) ?: false
        override fun sendMediaButton(index: Int) = controller?.sendMediaButton(index) ?: false
        override fun sendKnob(state: AirPlayKnobState) = controller?.sendKnob(state) ?: false
        override fun requestSiri() = controller?.requestSiri() ?: false
        override fun answerCall() = controller?.answerCall() ?: false
        override fun endCall() = controller?.endCall() ?: false
    }

    val videoWidth: Int get() = width
    val videoHeight: Int get() = height

    /** Stops DiPlay's own CarPlay screen, if one runs (one Wi-Fi, one Bluetooth), then starts. */
    fun start() = main.post {
        if (closed) return@post
        if (CarPlayBackgroundSession.hasSession()) {
            log("stopping DiPlay's own CarPlay session first")
            CarPlayBackgroundSession.stop { main.post { startController() } }
        } else {
            startController()
        }
    }

    // The keyframe request is an AirPlay command over the network: it must not run on the main thread, where
    // NetworkOnMainThreadException closes the CarPlay session.
    fun requestKeyframe() = main.post {
        val current = sink ?: return@post
        runCatching { io.execute { current.requestKeyframe() } }
    }

    fun setNight(night: Boolean) = main.post {
        val session = controller?.activeAirPlaySession() ?: return@post
        io.execute { log("night=$night sent=${runCatching { session.setNightMode(night) }.getOrDefault(false)}") }
    }

    fun close() = main.post {
        closed = true
        stopController()
        nowPlaying?.close()
        nowPlaying = null
        io.shutdown()
    }

    /** Counters for the log, read on any thread. */
    fun stats(): String = sink?.let { "video ${it.videoFrames} frames/${it.videoBytes / 1024} KiB" } ?: "no session"

    private fun startController() {
        if (closed || controller != null) return
        val myGeneration = ++generation
        status(SourceStatus.CONNECTING, "Starting CarPlay")
        try {
            val identity = AirPlayPersistence.loadIdentity(context)
            val mfiTarget = AirPlayPersistence.loadMfiTarget(context)
            runCatching { DiPlayBootstrap.ensure(context, mfiTarget) }
            val deviceId = DiPlayBootstrap.deviceId(identity)
            val microphoneAllowed =
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val hevc = "video/hevc" in caps.videoCodecs && AirPlayPersistence.loadHevcEnabled(context)
            val config = runtimeConfig(mfiTarget, deviceId)
            val airPlayConfig = AirPlayConfig(
                deviceName = "DiPlay",
                deviceId = deviceId,
                btMac = DiPlayBluetooth.localAddress(context) ?: deviceId,
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(
                    widthPixels = width,
                    heightPixels = height,
                    widthPhysicalMm = caps.widthMm.takeIf { it > 0 },
                    heightPhysicalMm = caps.heightMm.takeIf { it > 0 },
                    fps = AirPlayPersistence.loadFps(context),
                ),
                rightHandDrive = AirPlayPersistence.loadRightHandDrive(context),
                hevc = hevc,
                microphone = microphoneAllowed,
                microphoneOpus = OpusEncoderSupport.isAvailable(),
                manufacturer = AirPlayPersistence.loadManufacturer(context).trim().ifBlank { AirPlayPersistence.DEFAULT_MANUFACTURER },
                model = AirPlayPersistence.loadModel(context).trim().ifBlank { AirPlayPersistence.DEFAULT_MODEL },
                oemLabel = AirPlayPersistence.loadOemLabel(context),
                mainBufferedAudio = AirPlayPersistence.loadMainBufferedAudio(context),
                speechWithout8And16Khz = AirPlayPersistence.loadSpeechWithout8And16Khz(context),
                callAtCallRate = AirPlayPersistence.loadCallAtCallRate(context),
                declareAutomaticAppearance = AirPlayPersistence.loadDeclareAutomaticAppearance(context),
                mediaSeekKeys = AirPlayPersistence.loadWheelLongPressSeek(context),
                limitControlConnections = AirPlayPersistence.loadLimitControlConnections(context),
            ).forTransport(wireless = true)
            log(
                "starting CarPlay for the head unit: ${width}x$height ${caps.widthMm}x${caps.heightMm} mm, " +
                    "${if (hevc) "HEVC" else "H.264"}, ${airPlayConfig.main.fps} fps, microphone=$microphoneAllowed, " +
                    "mfi=$mfiTarget, Wi-Fi=${config.wirelessHotspotMode}",
            )
            val mic = if (microphoneAllowed) AndroidMediaSink(context = context, onAudioDiagnostic = log) else null
            val relaySink = RelayMediaSink(sender, width, height, mic, log)
            val next = CarPlayController(
                context = context,
                config = config,
                airPlayConfig = airPlayConfig,
                identity = identity,
                pairings = AirPlayPersistence.loadPairings(context) { id, key -> AirPlayPersistence.savePairing(context, id, key) },
                listener = listener(myGeneration),
                media = CarPlayMediaEngine(sink = relaySink, microphoneEnabled = microphoneAllowed),
                reportStatus = { carPlayStatus -> main.post { onStatus(myGeneration, carPlayStatus) } },
                loadPairRecord = { key -> AirPlayPersistence.loadLockdownRecord(context, key) },
                loadNewestPairRecord = { AirPlayPersistence.loadNewestLockdownRecord(context) },
                savePairRecord = { record -> AirPlayPersistence.saveLockdownRecord(context, record) },
                clearPairRecord = { key -> AirPlayPersistence.clearLockdownRecord(context, key) },
            )
            controller = next
            if (nowPlaying != null) listenForSong(next)
            sink = relaySink
            microphone = mic
            next.start()
        } catch (error: RuntimeException) {
            log("CarPlay could not start: ${error.javaClass.simpleName} ${error.message}")
            status(SourceStatus.ERROR, "CarPlay could not start: ${error.message ?: error.javaClass.simpleName}")
            failures++
            stopController()
            restartLater(myGeneration)
        }
    }

    private fun runtimeConfig(mfiTarget: MfiTarget, deviceId: String): CarPlayRuntimeConfig {
        val compactId = deviceId.replace(":", "")
        val c = context
        return CarPlayRuntimeConfig(
            mfiTarget = mfiTarget,
            ch341Devices = if (mfiTarget == MfiTarget.USB_CH341) listOf(UsbDeviceId(0x1a86, 0x5512)) else emptyList(),
            linuxI2cPath = if (mfiTarget == MfiTarget.I2C) AirPlayPersistence.loadMfiI2cPath(c).trim() else null,
            remoteMfiServer = AirPlayPersistence.loadRemoteMfiServer(c).trim().takeIf { it.isNotEmpty() },
            remoteMfiToken = AirPlayPersistence.loadRemoteMfiToken(c).takeIf { it.isNotEmpty() },
            identification = Iap2IdentificationConfig(
                name = "DiPlay",
                modelIdentifier = AirPlayPersistence.loadModel(c).trim().ifBlank { AirPlayPersistence.DEFAULT_MODEL },
                manufacturer = AirPlayPersistence.loadManufacturer(c).trim().ifBlank { AirPlayPersistence.DEFAULT_MANUFACTURER },
                serialNumber = "DIPLAY-$compactId",
                firmwareVersion = "0.1.0",
                hardwareVersion = "1.0",
                carPlayUsbInterfaceNumber = 3,
            ),
            label = "DiPlay",
            hostName = "diplay-" + compactId.lowercase(),
            hostMac = deviceId.split(":").map { it.toInt(16).toByte() }.toByteArray(),
            wirelessBluetoothDeviceAddress = DiPlayPreferences.phoneAddress(c),
            transport = CarPlayTransport.WIRELESS,
            offerAllWirelessAddresses = AirPlayPersistence.loadWirelessOfferAllAddresses(c),
            wirelessHotspotMode = AirPlayPersistence.loadWirelessHotspotMode(c),
            wifiP2pPreferredChannel = AirPlayPersistence.loadWifiP2pPreferredChannel(c),
            manualHotspotSsid = AirPlayPersistence.loadManualHotspotSsid(c),
            manualHotspotPassphrase = AirPlayPersistence.loadManualHotspotPassphrase(c),
            manualHotspotBand = AirPlayPersistence.loadManualHotspotBand(c),
            manualHotspotChannel = AirPlayPersistence.loadManualHotspotChannel(c),
            manualHotspotSecurity = AirPlayPersistence.loadManualHotspotSecurity(c),
            manualHotspotInterface = AirPlayPersistence.loadManualHotspotInterface(c),
            existingWifiSsid = AirPlayPersistence.loadExistingWifiSsid(c),
            existingWifiPassphrase = AirPlayPersistence.loadExistingWifiPassphrase(c),
            existingWifiInterface = AirPlayPersistence.loadExistingWifiInterface(c).trim().takeIf { it.isNotEmpty() },
            // Location needs DiPlay's location provider and its permission prompt; not offered over the relay yet.
            locationReportingEnabled = false,
        )
    }

    private fun listener(myGeneration: Int) = object : AirPlaySessionListener {
        override fun onSessionActive(session: AirPlaySession) {
            main.post {
                if (myGeneration != generation || closed) return@post
                log("CarPlay session active")
                sessionActive = true
                failures = 0
                main.removeCallbacks(stuck)
                status(SourceStatus.RUNNING, "CarPlay")
                io.execute { runCatching { session.setNightMode(caps.night) } }
            }
        }

        override fun onSessionEnded(session: AirPlaySession) {
            main.post {
                if (myGeneration != generation || closed) return@post
                if (controller?.activeAirPlaySession()?.let { it !== session } == true) return@post
                log("CarPlay session ended; starting again")
                sessionActive = false
                status(SourceStatus.WAITING_FOR_PHONE, "CarPlay ended; waiting for the iPhone")
                stopController()
                restartLater(myGeneration)
            }
        }

        override fun onTransportError(message: String) = log("transport error: $message")

        override fun onDebugLog(message: String) = log(message)
    }

    private fun onStatus(myGeneration: Int, carPlayStatus: CarPlayStatus) {
        if (myGeneration != generation || closed) return
        log("status: $carPlayStatus")
        if (sessionActive && carPlayStatus !is CarPlayStatus.Failed) return
        // Waiting for the iPhone, or for the driver to pair it, may take as long as it takes.
        main.removeCallbacks(stuck)
        when (carPlayStatus) {
            CarPlayStatus.WirelessActive, CarPlayStatus.WirelessActiveFallback, CarPlayStatus.ConnectingControl,
            CarPlayStatus.AttachingNetwork -> main.postDelayed(stuck, STUCK_AFTER_MS)
            else -> Unit
        }
        when (carPlayStatus) {
            is CarPlayStatus.Failed -> {
                sessionActive = false
                failures++
                status(SourceStatus.ERROR, carPlayStatus.message)
                stopController()
                restartLater(myGeneration)
            }
            CarPlayStatus.WaitingForPairedIphone, CarPlayStatus.ConnectingBluetooth, CarPlayStatus.RunningWireless ->
                status(SourceStatus.WAITING_FOR_PHONE, "Waiting for the iPhone")
            CarPlayStatus.WirelessActive, CarPlayStatus.WirelessActiveFallback, CarPlayStatus.Pairing,
            CarPlayStatus.ConnectingControl, CarPlayStatus.AttachingNetwork ->
                status(SourceStatus.CONNECTING, "Connecting to the iPhone")
            else -> Unit
        }
    }

    private fun restartLater(myGeneration: Int) {
        main.postDelayed({
            if (!closed && myGeneration == generation && controller == null) startController()
        }, restartDelayMs(failures))
    }

    fun wantSong(wanted: Boolean) = main.post {
        if (closed || wanted == (nowPlaying != null)) return@post
        nowPlaying?.close()
        nowPlaying = if (wanted) NowPlayingSender(sender::send) else null
        controller?.let(::listenForSong)
    }

    private fun listenForSong(to: CarPlayController) {
        val wanted = nowPlaying != null
        to.nowPlayingListener = if (wanted) { _ -> main.post { tellSong(to) } } else null
        to.artworkListener = if (wanted) { _, _ -> main.post { tellSong(to) } } else null
        if (wanted) tellSong(to)
    }

    /** The iPhone's song, for the head unit's own page. */
    private fun tellSong(from: CarPlayController) {
        if (from !== controller) return
        val song = from.nowPlayingSnapshot()
        nowPlaying?.show(song.title, song.artist, song.playing, from.matchingArtworkSnapshot(song.artworkTransferId)?.bytes)
    }

    private fun stopController() {
        main.removeCallbacks(stuck)
        val old = controller ?: return
        controller = null
        nowPlaying?.clear()
        runCatching { old.close() }
        sink?.close()
        sink = null
        microphone?.let { runCatching { it.close() } }
        microphone = null
    }

    companion object {
        private const val RESTART_DELAY_MS = 3000L
        private const val MAX_RESTART_DELAY_MS = 15_000L
        /** Longer than the controller's own timeouts, which normally end a stuck attempt. */
        private const val STUCK_AFTER_MS = 120_000L

        /** Soon after a lost link; slower while attempts keep failing, as each one restarts Wi-Fi and Bluetooth. */
        fun restartDelayMs(failures: Int): Long =
            (RESTART_DELAY_MS * failures.coerceIn(1, 10)).coerceAtMost(MAX_RESTART_DELAY_MS)
    }
}
