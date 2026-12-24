package com.shilapi.relay

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A byte link to the other side of the USB cable. */
interface RelayUsbLink : Closeable {
    val input: InputStream
    val output: OutputStream
}

/** Head-unit side of Android Open Accessory: switch the phone into accessory mode, then talk bulk. */
object AoaHost {
    const val GOOGLE_VENDOR_ID = 0x18D1
    private val ACCESSORY_PRODUCT_IDS = 0x2D00..0x2D05

    private const val REQUEST_GET_PROTOCOL = 51
    private const val REQUEST_SEND_STRING = 52
    private const val REQUEST_START = 53
    private const val TIMEOUT_MS = 1000

    fun isAccessory(device: UsbDevice): Boolean =
        device.vendorId == GOOGLE_VENDOR_ID && device.productId in ACCESSORY_PRODUCT_IDS

    /** The phone's AOA protocol version, or -1 when it does not speak AOA. */
    fun protocolVersion(connection: UsbDeviceConnection): Int {
        val buffer = ByteArray(2)
        val read = connection.controlTransfer(
            UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR,
            REQUEST_GET_PROTOCOL, 0, 0, buffer, buffer.size, TIMEOUT_MS,
        )
        if (read != 2) return -1
        return (buffer[0].toInt() and 0xFF) or ((buffer[1].toInt() and 0xFF) shl 8)
    }

    /**
     * Sends the relay's identification strings and asks the phone to restart as an accessory.
     * The phone then leaves the bus and comes back as [GOOGLE_VENDOR_ID] with an accessory product id.
     */
    fun switchToAccessory(connection: UsbDeviceConnection): Int {
        val protocol = protocolVersion(connection)
        if (protocol < 1) throw IOException("device does not support Android Open Accessory (protocol $protocol)")
        val strings = listOf(
            RelayProtocol.AOA_MANUFACTURER,
            RelayProtocol.AOA_MODEL,
            RelayProtocol.AOA_DESCRIPTION,
            RelayProtocol.AOA_VERSION,
            RelayProtocol.AOA_URI,
            RelayProtocol.AOA_SERIAL,
        )
        strings.forEachIndexed { index, value ->
            val bytes = (value + "\u0000").toByteArray(Charsets.UTF_8)
            val sent = connection.controlTransfer(
                UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR,
                REQUEST_SEND_STRING, 0, index, bytes, bytes.size, TIMEOUT_MS,
            )
            if (sent < 0) throw IOException("AOA string $index was refused")
        }
        val started = connection.controlTransfer(
            UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR,
            REQUEST_START, 0, 0, null, 0, TIMEOUT_MS,
        )
        if (started < 0) throw IOException("AOA start was refused")
        return protocol
    }

    /**
     * Resets [connection]'s device on the bus, for a phone that no longer answers a switch. The method is hidden
     * from apps; false when this Android version does not allow it.
     */
    fun reset(connection: UsbDeviceConnection): Boolean =
        runCatching { UsbDeviceConnection::class.java.getMethod("resetDevice").invoke(connection) == true }.getOrDefault(false)

    /** Opens the bulk link of a device already in accessory mode. Needs USB permission for [device]. */
    fun open(manager: UsbManager, device: UsbDevice): RelayUsbLink {
        if (!isAccessory(device)) throw IOException("device is not in accessory mode")
        val connection = manager.openDevice(device) ?: throw IOException("cannot open USB device")
        try {
            for (index in 0 until device.interfaceCount) {
                val usbInterface = device.getInterface(index)
                val endpoints = (0 until usbInterface.endpointCount).map { usbInterface.getEndpoint(it) }
                    .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                val inEndpoint = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: continue
                val outEndpoint = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: continue
                if (!connection.claimInterface(usbInterface, true)) throw IOException("cannot claim interface $index")
                return HostLink(connection, usbInterface, inEndpoint, outEndpoint)
            }
            throw IOException("accessory has no bulk interface")
        } catch (error: Throwable) {
            connection.close()
            throw error
        }
    }

    private class HostLink(
        private val connection: UsbDeviceConnection,
        private val usbInterface: UsbInterface,
        private val inEndpoint: UsbEndpoint,
        private val outEndpoint: UsbEndpoint,
    ) : RelayUsbLink {
        @Volatile private var closed = false

        // Timeout 0 waits for data; closing the connection ends the wait with -1.
        override val input: InputStream = UsbChunkInputStream(
            readChunk = RetryingRead({ closed }) { buffer -> connection.bulkTransfer(inEndpoint, buffer, buffer.size, 0) },
        )

        override val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                var offset = off
                val end = off + len
                while (offset < end) {
                    if (closed) throw IOException("USB link closed")
                    val count = minOf(RelayProtocol.USB_CHUNK, end - offset)
                    val sent = connection.bulkTransfer(outEndpoint, b, offset, count, WRITE_TIMEOUT_MS)
                    if (sent <= 0) throw IOException("USB bulk write failed ($sent)")
                    offset += sent
                }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            // Ends a read that waits in the kernel; the device may already be gone.
            runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
        }

        companion object {
            const val WRITE_TIMEOUT_MS = 2000
        }
    }
}

/** Phone side of Android Open Accessory. */
object AoaAccessory {
    /** Whether [accessory] is a head unit that speaks the relay protocol. */
    fun isRelay(accessory: UsbAccessory): Boolean =
        accessory.manufacturer == RelayProtocol.AOA_MANUFACTURER && accessory.model == RelayProtocol.AOA_MODEL

    /** Opens [accessory]. Needs USB permission, which the system grants when it starts the app for it. */
    fun open(manager: UsbManager, accessory: UsbAccessory): RelayUsbLink {
        val descriptor = manager.openAccessory(accessory) ?: throw IOException("cannot open USB accessory")
        return AccessoryLink(descriptor)
    }

    private class AccessoryLink(private val descriptor: ParcelFileDescriptor) : RelayUsbLink {
        private val fileInput = FileInputStream(descriptor.fileDescriptor)
        private val fileOutput = FileOutputStream(descriptor.fileDescriptor)

        override val input: InputStream = UsbChunkInputStream { buffer -> fileInput.read(buffer, 0, buffer.size) }
        override val output: OutputStream = fileOutput

        override fun close() {
            runCatching { fileInput.close() }
            runCatching { fileOutput.close() }
            runCatching { descriptor.close() }
        }
    }
}
