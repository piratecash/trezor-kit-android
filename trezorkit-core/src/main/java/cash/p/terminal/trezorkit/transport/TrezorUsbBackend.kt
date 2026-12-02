package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorNotInitializedException
import cash.p.terminal.trezorkit.TrezorUsbDeviceNotFoundException

/** Platform USB access for [TrezorUsbCoordinator]; [D] is the platform's device handle. */
interface TrezorUsbBackend<D : Any> {
    /** False where the OS has no runtime grant to ask for: the coordinator then skips permission checks. */
    val requiresPermissionGrant: Boolean
        get() = false

    /**
     * @throws TrezorNotInitializedException only a bootloader-mode Trezor is attached.
     * @throws TrezorUsbDeviceNotFoundException no Trezor is attached.
     */
    fun findDevice(): D

    fun hasPermission(device: D): Boolean = true

    /** Asks the user for access; returns whether it was granted. */
    suspend fun requestPermission(device: D): Boolean = true

    /** Returns an unopened transport; the coordinator closes it before releasing the connection. */
    fun createTransport(device: D): TrezorUsbTransport

    fun isAttached(device: D): Boolean
}

/** The attached Trezor in firmware mode, for [TrezorUsbBackend.findDevice]. */
fun <D> Iterable<D>.findTrezorFirmwareDevice(vendorId: (D) -> Int, productId: (D) -> Int): D {
    val trezorDevices = filter { vendorId(it) == TrezorUsbTransport.VENDOR_ID }
    return trezorDevices.firstOrNull { productId(it) == TrezorUsbTransport.PRODUCT_ID_FIRMWARE }
        ?: if (trezorDevices.any { productId(it) == TrezorUsbTransport.PRODUCT_ID_BOOTLOADER }) {
            throw TrezorNotInitializedException(
                "Trezor is in bootloader mode. Complete setup on the device.",
            )
        } else {
            throw TrezorUsbDeviceNotFoundException()
        }
}
