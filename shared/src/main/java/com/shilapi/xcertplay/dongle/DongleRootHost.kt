package com.shilapi.xcertplay.dongle

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where the USB pieces of a rooted phone live. The defaults are the rooted Xiaomi test phone
 * (see dongle/PROTOCOL.md §5); another phone overrides them through
 * [com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig.dongle].
 */
data class DongleUsbConfig(
    /** The configfs gadget DiPlay builds for the dongle. It is never removed (see setup.sh). */
    val gadgetPath: String = "/config/usb_gadget/g2",
    /** The UDC file of the system's own gadget, which the dongle flow unbinds and restores. */
    val systemGadgetUdcPath: String = "/config/usb_gadget/g1/UDC",
    /** The UDC that the system gadget is bound to; used only when no binding was captured. */
    val udcName: String = "a600000.dwc3",
    /** The USB role switch file (host/device). */
    val roleSwitchPath: String = "/sys/class/usb_role/a600000.ssusb-role-switch/role",
    /** The role to restore when none was captured. */
    val defaultRole: String = "device",
    /** FunctionFS mount point of the iAP2 bulk interface. */
    val functionFsPath: String = "/dev/usb-ffs/iap2",
    /** The CDC-NCM network interface the AirPlay listener binds to. */
    val ncmInterface: String = "usb0",
    /** The loopback TCP port cpbridge listens on. */
    val bridgePort: Int = 19876,
    /** "vendor:product" of the dongle while it emulates an iPhone. */
    val dongleUsbId: String = "05ac:12a8",
) {
    init {
        require(bridgePort in 1..0xffff) { "bridgePort must be in 1..65535" }
        for (value in listOf(gadgetPath, systemGadgetUdcPath, udcName, roleSwitchPath, defaultRole,
            functionFsPath, ncmInterface, dongleUsbId)) {
            // They are written into root shell scripts, so only plain path characters are allowed.
            require(SAFE.matches(value)) { "Dongle USB settings must be plain paths and names: $value" }
        }
    }

    private companion object {
        val SAFE = Regex("[A-Za-z0-9._:/@+-]+")
    }
}

/**
 * Does, from inside the app with root, everything the PC-side `run.sh` / `setup.sh` / `stop.sh`
 * scripts used to do over adb: check root, ship and prepare the native `cpbridge` helper, put the
 * USB port into a known state, build the iAP2 + NCM gadget, run `cpbridge`, and clean up.
 *
 * It needs root, configfs, FunctionFS and USB role switch. The device paths come from [usb].
 */
