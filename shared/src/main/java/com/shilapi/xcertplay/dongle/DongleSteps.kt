package com.shilapi.xcertplay.dongle

import android.util.Log

/**
 * The ordered steps of bringing CarPlay up over a wireless dongle on a rooted phone. The order
 * follows dongle/PROTOCOL.md. Each step carries a short Vietnamese label for the on-screen status
 * and a hint shown when it fails, so a tester can see exactly which step broke without reading
 * logcat. [englishLabel] is what the connection log and the CarPlay status use.
 */
enum class DongleStep(val label: String, val hint: String) {
    ROOT_CHECK(
        "Kiểm tra quyền root",
        "DiPlay cần quyền root. Hãy mở KernelSU/Magisk và cấp quyền su cho DiPlay.",
    ),
    PREP_HELPER(
        "Chuẩn bị cpbridge",
        "Không chép được cpbridge. Kiểm tra APK có asset dongle/cpbridge-arm64-v8a chưa (cần NDK khi build).",
    ),
    RESET_USB(
        "Đưa USB về trạng thái gốc",
        "Không reset được USB. Kiểm tra đường role switch và gadget g2 có đúng với máy này không.",
    ),
    DISABLE_HOST(
        "Tắt màn CarPlay tự mở",
        "Không tắt được CarPlayHostActivity; nó có thể tranh chấp dongle khi cắm USB.",
    ),
    DONGLE_PRESENT(
        "Tìm dongle (iPhone giả)",
        "Chưa thấy dongle ở chế độ iPhone (05AC:12A8). Hãy cho iPhone nối với dongle và bật Siri.",
    ),
    GADGET_SETUP(
        "Dựng gadget iAP2 + NCM",
        "Không dựng được gadget. Kiểm tra configfs/FunctionFS và quy tắc không rmdir gadget.",
    ),
    BRIDGE_START(
        "Khởi động cpbridge",
        "cpbridge không chạy. Xem log 'bridge:' để biết lỗi mở FunctionFS.",
    ),
    BRIDGE_CONNECT(
        "Nối app vào cpbridge",
        "Không nối được tới cpbridge trên cổng nội bộ. cpbridge có thể đã thoát sớm.",
    ),
    ROLE_SWITCH(
        "Đổi vai USB (0x51)",
        "Dongle không nhận 0x51 hoặc không đổi được role sang device. Xem log 'bridge:'.",
    ),
    USB_ENABLE(
        "Dongle bật gadget",
        "Dongle không bật gadget trong ~4 giây (thường do UDC/role sai cho máy này, hoặc usb0 thiếu địa chỉ).",
    ),
    IAP2_LINK(
        "Mở liên kết iAP2",
        "Không bắt tay được iAP2. Dongle có thể chưa gửi marker/SYN.",
    ),
    IDENTIFICATION(
        "Khai báo thiết bị",
        "Dongle từ chối hoặc không trả lời Identification.",
    ),
    MFI_AUTH(
        "Xác thực MFi",
        "Xác thực MFi thất bại. Kiểm tra chứng chỉ offline-mfi trong asset.",
    ),
    CARPLAY_AVAILABLE(
        "Chờ CarPlay sẵn sàng",
        "Không nhận được CarPlayAvailability (0x4300) từ dongle.",
    ),
    AIRPLAY_BIND(
        "Mở AirPlay trên usb0",
        "Không bind được AirPlay lên usb0. Kiểm tra fe80::2 và ip -6 rule.",
    ),
    START_SESSION(
        "Mời phiên CarPlay (0x4301)",
        "Không gửi được CarPlayStartSession.",
    ),
    AIRPLAY_ACTIVE(
        "Phiên AirPlay hoạt động",
        "Dongle không mở được phiên AirPlay (pairing/SETUP lỗi).",
    ),
    FIRST_FRAME(
        "Có hình CarPlay",
        "Chưa nhận được khung hình nào. Xem log stream 110.",
    );

    /** 1-based position shown to the user, e.g. "Bước 9/18". */
    val number: Int get() = ordinal + 1

    /** Language-neutral step name for logs and failure messages, e.g. "mfi auth". */
    val englishLabel: String get() = name.lowercase().replace('_', ' ')

    companion object {
        val count: Int get() = entries.size
    }
}

/** Outcome of a step, used both in the structured log line and the on-screen status. */
enum class DongleStepState { START, OK, FAIL }

/**
 * Receives step transitions so the UI can show "Bước X/Y: <label>" and surface failures. All
 * callbacks arrive on the worker thread; implementations must marshal to the main thread themselves.
 */
interface DongleProgressListener {
    fun onStep(step: DongleStep, state: DongleStepState, detail: String?)
    fun onLog(line: String)
}

/**
 * Emits one structured, greppable line per transition under a single logcat tag so a test session
 * can be followed with:  adb logcat -s DiPlay-Dongle:*
 *
 * Line shape:  step=09/18 MFI_AUTH state=OK elapsed=312ms total=4120ms detail=...
 */
class DongleProgress(private val listener: DongleProgressListener?) {
    private val startNanos = System.nanoTime()
    @Volatile private var stepStartNanos = startNanos

    fun log(message: String) {
        Log.i(TAG, message)
        listener?.onLog(message)
    }

    fun start(step: DongleStep, detail: String? = null) {
        stepStartNanos = System.nanoTime()
        emit(step, DongleStepState.START, detail)
    }

    fun ok(step: DongleStep, detail: String? = null) = emit(step, DongleStepState.OK, detail)

    fun fail(step: DongleStep, detail: String? = null) = emit(step, DongleStepState.FAIL, detail)

    private fun emit(step: DongleStep, state: DongleStepState, detail: String?) {
        val stepElapsed = (System.nanoTime() - stepStartNanos) / 1_000_000L
        val total = (System.nanoTime() - startNanos) / 1_000_000L
        val number = "%02d/%02d".format(step.number, DongleStep.count)
        val line = buildString {
            append("step=").append(number).append(' ').append(step.name)
            append(" state=").append(state.name)
            append(" elapsed=").append(stepElapsed).append("ms")
            append(" total=").append(total).append("ms")
            if (!detail.isNullOrBlank()) append(" detail=").append(detail)
        }
        when (state) {
            DongleStepState.FAIL -> Log.e(TAG, line)
            else -> Log.i(TAG, line)
        }
        listener?.onStep(step, state, detail)
    }

    companion object {
        const val TAG = "DiPlay-Dongle"
    }
}
