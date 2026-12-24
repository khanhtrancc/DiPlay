package com.shilapi.relay

import java.io.IOException

/** Constants shared by the head unit, the Relay Hub and source apps (docs/PHONE_RELAY.md). */
object RelayProtocol {
    /**
     * Sent in every hello. Peers with another version refuse each other, so raise it only for a change an older
     * peer cannot ignore; unknown message types are ignored and need no new version.
     */
    const val VERSION = 1

    /** Channel 0 carries control messages between the hub and the head unit. */
    const val CONTROL_CHANNEL = 0

    /** Highest channel a source session can use. */
    const val MAX_SESSION_CHANNEL = 254

    /** Filler frame the writer adds so that no USB write ends on a full packet (see [ChannelFrameWriter]). */
    const val PAD_CHANNEL = 255

    const val MAX_PAYLOAD = 4 * 1024 * 1024

    /**
     * Size of every USB bulk read. Older Android versions limit a bulk transfer to 16 KiB, and an
     * accessory read shorter than the host's write can lose data.
     */
    const val USB_CHUNK = 16 * 1024

    /** Strings the head unit sends to put the phone into accessory mode; the hub's filter matches them. */
    const val AOA_MANUFACTURER = "DiPlay"
    const val AOA_MODEL = "RelayHub"
    const val AOA_DESCRIPTION = "DiPlay phone relay"
    const val AOA_VERSION = "1"
    const val AOA_URI = "https://github.com/shihabal3amri/DiPlay"
    const val AOA_SERIAL = "relay"

    /** Intent action of a source app's service that the hub binds to. */
    const val SOURCE_ACTION = "com.shilapi.relay.SOURCE"
}

class RelayProtocolException(message: String) : IOException(message)
