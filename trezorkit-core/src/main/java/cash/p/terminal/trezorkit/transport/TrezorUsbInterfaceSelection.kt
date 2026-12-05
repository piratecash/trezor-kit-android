package cash.p.terminal.trezorkit.transport

/** [transferType] is the USB descriptor value: [TRANSFER_BULK] or [TRANSFER_INTERRUPT] among others. */
data class TrezorUsbEndpointDescriptor(val isIn: Boolean, val transferType: Int) {
    companion object {
        const val TRANSFER_BULK = 2
        const val TRANSFER_INTERRUPT = 3
    }
}

data class TrezorUsbInterfaceDescriptor(
    val interfaceClass: Int,
    val endpoints: List<TrezorUsbEndpointDescriptor>,
)

/** Indices into the descriptor lists passed to [selectTrezorUsbInterface]. */
data class TrezorUsbInterfaceSelection(
    val interfaceIndex: Int,
    val endpointInIndex: Int,
    val endpointOutIndex: Int,
)

/**
 * The vendor-class interface with an IN/OUT endpoint pair, else the first interface with such a pair;
 * bulk endpoints are preferred over interrupt ones.
 */
fun selectTrezorUsbInterface(
    interfaces: List<TrezorUsbInterfaceDescriptor>,
): TrezorUsbInterfaceSelection? {
    var fallback: TrezorUsbInterfaceSelection? = null
    interfaces.forEachIndexed { index, usbInterface ->
        val endpointIn = usbInterface.endpoints.pickEndpoint(isIn = true) ?: return@forEachIndexed
        val endpointOut = usbInterface.endpoints.pickEndpoint(isIn = false) ?: return@forEachIndexed
        val selection = TrezorUsbInterfaceSelection(index, endpointIn, endpointOut)
        if (usbInterface.interfaceClass == VENDOR_INTERFACE_CLASS) return selection
        if (fallback == null) fallback = selection
    }
    return fallback
}

private fun List<TrezorUsbEndpointDescriptor>.pickEndpoint(isIn: Boolean): Int? {
    fun indexOf(transferType: Int) =
        indexOfFirst { it.isIn == isIn && it.transferType == transferType }.takeIf { it >= 0 }
    return indexOf(TrezorUsbEndpointDescriptor.TRANSFER_BULK)
        ?: indexOf(TrezorUsbEndpointDescriptor.TRANSFER_INTERRUPT)
}

private const val VENDOR_INTERFACE_CLASS = 0xFF
