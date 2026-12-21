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
import java.io.IOException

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
        goForeground()
        worker?.interrupt()
        client?.close()
        worker = Thread({ run(intent) }, "relay-source").apply { start() }
        return Binder()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        log("hub unbound")
        client?.close()
        stopSelf()
        return false
    }

    override fun onDestroy() {
        client?.close()
        super.onDestroy()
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
        val status: (SourceStatus, String) -> Unit = { state, text -> sender.send(SessionMessage.Status(state, false, text)) }
        var screen: SessionMessage.DisplayCaps? = null
        val startCarPlay = {
            screen?.let { caps ->
                carPlay?.close()
                val next = RelayCarPlay(this, caps, sender, status, ::log)
                router = RelayInputRouter({ next.inputTarget }, next.videoWidth, next.videoHeight)
                carPlay = next
                status(SourceStatus.WAITING_FOR_PHONE, "Starting CarPlay")
                next.start()
            }
            Unit
        }
        val sendWifiConfig = {
            val config = RelayWifiMode.config(this)
            log("wifi: $config")
            sender.send(config)
        }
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
                    is SessionMessage.End -> {
                        log("session ended by the other side: ${message.reason}")
                        break
                    }
                    else -> log("ignored from the head unit: $message")
                }
            }
        } catch (error: IOException) {
            log("session failed: ${error.javaClass.simpleName} ${error.message}")
        } finally {
            carPlay?.close()
            sender.send(SessionMessage.End("DiPlay stopped"))
            sender.flushControl(END_FLUSH_MS)
            sender.close()
            session.close()
            client = null
            log("session closed; ${sender.droppedVideoFrames} video frames dropped on the link")
            stopSelf()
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
        if (Build.VERSION.SDK_INT >= 30 && microphone) {
            // Siri and calls record on the phone while this service runs in the background.
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun log(line: String) = Log.i(TAG, line)

    companion object {
        private const val TAG = "DiPlayRelay"
        private const val CHANNEL_ID = "diplay-relay"
        private const val NOTIFICATION_ID = 0x5245
        private const val END_FLUSH_MS = 500L

        /**
         * SHA-256 of the Relay Hub's signing certificate. Empty accepts any app installed as the hub's
         * package (`com.shilapi.relayhub`); pin the release key once the hub has one.
         */
        private val PINNED_HUB_SHA256 = emptySet<String>()
    }
}
