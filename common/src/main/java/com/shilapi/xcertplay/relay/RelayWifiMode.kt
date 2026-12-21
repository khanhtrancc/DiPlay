package com.shilapi.xcertplay.relay

import android.content.Context
import com.shilapi.relay.SessionMessage.WifiLinkMode
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/**
 * How the head unit's choice of Wi-Fi link maps onto DiPlay's wireless CarPlay setting.
 *
 * - [WifiLinkMode.SOURCE_HOTSPOT]: this phone's own hotspot, which the iPhone joins ([WirelessHotspotMode.MANUAL]).
 * - [WifiLinkMode.COMMON_WIFI] and [WifiLinkMode.CAR_PHONE_HOTSPOT]: both put this phone and the iPhone on one
 *   existing network ([WirelessHotspotMode.EXISTING_WIFI]); with the iPhone's hotspot, this phone is the one that
 *   joins it. DiPlay runs them the same way, so the difference is remembered here only to show it back.
 */
internal object RelayWifiMode {
    private const val PREFS = "relay_wifi_mode"
    private const val KEY_EXISTING_LINK = "existing_link"

    val supported: List<WifiLinkMode> = WifiLinkMode.entries

    /** Every link needs a network name and password: the hotspot's own, or the existing network's. */
    val credentialModes: List<WifiLinkMode> = WifiLinkMode.entries

    /** The stored network name of the link in use; the password is never sent to the head unit. */
    fun ssid(context: Context): String = when (hotspotMode(current(context) ?: return "")) {
        WirelessHotspotMode.MANUAL -> AirPlayPersistence.loadManualHotspotSsid(context)
        else -> AirPlayPersistence.loadExistingWifiSsid(context)
    }

    fun config(context: Context): com.shilapi.relay.SessionMessage.WifiConfig =
        com.shilapi.relay.SessionMessage.WifiConfig(supported, current(context), credentialModes, ssid(context))

    fun current(context: Context): WifiLinkMode? =
        current(AirPlayPersistence.loadWirelessHotspotMode(context), existingLink(context))

    /** Stores [ssid] and [password] for [link]'s network; a blank value keeps what is stored. */
    fun choose(context: Context, link: WifiLinkMode, ssid: String, password: String) {
        if (ssid.isNotBlank() || password.isNotBlank()) {
            if (link == WifiLinkMode.SOURCE_HOTSPOT) {
                if (ssid.isNotBlank()) AirPlayPersistence.saveManualHotspotSsid(context, ssid)
                if (password.isNotBlank()) AirPlayPersistence.saveManualHotspotPassphrase(context, password)
            } else {
                AirPlayPersistence.saveExistingWifiCredentials(
                    context,
                    ssid.ifBlank { AirPlayPersistence.loadExistingWifiSsid(context) },
                    password.ifBlank { AirPlayPersistence.loadExistingWifiPassphrase(context) },
                )
            }
        }
        choose(context, link)
    }

    fun choose(context: Context, link: WifiLinkMode) {
        if (link != WifiLinkMode.SOURCE_HOTSPOT) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_EXISTING_LINK, link.code).apply()
        }
        AirPlayPersistence.saveWirelessHotspotMode(context, hotspotMode(link))
    }

    fun hotspotMode(link: WifiLinkMode): WirelessHotspotMode = when (link) {
        WifiLinkMode.SOURCE_HOTSPOT -> WirelessHotspotMode.MANUAL
        WifiLinkMode.COMMON_WIFI, WifiLinkMode.CAR_PHONE_HOTSPOT -> WirelessHotspotMode.EXISTING_WIFI
    }

    fun current(mode: WirelessHotspotMode, existingLink: WifiLinkMode): WifiLinkMode? = when (mode) {
        WirelessHotspotMode.MANUAL -> WifiLinkMode.SOURCE_HOTSPOT
        WirelessHotspotMode.EXISTING_WIFI -> existingLink
        // Wi-Fi Direct (and the local-only hotspot, which DiPlay does not offer) is not one of the three links.
        WirelessHotspotMode.WIFI_P2P, WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> null
    }

    private fun existingLink(context: Context): WifiLinkMode {
        val code = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_EXISTING_LINK, 0)
        return WifiLinkMode.of(code)?.takeIf { it != WifiLinkMode.SOURCE_HOTSPOT } ?: WifiLinkMode.COMMON_WIFI
    }
}
