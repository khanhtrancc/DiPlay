package com.shilapi.relay

import android.os.Looper

/**
 * Keeps a relay app up when one of its background threads fails: the error is logged and only that thread
 * ends; the link's watchdogs then replace what it did. An error on the main thread still ends the process,
 * and the system starts the sticky service again.
 */
object CrashGuard {
    private const val LOG_FLUSH_MS = 300L

    fun install(log: (message: String, error: Throwable) -> Unit) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { log("thread ${thread.name} failed at ${error.stackTrace.firstOrNull()}", error) }
            if (thread === Looper.getMainLooper().thread) {
                // The log file is written on another thread.
                runCatching { Thread.sleep(LOG_FLUSH_MS) }
                previous?.uncaughtException(thread, error)
            }
        }
    }
}
