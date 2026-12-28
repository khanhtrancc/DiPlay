package com.shilapi.xcertplay.relay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.shilapi.relay.RelayProtocol
import com.shilapi.relay.SessionMessage
import com.shilapi.relay.SessionMessage.SourceStatus
import com.shilapi.relay.SessionSender
import com.shilapi.relay.SourceClient
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * DiPlay as a source of the phone relay (docs/PHONE_RELAY.md, 3.5–3.7). The Relay Hub binds this
 * service when the head unit picks DiPlay; it joins the hub, says hello, and once the head unit sends
 * its screen it runs wireless CarPlay for that screen ([RelayCarPlay]). The session ends when the hub
 * unbinds or either side sends End.
 */
class RelaySourceService : Service() {
    @Volatile private var client: SourceClient? = null
    @Volatile private var worker: Thread? = null

    override fun onBind(intent: Intent): IBinder {
        try {
            goForeground()
        } catch (error: RuntimeException) {
            // Android may refuse it from the background; the hub's binding keeps this service alive meanwhile.
            log("cannot run in the foreground now: ${error.javaClass.simpleName} ${error.message}")
        }
        endSession()
        worker = Thread({ takeTurn(intent) }, "relay-source").apply { start() }
        return Binder()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        log("hub unbound")
        endSession()
        stopSelf()
        return false
    }

    override fun onDestroy() {
        endSession()
        super.onDestroy()
    }

    private fun endSession() {
        worker = null
        client?.close()
    }

    /**
     * The hub binds again within a moment when its link breaks. The last session, also one of an earlier
     * instance of this service, first gives back the phone link, or its cleanup would end the new session's.
     */
    private fun takeTurn(intent: Intent) {
        val myTurn = turn.tryAcquire(TURN_WAIT_MS, TimeUnit.MILLISECONDS)
        if (!myTurn) log("the last session is still closing; going on")
        try {
            if (worker === Thread.currentThread()) run(intent)
        } finally {
            if (myTurn) turn.release()
        }
    }

    private fun run(intent: Intent) {
        val session = try {
            SourceClient.connect(this, intent, PINNED_HUB_SHA256)
        } catch (error: Exception) {
            log("cannot join the hub: ${error.javaClass.simpleName} ${error.message}")
            stopSelf()
            return
        }
        client = session
        // Unbound while joining.
        if (worker !== Thread.currentThread()) {
            session.close()
            return
        }
        activeSession = session
        log("joined the hub")
        var carPlay: RelayCarPlay? = null
        var router: RelayInputRouter? = null
        val sender = SessionSender(
            write = session::sendRaw,
            onVideoDropped = { carPlay?.requestKeyframe() },
            onError = { error ->
                log("link to the hub failed: ${error.javaClass.simpleName} ${error.message}")
                session.close()
            },
        )
        val radio = RelayRadioLock(this)
        val status: (SourceStatus, String) -> Unit = { state, text -> sender.send(SessionMessage.Status(state, false, text)) }
        var screen: SessionMessage.DisplayCaps? = null
        var songs = false
        val startCarPlay = {
            screen?.let { caps ->
                carPlay?.close()
                val next = RelayCarPlay(this, caps, sender, status, ::log)
                router = RelayInputRouter({ next.inputTarget }, next.videoWidth, next.videoHeight)
                carPlay = next
                status(SourceStatus.WAITING_FOR_PHONE, "Starting CarPlay")
                next.start()
                if (songs) next.wantSong(true)
            }
            Unit
        }
        val sendWifiConfig = {
            val config = RelayWifiMode.config(this)
            log("wifi: $config")
            sender.send(config)
        }
        var failure: Exception? = null
        try {
            sender.send(SessionMessage.Hello(RelayProtocol.VERSION, "carplay", "DiPlay"))
            sendWifiConfig()
            while (true) {
                when (val message = session.read() ?: break) {
                    is SessionMessage.DisplayCaps -> {
                        log("head unit screen: $message")
                        screen = message
                        startCarPlay()
                    }
                    is SessionMessage.SetWifiMode -> {
                        log("wifi mode set to ${message.mode}; restarting CarPlay")
                        RelayWifiMode.choose(this, message.mode, message.ssid, message.password)
                        sendWifiConfig()
                        // The controller reads the setting when it starts.
                        startCarPlay()
                    }
                    is SessionMessage.Touch -> router?.touch(message)
                    is SessionMessage.Key -> router?.key(message)
                    SessionMessage.KeyframeRequest -> carPlay?.requestKeyframe()
                    is SessionMessage.Appearance -> carPlay?.setNight(message.night)
                    is SessionMessage.NowPlayingWanted -> {
                        songs = message.wanted
                        carPlay?.wantSong(songs)
                    }
                    is SessionMessage.End -> {
                        log("session ended by the other side: ${message.reason}")
                        break
                    }
                    else -> log("ignored from the head unit: $message")
                }
            }
        } catch (error: Exception) {
            failure = error
            log("session failed: ${error.javaClass.simpleName} ${error.message}")
        } finally {
            carPlay?.close()
            // After a failure the hub starts this service again.
            sender.finish("DiPlay stopped", failure, END_FLUSH_MS)
            session.close()
            if (client === session) client = null
            // A newer binding may already have its own session.
            if (activeSession === session) activeSession = null
            radio.close()
            log("session closed; ${sender.droppedVideoFrames} video frames dropped on the link")
            if (worker === Thread.currentThread()) stopSelf()
        }
    }

    private fun goForeground() {
        val notifications = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Phone relay", NotificationManager.IMPORTANCE_LOW),
            )
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("DiPlay: CarPlay on the car screen")
            .setOngoing(true)
            .build()
        val microphone = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= 30 && microphone) try {
            // Siri and calls record on the phone while this service runs in the background.
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            return
        } catch (error: RuntimeException) {
            // Android 14 refuses the microphone from the background; CarPlay runs without it.
            log("no microphone in the background: ${error.message}")
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun log(line: String) = Log.i(TAG, line)

    companion object {
        /** The joined hub session; process-local, like the service itself. */
        @Volatile internal var activeSession: Any? = null

        /** True while the relay serves a head unit: DiPlay must not start its own CarPlay beside it. */
        internal val isRunning: Boolean get() = activeSession != null

        private const val TAG = "DiPlayRelay"
        private const val CHANNEL_ID = "diplay-relay"
        private const val NOTIFICATION_ID = 0x5245
        private const val END_FLUSH_MS = 500L
        private const val TURN_WAIT_MS = 5_000L
        /** Held by the one running session of this process. */
        private val turn = Semaphore(1)

        /**
         * SHA-256 of the Relay Hub's signing certificate. Empty accepts any app installed as the hub's
         * package (`com.shilapi.relayhub`); pin the release key once the hub has one.
         */
        private val PINNED_HUB_SHA256 = emptySet<String>()
    }
}
