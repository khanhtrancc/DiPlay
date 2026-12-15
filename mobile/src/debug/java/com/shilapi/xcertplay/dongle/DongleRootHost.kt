package com.shilapi.xcertplay.dongle

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Does, from inside the app with root, everything the PC-side `run.sh` / `setup.sh` / `stop.sh`
 * scripts used to do over adb: check root, ship and prepare the native `cpbridge` helper, put the
 * USB port into a known state, build the iAP2 + NCM gadget, run `cpbridge`, and clean up.
 *
 * This is debug-only and, like `cpbridge` itself, is written for the rooted Xiaomi test phone:
 * the role-switch path, UDC name, gadget `g2` and the `usb0` interface are fixed (see
 * dongle/PROTOCOL.md §5). It needs root, configfs, FunctionFS and USB role switch.
 */
@android.annotation.TargetApi(26) // Process.waitFor(timeout)/destroyForcibly; a rooted modern phone anyway.
class DongleRootHost(
    private val context: Context,
    private val progress: DongleProgress,
) {
    @Volatile private var originalRole: String? = null
    @Volatile private var originalG1Udc: String? = null
    @Volatile private var bridgeProcess: Process? = null
    @Volatile private var bridgeReader: Thread? = null

    private val helperFile: File get() = File(context.noBackupFilesDir, HELPER_NAME)

    /** Result of a one-shot root command: its exit code (or -1 on timeout) and combined output. */
    private data class ShellResult(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0
    }

    /** Runs a script through `su` on stdin and waits up to [timeoutMs]; captures stdout+stderr. */
    private fun runRoot(script: String, timeoutMs: Long): ShellResult {
        return try {
            val process = ProcessBuilder("su").redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(script)
                writer.write("\nexit\n")
            }
            val output = StringBuilder()
            val reader = Thread {
                process.inputStream.bufferedReader().forEachLine { output.appendLine(it) }
            }
            reader.start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(500)
                return ShellResult(-1, output.toString())
            }
            reader.join(500)
            ShellResult(process.exitValue(), output.toString())
        } catch (e: Exception) {
            ShellResult(-1, "exec su failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** STEP ROOT_CHECK. True only when `su` yields uid 0. */
    fun checkRoot(): Boolean {
        progress.start(DongleStep.ROOT_CHECK)
        val result = runRoot("id", ROOT_TIMEOUT_MS)
        val rooted = result.ok && result.output.contains("uid=0")
        if (rooted) progress.ok(DongleStep.ROOT_CHECK, result.output.trim().take(120))
        else progress.fail(DongleStep.ROOT_CHECK, result.output.trim().take(160).ifBlank { "no su" })
        return rooted
    }

    /** STEP PREP_HELPER. Copies the packaged cpbridge out of the APK and makes it executable. */
    fun prepareHelper(): Boolean {
        progress.start(DongleStep.PREP_HELPER)
        return try {
            context.assets.open("$ASSET_DIR/$ASSET_NAME").use { input ->
                helperFile.outputStream().use(input::copyTo)
            }
            helperFile.setExecutable(true, false)
            progress.ok(DongleStep.PREP_HELPER, "${helperFile.path} (${helperFile.length()} B)")
            true
        } catch (e: Exception) {
            progress.fail(DongleStep.PREP_HELPER, "${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * STEP RESET_USB. First records the USB state we are about to disturb (so [stop] can hand it
     * back), then kills a stale bridge, unbinds our gadget and puts the port in host mode ready for
     * the dongle.
     */
    fun resetUsb(): Boolean {
        progress.start(DongleStep.RESET_USB)
        captureUsbState()
        val result = runRoot(
            """
            pkill -9 $HELPER_NAME 2>/dev/null
            pkill -9 cpbridge 2>/dev/null
            sleep 1
            echo "" > $GADGET/UDC 2>/dev/null
            echo host > $ROLE 2>/dev/null
            echo done
            """.trimIndent(),
            RESET_TIMEOUT_MS,
        )
        // Best effort: the gadget may already be unbound, so only a hard su failure is fatal.
        if (result.exitCode == -1) {
            progress.fail(DongleStep.RESET_USB, result.output.trim().take(160))
            return false
        }
        progress.ok(DongleStep.RESET_USB)
        return true
    }

    /**
     * Reads the role switch and the system gadget's UDC binding before we touch them. The dongle
     * flow unbinds the system gadget `g1` and role-switches to device; without restoring both, the
     * phone's own USB (ADB/MTP/charging) stays dead until a reboot.
     */
    private fun captureUsbState() {
        val result = runRoot("cat $ROLE 2>/dev/null; echo '|'; cat $G1_UDC 2>/dev/null", SHORT_TIMEOUT_MS)
        val parts = result.output.split("|")
        originalRole = parts.getOrNull(0)?.trim()?.takeIf { it.isNotBlank() }
        originalG1Udc = parts.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        progress.log("captured USB state: role=${originalRole ?: "?"} g1.udc=${originalG1Udc ?: "(unbound)"}")
    }

    /**
     * STEP DISABLE_HOST. Stops DiPlay's own USB-attach CarPlay screen from grabbing the dongle.
     * Uses DONT_KILL_APP: a plain `pm disable` of our own component makes the system kill this very
     * process, which would abort the test. This also needs no root (it is our own package).
     */
    fun disableHostScreen() {
        progress.start(DongleStep.DISABLE_HOST)
        setHostScreen(enabled = false)
        progress.ok(DongleStep.DISABLE_HOST)
    }

    /** Re-enables the screen disabled by [disableHostScreen]. Called on teardown. */
    fun enableHostScreen() {
        setHostScreen(enabled = true)
    }

    private fun setHostScreen(enabled: Boolean) {
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        try {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context.packageName, HOST_ACTIVITY),
                state,
                PackageManager.DONT_KILL_APP,
            )
        } catch (e: Exception) {
            progress.log("setComponentEnabled($enabled) failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** STEP DONGLE_PRESENT. The dongle emulates an iPhone (05AC:12A8) once a phone is paired to it. */
    fun awaitDonglePresent(timeoutMs: Long): Boolean {
        progress.start(DongleStep.DONGLE_PRESENT)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val result = runRoot(
                """
                for d in /sys/bus/usb/devices/*/; do
                  [ -f "${'$'}d/idVendor" ] || continue
                  v=${'$'}(cat "${'$'}d/idVendor"); p=${'$'}(cat "${'$'}d/idProduct")
                  echo "${'$'}v:${'$'}p"
                done
                """.trimIndent(),
                SHORT_TIMEOUT_MS,
            )
            if (result.output.contains("05ac:12a8", ignoreCase = true)) {
                progress.ok(DongleStep.DONGLE_PRESENT, "05ac:12a8")
                return true
            }
            Thread.sleep(500)
        }
        progress.fail(DongleStep.DONGLE_PRESENT)
        return false
    }

    /** STEP GADGET_SETUP. Mirrors dongle/android/setup.sh: g2 becomes iAP2 FunctionFS + CDC-NCM. */
    fun setupGadget(): Boolean {
        progress.start(DongleStep.GADGET_SETUP)
        val result = runRoot(GADGET_SETUP_SCRIPT, SETUP_TIMEOUT_MS)
        val ready = result.ok && fileExistsRoot("$FFS/ep0")
        if (ready) progress.ok(DongleStep.GADGET_SETUP)
        else progress.fail(DongleStep.GADGET_SETUP, result.output.trim().takeLast(200))
        return ready
    }

    private fun fileExistsRoot(path: String): Boolean =
        runRoot("[ -e $path ] && echo yes || echo no", SHORT_TIMEOUT_MS).output.contains("yes")

    /**
     * STEP BRIDGE_START. Launches cpbridge under root. Its stdout is streamed line by line into the
     * log with a `bridge:` prefix, and the USB-side steps (role switch, gadget enable) are marked
     * from the lines it prints, so the on-screen status advances without any extra plumbing.
     */
    fun startBridge(): Boolean {
        progress.start(DongleStep.BRIDGE_START)
        return try {
            val command = "exec ${helperFile.path} $FFS $PORT"
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            bridgeProcess = process
            val reader = Thread({ pumpBridge(process.inputStream.bufferedReader()) }, "cpbridge-log")
            reader.isDaemon = true
            reader.start()
            bridgeReader = reader
            progress.ok(DongleStep.BRIDGE_START)
            true
        } catch (e: Exception) {
            progress.fail(DongleStep.BRIDGE_START, "${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun pumpBridge(reader: BufferedReader) {
        // stop() destroys the process and interrupts this thread, which makes the blocked read throw.
        // That is expected teardown, so swallow it here: an uncaught throw on this thread would crash
        // the whole app every time the dongle screen is closed.
        try {
            reader.useLines { lines ->
                for (line in lines) {
                    progress.log("bridge: $line")
                    when {
                        line.contains("0x51 role switch") && !line.contains("-> -1") ->
                            progress.ok(DongleStep.ROLE_SWITCH, line.substringAfter("role switch").trim().take(80))
                        line.contains("gadget enabled by dongle") ->
                            progress.ok(DongleStep.USB_ENABLE)
                        line.contains("gadget not enabled") ->
                            progress.fail(DongleStep.USB_ENABLE)
                    }
                }
            }
        } catch (e: Exception) {
            if (bridgeProcess != null) progress.log("bridge reader stopped: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Stops cpbridge and restores exactly the USB state captured before the run. cpbridge is
     * SIGKILLed (its own cleanup never runs) and it had unbound the system gadget `g1`, so we put
     * the port back ourselves: free our gadget `g2`, then restore the role switch and the `g1`
     * binding to whatever they were before the app touched them. Without this the phone's own USB
     * (ADB/MTP/charging) stays dead until a reboot. Falls back to the device defaults only when
     * nothing was captured (e.g. a previous run had already left the port disturbed).
     */
    fun stop() {
        bridgeProcess?.destroyForcibly()
        bridgeProcess = null
        val role = originalRole ?: DEFAULT_ROLE
        val g1Udc = originalG1Udc ?: UDC_NAME
        runRoot(
            """
            pkill -9 $HELPER_NAME 2>/dev/null
            pkill -9 cpbridge 2>/dev/null
            sleep 1
            echo "" > $GADGET/UDC 2>/dev/null
            echo "$role" > $ROLE 2>/dev/null
            echo "$g1Udc" > $G1_UDC 2>/dev/null
            cat $ROLE; echo "g1.udc=${'$'}(cat $G1_UDC 2>/dev/null)"
            """.trimIndent(),
            RESET_TIMEOUT_MS,
        ).also { progress.log("USB handed back: ${it.output.trim().replace('\n', ' ')}") }
        enableHostScreen()
        bridgeReader?.interrupt()
        bridgeReader = null
    }

    companion object {
        const val PORT = 19876
        private const val HELPER_NAME = "diplay-cpbridge"
        private const val ASSET_DIR = "dongle"
        private const val ASSET_NAME = "cpbridge-arm64-v8a"
        private const val GADGET = "/config/usb_gadget/g2"
        private const val G1_UDC = "/config/usb_gadget/g1/UDC"
        private const val UDC_NAME = "a600000.dwc3"
        private const val DEFAULT_ROLE = "device"
        private const val FFS = "/dev/usb-ffs/iap2"
        private const val ROLE = "/sys/class/usb_role/a600000.ssusb-role-switch/role"
        private const val HOST_ACTIVITY = "com.shilapi.xcertplay.CarPlayHostActivity"

        private const val ROOT_TIMEOUT_MS = 8_000L
        private const val SHORT_TIMEOUT_MS = 5_000L
        private const val RESET_TIMEOUT_MS = 10_000L
        private const val SETUP_TIMEOUT_MS = 10_000L

        // Mirrors dongle/android/setup.sh. Never rmdir a gadget (see setup.sh for why).
        private val GADGET_SETUP_SCRIPT = """
            G=$GADGET
            FFS=$FFS
            echo "" > ${'$'}G/UDC 2>/dev/null
            echo 0x1d6b > ${'$'}G/idVendor
            echo 0x0104 > ${'$'}G/idProduct
            echo 0x0200 > ${'$'}G/bcdUSB
            echo 0x0100 > ${'$'}G/bcdDevice
            mkdir -p ${'$'}G/strings/0x409 ${'$'}G/configs/b.1/strings/0x409
            echo "DiPlay" > ${'$'}G/strings/0x409/manufacturer
            echo "DiPlay CarPlay" > ${'$'}G/strings/0x409/product
            echo "DIPLAY0001" > ${'$'}G/strings/0x409/serialnumber
            echo "CarPlay" > ${'$'}G/configs/b.1/strings/0x409/configuration
            echo 0xc0 > ${'$'}G/configs/b.1/bmAttributes
            echo 500 > ${'$'}G/configs/b.1/MaxPower
            mkdir -p ${'$'}G/functions/ffs.iap2 ${'$'}G/functions/ncm.cp
            [ -e ${'$'}G/configs/b.1/f1 ] || ln -s ${'$'}G/functions/ffs.iap2 ${'$'}G/configs/b.1/f1
            [ -e ${'$'}G/configs/b.1/f2 ] || ln -s ${'$'}G/functions/ncm.cp ${'$'}G/configs/b.1/f2
            umount ${'$'}FFS 2>/dev/null
            mkdir -p ${'$'}FFS
            mount -t functionfs iap2 ${'$'}FFS
            echo setup-done
        """.trimIndent()
    }
}
