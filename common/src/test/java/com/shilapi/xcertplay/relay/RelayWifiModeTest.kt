package com.shilapi.xcertplay.relay

import com.shilapi.relay.SessionMessage.WifiLinkMode
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayWifiModeTest {
    @Test
    fun linksMapToTheWirelessSetting() {
        assertEquals(WirelessHotspotMode.MANUAL, RelayWifiMode.hotspotMode(WifiLinkMode.SOURCE_HOTSPOT))
        assertEquals(WirelessHotspotMode.EXISTING_WIFI, RelayWifiMode.hotspotMode(WifiLinkMode.COMMON_WIFI))
        assertEquals(WirelessHotspotMode.EXISTING_WIFI, RelayWifiMode.hotspotMode(WifiLinkMode.CAR_PHONE_HOTSPOT))
    }

    @Test
    fun currentShowsTheRememberedExistingNetworkKind() {
        assertEquals(WifiLinkMode.SOURCE_HOTSPOT, RelayWifiMode.current(WirelessHotspotMode.MANUAL, WifiLinkMode.COMMON_WIFI))
        assertEquals(
            WifiLinkMode.CAR_PHONE_HOTSPOT,
            RelayWifiMode.current(WirelessHotspotMode.EXISTING_WIFI, WifiLinkMode.CAR_PHONE_HOTSPOT),
        )
        assertNull(RelayWifiMode.current(WirelessHotspotMode.WIFI_P2P, WifiLinkMode.COMMON_WIFI))
    }
}