@android.annotation.TargetApi(26) // Process.waitFor(timeout)/destroyForcibly; a rooted modern phone anyway.
class DongleRootHost(
    private val context: Context,
    private val progress: DongleProgress,
    private val usb: DongleUsbConfig = DongleUsbConfig(),
    /**
     * Disables CarPlayHostActivity while the dongle is attached, so its USB-attach intent filter does
     * not grab the dongle. Only for a screen other than CarPlayHostActivity (the debug test screen):
     * disabling the running activity's own component would make Android finish it.
     */
    private val disableHostScreenWhileRunning: Boolean = false,
) {
    @Volatile private var originalRole: String? = null
    @Volatile private var originalG1Udc: String? = null
    @Volatile private var usbStateCaptured = false
    @Volatile private var bridgeProcess: Process? = null
    @Volatile private var bridgeReader: Thread? = null
    @Volatile private var hostScreenDisabled = false
    private val ownsUsb = AtomicBoolean(false)

    private val helperFile: File get() = File(context.noBackupFilesDir, HELPER_NAME)
    private val gadget get() = usb.gadgetPath
    private val role get() = usb.roleSwitchPath
    private val g1Udc get() = usb.systemGadgetUdcPath
    private val ffs get() = usb.functionFsPath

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
            val output = StringBuffer()
            val reader = Thread {
                runCatching { process.inputStream.bufferedReader().forEachLine { output.append(it).append('\n') } }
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
            context.assets.open(HELPER_ASSET).use { input ->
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
        // One run at a time owns the port: a reconnect must not start before the previous run has
        // handed the USB state back, or that hand-back would undo the new run's setup.
        if (!ownsUsb.get()) {
            val acquired = try {
                USB_OWNER.tryAcquire(USB_OWNER_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!acquired) {
                progress.fail(DongleStep.RESET_USB, "another dongle session still holds the USB port")
                return false
            }
            ownsUsb.set(true)
        }
        captureUsbState()
        val result = runRoot(
            """
            pkill -9 $HELPER_NAME 2>/dev/null
            pkill -9 cpbridge 2>/dev/null
            sleep 1
            echo "" > $gadget/UDC 2>/dev/null
            echo host > $role 2>/dev/null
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
     * phone's own USB (ADB/MTP/charging) stays dead until a reboot. A reconnect captures only once,
     * so the second run never mistakes the first run's disturbed state for the original.
     */
    private fun captureUsbState() {
        if (usbStateCaptured) {
            progress.log("USB state already captured: role=${originalRole ?: "?"} g1.udc=${originalG1Udc ?: "(unbound)"}")
            return
        }
        val result = runRoot("cat $role 2>/dev/null; echo '|'; cat $g1Udc 2>/dev/null", SHORT_TIMEOUT_MS)
        val parts = result.output.split("|")
        originalRole = parts.getOrNull(0)?.trim()?.takeIf { it.isNotBlank() }
        originalG1Udc = parts.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        usbStateCaptured = true
        progress.log("captured USB state: role=${originalRole ?: "?"} g1.udc=${originalG1Udc ?: "(unbound)"}")
    }

    /**
     * STEP DISABLE_HOST. Stops DiPlay's own USB-attach CarPlay screen from grabbing the dongle when
     * the run belongs to another screen. Uses DONT_KILL_APP: a plain `pm disable` of our own component
     * makes the system kill this very process. Needs no root (it is our own package). When the run
     * belongs to CarPlayHostActivity itself, that screen ignores the dongle's attach instead.
     */
    fun disableHostScreen() {
        progress.start(DongleStep.DISABLE_HOST)
        if (disableHostScreenWhileRunning) {
            setHostScreen(enabled = false)
            hostScreenDisabled = true
            progress.ok(DongleStep.DISABLE_HOST)
        } else {
            progress.ok(DongleStep.DISABLE_HOST, "not needed: the CarPlay screen runs the dongle")
        }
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
    fun awaitDonglePresent(timeoutMs: Long, isCancelled: () -> Boolean = { false }): Boolean {
        progress.start(DongleStep.DONGLE_PRESENT)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !isCancelled()) {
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
            if (result.output.contains(usb.dongleUsbId, ignoreCase = true)) {
                progress.ok(DongleStep.DONGLE_PRESENT, usb.dongleUsbId)
                return true
            }
            Thread.sleep(500)
        }
        progress.fail(DongleStep.DONGLE_PRESENT, if (isCancelled()) "cancelled" else null)
        return false
    }

    /** STEP GADGET_SETUP. Mirrors dongle/android/setup.sh: g2 becomes iAP2 FunctionFS + CDC-NCM. */
    fun setupGadget(): Boolean {
        progress.start(DongleStep.GADGET_SETUP)
        val result = runRoot(gadgetSetupScript(), SETUP_TIMEOUT_MS)
        val ready = result.ok && fileExistsRoot("$ffs/ep0")
        if (ready) progress.ok(DongleStep.GADGET_SETUP)
        else progress.fail(DongleStep.GADGET_SETUP, result.output.trim().takeLast(200))
        return ready
    }

    private fun fileExistsRoot(path: String): Boolean =
        runRoot("[ -e $path ] && echo yes || echo no", SHORT_TIMEOUT_MS).output.contains("yes")

    /**
     * STEP BRIDGE_START. Launches cpbridge under root. Its stdout is streamed line by line into the
     * log with a `bridge:` prefix, and the USB-side steps (role switch, gadget enable) are marked
     * from the lines it prints, so the status advances without any extra plumbing.
     */
    fun startBridge(): Boolean {
        progress.start(DongleStep.BRIDGE_START)
        return try {
            val command = "exec ${helperFile.path} $ffs ${usb.bridgePort}"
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
        // the whole app every time the dongle session is closed.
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
     * (ADB/MTP/charging) stays dead until a reboot. Falls back to the configured defaults only when
     * nothing was captured (e.g. a previous run had already left the port disturbed).
     *
     * Safe to call more than once and when the run never started; after it, a later run captures
     * the USB state afresh.
     */
    @Synchronized
    fun stop() {
        val process = bridgeProcess
        bridgeProcess = null
        process?.destroyForcibly()
        if (usbStateCaptured || process != null) {
            val restoredRole = originalRole ?: usb.defaultRole
            val restoredUdc = originalG1Udc ?: usb.udcName
            runRoot(
                """
                pkill -9 $HELPER_NAME 2>/dev/null
                pkill -9 cpbridge 2>/dev/null
                sleep 1
                echo "" > $gadget/UDC 2>/dev/null
                echo "$restoredRole" > $role 2>/dev/null
                echo "$restoredUdc" > $g1Udc 2>/dev/null
                cat $role; echo "g1.udc=${'$'}(cat $g1Udc 2>/dev/null)"
                """.trimIndent(),
                RESET_TIMEOUT_MS,
            ).also { progress.log("USB handed back: ${it.output.trim().replace('\n', ' ')}") }
        }
        originalRole = null
        originalG1Udc = null
        usbStateCaptured = false
        if (hostScreenDisabled) {
            setHostScreen(enabled = true)
            hostScreenDisabled = false
        }
        bridgeReader?.interrupt()
        bridgeReader = null
        if (ownsUsb.compareAndSet(true, false)) USB_OWNER.release()
    }

    private fun gadgetSetupScript(): String = """
        G=$gadget
        FFS=$ffs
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

    companion object {
        private const val HELPER_NAME = "diplay-cpbridge"
        /** Where the build packages cpbridge (mobile/build.gradle.kts `buildCpbridge`). */
        const val HELPER_ASSET = "dongle/cpbridge-arm64-v8a"
        private const val HOST_ACTIVITY = "com.shilapi.xcertplay.CarPlayHostActivity"

        private const val ROOT_TIMEOUT_MS = 8_000L
        private const val SHORT_TIMEOUT_MS = 5_000L
        private const val RESET_TIMEOUT_MS = 10_000L
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val USB_OWNER_WAIT_MS = 20_000L

        /** Held from RESET_USB until [stop] has restored the USB state; shared by every screen. */
        private val USB_OWNER = Semaphore(1)

        private val SU_DIRECTORIES = listOf(
            "/system/bin", "/system/xbin", "/sbin", "/su/bin", "/data/adb/ksu/bin", "/debug_ramdisk", "/vendor/bin",
        )

        /**
         * Whether this device can plausibly run the dongle mode: an `su` binary is visible, the APK
         * carries the arm64 cpbridge helper, and Android is new enough. It never runs `su`, so it
         * does not raise a root prompt; [checkRoot] is the real test when a connection starts.
         */
        fun isSupported(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 26) return false
            if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) return false
            if (!hasHelper(context)) return false
            val path = System.getenv("PATH").orEmpty().split(':').filter { it.isNotBlank() }
            return (path + SU_DIRECTORIES).distinct().any { File(it, "su").exists() }
        }

        private fun hasHelper(context: Context): Boolean = try {
            context.assets.list(HELPER_ASSET.substringBeforeLast('/'))
                ?.contains(HELPER_ASSET.substringAfterLast('/')) == true
        } catch (_: Exception) {
            false
        }
    }
}
