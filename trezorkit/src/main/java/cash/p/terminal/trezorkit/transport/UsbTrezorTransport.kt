package cash.p.terminal.trezorkit.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import cash.p.terminal.trezorkit.TrezorTransportException
import cash.p.terminal.trezorkit.TrezorUsbDisconnectedException
import cash.p.terminal.trezorkit.TrezorUsbInterfaceUnavailableException
import cash.p.terminal.trezorkit.TrezorUsbOpenFailedException
import cash.p.terminal.trezorkit.TrezorUsbPermissionDeniedException
import cash.p.terminal.trezorkit.TrezorUsbShortPacketException
import cash.p.terminal.trezorkit.TrezorUsbStaleChannelException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android USB transport that also exposes its active connection as a raw packet channel.
 */
class UsbTrezorTransport internal constructor(
    private val usbManager: UsbManager,
    private val usbDevice: UsbDevice,
    dispatcher: CoroutineDispatcher,
) : BlockingTrezorUsbTransport(dispatcher) {
    constructor(usbManager: UsbManager, usbDevice: UsbDevice) :
        this(usbManager, usbDevice, Dispatchers.IO)

    override fun openConnection(): TrezorBlockingConnection {
        if (
            usbDevice.vendorId != VENDOR_ID ||
            usbDevice.productId != PRODUCT_ID_FIRMWARE
        ) {
            throw TrezorTransportException(
                "Not a Trezor device in firmware mode " +
                    "(vendorId=${usbDevice.vendorId}, productId=${usbDevice.productId})",
            )
        }
        if (!usbManager.hasPermission(usbDevice)) {
            throw TrezorUsbPermissionDeniedException()
        }
        val selection = selectCommunicationInterface()
            ?: throw TrezorUsbInterfaceUnavailableException()
        val connection = usbManager.openDevice(usbDevice)
            ?: throw TrezorUsbOpenFailedException()
        try {
            if (!connection.claimInterface(selection.usbInterface, true)) {
                throw TrezorUsbInterfaceUnavailableException()
            }
            return UsbConnection(
                connection,
                selection.usbInterface,
                selection.endpointIn,
                selection.endpointOut,
            )
        } catch (error: Throwable) {
            try {
                connection.close()
            } catch (cleanupError: RuntimeException) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }
    }

    private inner class UsbConnection(
        private val connection: UsbDeviceConnection,
        private val usbInterface: UsbInterface,
        private val endpointIn: UsbEndpoint,
        private val endpointOut: UsbEndpoint,
    ) : TrezorBlockingConnection {
        private val released = AtomicBoolean(false)

        override fun close() {
            if (!released.compareAndSet(false, true)) return
            var failure: Throwable? = null
            try {
                connection.releaseInterface(usbInterface)
            } catch (error: RuntimeException) {
                failure = error
            }
            try {
                connection.close()
            } catch (error: RuntimeException) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
            failure?.let {
                throw TrezorTransportException("Unable to close Trezor USB connection", it)
            }
        }

        override fun writePacket(packet: ByteArray) {
            val written = transfer(endpointOut, packet, WRITE_TIMEOUT_MS)
            when {
                released.get() -> throw TrezorUsbDisconnectedException()
                written == ITrezorTransport.PACKET_SIZE -> Unit
                written in 1 until ITrezorTransport.PACKET_SIZE ->
                    throw TrezorUsbShortPacketException("write", written)
                !isAttached() -> throw TrezorUsbDisconnectedException()
                written != ITrezorTransport.PACKET_SIZE ->
                    throw TrezorTransportException("Trezor USB write failed")
            }
        }

        override fun readPacket(deadlineNanos: Long): ByteArray {
            val packet = ByteArray(ITrezorTransport.PACKET_SIZE)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val read = transfer(endpointIn, packet, pollTimeoutMs(deadlineNanos))
                when {
                    released.get() -> throw TrezorUsbDisconnectedException()
                    read == ITrezorTransport.PACKET_SIZE -> return packet
                    read > 0 -> throw TrezorUsbShortPacketException("read", read)
                    read < 0 && !isAttached() -> throw TrezorUsbDisconnectedException()
                }
            }
        }

        private fun transfer(endpoint: UsbEndpoint, packet: ByteArray, timeoutMs: Int): Int {
            // Close may still hold the claimed interface; no new transfer may reach the device then.
            if (released.get()) throw TrezorUsbStaleChannelException()
            return try {
                connection.bulkTransfer(endpoint, packet, packet.size, timeoutMs)
            } catch (error: RuntimeException) {
                if (released.get() || !isAttached()) {
                    throw TrezorUsbDisconnectedException()
                }
                throw TrezorTransportException("Trezor USB transfer failed", error)
            }
        }
    }

    private fun isAttached(): Boolean = usbManager.isAttached(usbDevice)

    private fun selectCommunicationInterface(): InterfaceSelection? {
        val interfaces = (0 until usbDevice.interfaceCount).map(usbDevice::getInterface)
        val selection = selectTrezorUsbInterface(interfaces.map { it.descriptor() }) ?: return null
        val usbInterface = interfaces[selection.interfaceIndex]
        return InterfaceSelection(
            usbInterface = usbInterface,
            endpointIn = usbInterface.getEndpoint(selection.endpointInIndex),
            endpointOut = usbInterface.getEndpoint(selection.endpointOutIndex),
        )
    }

    private fun UsbInterface.descriptor() = TrezorUsbInterfaceDescriptor(
        interfaceClass = interfaceClass,
        endpoints = (0 until endpointCount).map { index ->
            val endpoint = getEndpoint(index)
            TrezorUsbEndpointDescriptor(endpoint.direction == UsbConstants.USB_DIR_IN, endpoint.type)
        },
    )

    private data class InterfaceSelection(
        val usbInterface: UsbInterface,
        val endpointIn: UsbEndpoint,
        val endpointOut: UsbEndpoint,
    )

    companion object {
        const val VENDOR_ID = TrezorUsbTransport.VENDOR_ID
        const val PRODUCT_ID_FIRMWARE = TrezorUsbTransport.PRODUCT_ID_FIRMWARE
        const val PRODUCT_ID_BOOTLOADER = TrezorUsbTransport.PRODUCT_ID_BOOTLOADER
        private const val WRITE_TIMEOUT_MS = 5_000
    }
}
