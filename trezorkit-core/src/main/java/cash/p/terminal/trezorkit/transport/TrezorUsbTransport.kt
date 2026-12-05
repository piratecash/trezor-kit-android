package cash.p.terminal.trezorkit.transport

/** A Trezor packet transport that [TrezorUsbCoordinator] can also lend out as a raw channel. */
interface TrezorUsbTransport : ITrezorTransport {
    /** The open connection as a blocking channel; valid between [open] and [close]. */
    fun rawChannel(): TrezorRawUsbChannel

    companion object {
        const val VENDOR_ID = 0x1209
        const val PRODUCT_ID_FIRMWARE = 0x53C1
        const val PRODUCT_ID_BOOTLOADER = 0x53C0
    }
}
