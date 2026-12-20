package com.shilapi.relay

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Recent log lines of a relay app, shown on its screen and written to logcat under [tag]. */
class RelayLog(private val tag: String, private val maxLines: Int = 300) {
    private val lines = ArrayDeque<String>()
    private val listeners = mutableListOf<(String) -> Unit>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun i(message: String) = add(message, null)

    fun w(message: String, error: Throwable? = null) = add(message, error)

    private fun add(message: String, error: Throwable?) {
        if (error == null) Log.i(tag, message) else Log.w(tag, message, error)
        val line = buildString {
            append(synchronized(time) { time.format(Date()) }).append(' ').append(message)
            if (error != null) append(": ").append(error.javaClass.simpleName).append(' ').append(error.message.orEmpty())
        }
        val current = synchronized(this) {
            lines.addLast(line)
            while (lines.size > maxLines) lines.removeFirst()
            listeners.toList()
        }
        current.forEach { it(line) }
    }

    @Synchronized fun snapshot(): List<String> = lines.toList()

    @Synchronized fun addListener(listener: (String) -> Unit) {
        listeners += listener
    }

    @Synchronized fun removeListener(listener: (String) -> Unit) {
        listeners -= listener
    }
}
