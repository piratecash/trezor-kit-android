package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.transport.TrezorUsbEndpointDescriptor.Companion.TRANSFER_BULK
import cash.p.terminal.trezorkit.transport.TrezorUsbEndpointDescriptor.Companion.TRANSFER_INTERRUPT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrezorUsbInterfaceSelectionTest {

    @Test
    fun selectTrezorUsbInterface_vendorClassAfterOther_prefersVendorClass() {
        val selection = selectTrezorUsbInterface(
            listOf(
                usbInterface(HID_CLASS, endpoint(true, TRANSFER_INTERRUPT), endpoint(false, TRANSFER_INTERRUPT)),
                usbInterface(VENDOR_CLASS, endpoint(false, TRANSFER_BULK), endpoint(true, TRANSFER_BULK)),
            ),
        )

        assertEquals(TrezorUsbInterfaceSelection(interfaceIndex = 1, endpointInIndex = 1, endpointOutIndex = 0), selection)
    }

    @Test
    fun selectTrezorUsbInterface_noVendorClass_takesFirstInterfaceWithPair() {
        val selection = selectTrezorUsbInterface(
            listOf(
                usbInterface(HID_CLASS, endpoint(true, TRANSFER_INTERRUPT)),
                usbInterface(HID_CLASS, endpoint(true, TRANSFER_INTERRUPT), endpoint(false, TRANSFER_INTERRUPT)),
                usbInterface(HID_CLASS, endpoint(true, TRANSFER_BULK), endpoint(false, TRANSFER_BULK)),
            ),
        )

        assertEquals(TrezorUsbInterfaceSelection(interfaceIndex = 1, endpointInIndex = 0, endpointOutIndex = 1), selection)
    }

    @Test
    fun selectTrezorUsbInterface_bulkAndInterrupt_prefersBulk() {
        val selection = selectTrezorUsbInterface(
            listOf(
                usbInterface(
                    VENDOR_CLASS,
                    endpoint(true, TRANSFER_INTERRUPT),
                    endpoint(false, TRANSFER_INTERRUPT),
                    endpoint(true, TRANSFER_BULK),
                    endpoint(false, TRANSFER_BULK),
                ),
            ),
        )

        assertEquals(TrezorUsbInterfaceSelection(interfaceIndex = 0, endpointInIndex = 2, endpointOutIndex = 3), selection)
    }

    @Test
    fun selectTrezorUsbInterface_noInOutPair_returnsNull() {
        val selection = selectTrezorUsbInterface(
            listOf(
                usbInterface(VENDOR_CLASS, endpoint(true, TRANSFER_BULK), endpoint(true, TRANSFER_INTERRUPT)),
                usbInterface(VENDOR_CLASS, endpoint(true, CONTROL), endpoint(false, CONTROL)),
            ),
        )

        assertNull(selection)
    }

    private fun usbInterface(interfaceClass: Int, vararg endpoints: TrezorUsbEndpointDescriptor) =
        TrezorUsbInterfaceDescriptor(interfaceClass, endpoints.toList())

    private fun endpoint(isIn: Boolean, transferType: Int) = TrezorUsbEndpointDescriptor(isIn, transferType)

    private companion object {
        const val VENDOR_CLASS = 0xFF
        const val HID_CLASS = 0x03
        const val CONTROL = 0
    }
}
