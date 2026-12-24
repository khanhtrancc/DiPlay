package com.shilapi.xcertplay.relay

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import java.io.Closeable

/**
 * Keeps the phone's processor and Wi-Fi awake while it relays with its screen off: Wi-Fi power saving
 * otherwise adds gaps of up to seconds to the iPhone's stream, and looks like a lost link.
 */
internal class RelayRadioLock(context: Context) : Closeable {
    private val releases = ArrayList<() -> Unit>()

    init {
        val app = context.applicationContext
        hold("processor") {
            val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DiPlay:relay").apply { setReferenceCounted(false) }
            // Ends with the session, which lasts as long as the drive.
            @Suppress("WakelockTimeout")
            lock.acquire()
            lock::release
        }
        hold("Wi-Fi") {
            val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            // Its successor, low latency, only works while the screen is on.
            @Suppress("DEPRECATION")
            val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DiPlay:relay").apply { setReferenceCounted(false) }
            lock.acquire()
            lock::release
        }
    }

    private fun hold(what: String, acquire: () -> () -> Unit) {
        runCatching { releases += acquire() }.onFailure { Log.w("DiPlayRelay", "cannot keep the $what awake", it) }
    }

    override fun close() {
        releases.forEach { runCatching(it) }
        releases.clear()
    }
}
