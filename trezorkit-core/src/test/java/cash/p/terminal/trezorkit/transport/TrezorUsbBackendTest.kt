package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorNotInitializedException
import cash.p.terminal.trezorkit.TrezorUsbDeviceNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TrezorUsbBackendTest {

    @Test
    fun findTrezorFirmwareDevice_firmwareAfterBootloaderAndOtherVendor_returnsFirmware() {
        val firmware = Device(TrezorUsbTransport.VENDOR_ID, TrezorUsbTransport.PRODUCT_ID_FIRMWARE)
        val devices = listOf(
            Device(OTHER_VENDOR_ID, TrezorUsbTransport.PRODUCT_ID_FIRMWARE),
            Device(TrezorUsbTransport.VENDOR_ID, TrezorUsbTransport.PRODUCT_ID_BOOTLOADER),
            firmware,
        )

        assertEquals(firmware, devices.find())
    }

    @Test
    fun findTrezorFirmwareDevice_onlyBootloader_throwsNotInitialized() {
        val devices = listOf(Device(TrezorUsbTransport.VENDOR_ID, TrezorUsbTransport.PRODUCT_ID_BOOTLOADER))

        assertThrows(TrezorNotInitializedException::class.java) { devices.find() }
    }

    @Test
    fun findTrezorFirmwareDevice_noTrezor_throwsNotFound() {
        val devices = listOf(Device(OTHER_VENDOR_ID, TrezorUsbTransport.PRODUCT_ID_FIRMWARE))

        assertThrows(TrezorUsbDeviceNotFoundException::class.java) { devices.find() }
    }

    private fun List<Device>.find() = findTrezorFirmwareDevice(Device::vendorId, Device::productId)

    private data class Device(val vendorId: Int, val productId: Int)

    private companion object {
        const val OTHER_VENDOR_ID = 0x0001
    }
}
