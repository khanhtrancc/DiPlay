package com.shilapi.xcertplay.dongle

import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DongleUsbConfigTest {
    @Test fun defaultsAreTheVerifiedXiaomiPaths() {
        val usb = CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            transport = CarPlayTransport.DONGLE,
            identification = Iap2IdentificationConfig("DiPlay", "DiPlay1,1", "DiPlay", "1", "1.0", "1.0", 0),
        ).dongle
        assertEquals("/config/usb_gadget/g2", usb.gadgetPath)
        assertEquals("/config/usb_gadget/g1/UDC", usb.systemGadgetUdcPath)
        assertEquals("a600000.dwc3", usb.udcName)
        assertEquals("/sys/class/usb_role/a600000.ssusb-role-switch/role", usb.roleSwitchPath)
        assertEquals("/dev/usb-ffs/iap2", usb.functionFsPath)
        assertEquals("usb0", usb.ncmInterface)
        assertEquals(19876, usb.bridgePort)
    }

    @Test fun overridesThatWouldBreakTheRootScriptsAreRejected() {
        for (bad in listOf("", "usb0; reboot", "a\"b", "\$(id)", "a`b`", "x\ny")) {
            assertThrows(bad, IllegalArgumentException::class.java) { DongleUsbConfig(ncmInterface = bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { DongleUsbConfig(bridgePort = 0) }
        assertEquals("rndis0", DongleUsbConfig(ncmInterface = "rndis0").ncmInterface)
    }

    @Test fun eighteenNumberedStepsInProtocolOrder() {
        assertEquals(18, DongleStep.count)
        assertEquals(1, DongleStep.ROOT_CHECK.number)
        assertEquals(18, DongleStep.FIRST_FRAME.number)
        assertEquals("mfi auth", DongleStep.MFI_AUTH.englishLabel)
    }
}
