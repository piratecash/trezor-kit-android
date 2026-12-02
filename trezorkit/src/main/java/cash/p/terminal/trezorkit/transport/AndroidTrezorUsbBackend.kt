package cash.p.terminal.trezorkit.transport

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

class AndroidTrezorUsbBackend internal constructor(
    private val usbManager: UsbManager,
    private val permissionRequester: UsbPermissionRequester,
    private val dispatcher: CoroutineDispatcher,
) : TrezorUsbBackend<UsbDevice> {
    constructor(usbManager: UsbManager, permissionRequester: UsbPermissionRequester) :
        this(usbManager, permissionRequester, Dispatchers.IO)

    override val requiresPermissionGrant: Boolean = true

    override fun findDevice(): UsbDevice =
        usbManager.deviceList.values.findTrezorFirmwareDevice(UsbDevice::getVendorId, UsbDevice::getProductId)

    override fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    override suspend fun requestPermission(device: UsbDevice): Boolean =
        permissionRequester.requestPermission(device)

    override fun createTransport(device: UsbDevice): TrezorUsbTransport =
        UsbTrezorTransport(usbManager, device, dispatcher)

    override fun isAttached(device: UsbDevice): Boolean = usbManager.isAttached(device)
}
