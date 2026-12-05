package cash.p.terminal.trezorkit.transport

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

internal fun UsbManager.isAttached(device: UsbDevice): Boolean =
    deviceList.values.any { it.deviceName == device.deviceName }
