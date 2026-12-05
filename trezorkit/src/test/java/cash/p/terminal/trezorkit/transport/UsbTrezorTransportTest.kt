package cash.p.terminal.trezorkit.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import cash.p.terminal.trezorkit.TrezorTransportException
import cash.p.terminal.trezorkit.TrezorUsbDisconnectedException
import cash.p.terminal.trezorkit.TrezorUsbOperationTimeoutException
import cash.p.terminal.trezorkit.TrezorUsbShortPacketException
import cash.p.terminal.trezorkit.TrezorUsbStaleChannelException
import cash.p.terminal.trezorkit.client.UsbTrezorClient
import cash.p.terminal.trezorkit.protocol.FramingCodec
import cash.p.terminal.trezorkit.protocol.MessageTypeRegistry
import cash.p.terminal.trezorkit.protocol.TrezorSession
import com.satoshilabs.trezor.lib.protobuf.TrezorMessage.MessageType
import com.satoshilabs.trezor.lib.protobuf.TrezorMessageManagement.Features
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class UsbTrezorTransportTest {
    private val usbManager = mockk<UsbManager>()
    private val device = mockk<UsbDevice>()
    private val usbInterface = mockk<UsbInterface>()
    private val endpointIn = mockk<UsbEndpoint>()
    private val endpointOut = mockk<UsbEndpoint>()
    private val connection = mockk<UsbDeviceConnection>()

    @Before
    fun setUp() {
        every { usbManager.deviceList } returns hashMapOf(DEVICE_NAME to device)
        every { usbManager.hasPermission(device) } returns true
        every { usbManager.openDevice(device) } returns connection
        every { device.vendorId } returns UsbTrezorTransport.VENDOR_ID
        every { device.productId } returns UsbTrezorTransport.PRODUCT_ID_FIRMWARE
        every { device.deviceName } returns DEVICE_NAME
        every { device.interfaceCount } returns 1
        every { device.getInterface(0) } returns usbInterface
        every { usbInterface.interfaceClass } returns 0xFF
        every { usbInterface.endpointCount } returns 2
        every { usbInterface.getEndpoint(0) } returns endpointIn
        every { usbInterface.getEndpoint(1) } returns endpointOut
        every { endpointIn.direction } returns UsbConstants.USB_DIR_IN
        every { endpointIn.type } returns UsbConstants.USB_ENDPOINT_XFER_BULK
        every { endpointOut.direction } returns UsbConstants.USB_DIR_OUT
        every { endpointOut.type } returns UsbConstants.USB_ENDPOINT_XFER_BULK
        every { connection.claimInterface(usbInterface, true) } returns true
        every { connection.releaseInterface(usbInterface) } returns true
        every { connection.close() } just Runs
        every {
            connection.bulkTransfer(endpointOut, any(), ITrezorTransport.PACKET_SIZE, any())
        } returns ITrezorTransport.PACKET_SIZE
        every {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        } answers {
            secondArg<ByteArray>().fill(READ_BYTE)
            ITrezorTransport.PACKET_SIZE
        }
    }

    @Test
    fun withRawChannel_validDevice_ownsConnectionLifecycle() = runTest {
        coordinator().withRawChannel { channel ->
            channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
            assertArrayEquals(
                ByteArray(ITrezorTransport.PACKET_SIZE) { READ_BYTE },
                channel.readPacket(),
            )
        }

        verify(exactly = 1) { connection.claimInterface(usbInterface, true) }
        verify(exactly = 1) { connection.releaseInterface(usbInterface) }
        verify(exactly = 1) { connection.close() }
    }

    @Test
    fun withRawChannel_successfulPackets_doNotQueryAttachmentPerPacket() = runTest {
        coordinator().withRawChannel { channel ->
            channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
            channel.readPacket()
        }

        verify(exactly = 1) { usbManager.deviceList }
    }

    @Test
    fun readPacket_expiredDeadline_doesNotPollUsb() = runTest {
        assertSuspendThrows<TrezorUsbOperationTimeoutException> {
            coordinator().withRawChannel {
                it.readPacket(System.nanoTime() - 1)
            }
        }

        verify(exactly = 0) {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        }
    }

    @Test
    fun readPacket_shortPacket_throwsTypedError() = runTest {
        every {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        } returns SHORT_PACKET_SIZE

        assertSuspendThrows<TrezorUsbShortPacketException> {
            coordinator().withRawChannel { it.readPacket() }
        }
    }

    @Test
    fun rawChannel_cancelDuringRead_unblocksAndIsIdempotent() = runTest {
        val transferStarted = CountDownLatch(1)
        val releaseTransfer = CountDownLatch(1)
        every {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        } answers {
            transferStarted.countDown()
            releaseTransfer.await(5, TimeUnit.SECONDS)
            -1
        }
        every { connection.close() } answers {
            releaseTransfer.countDown()
        }

        coordinator().withRawChannel { channel ->
            val failure = async(Dispatchers.IO) {
                try {
                    channel.readPacket()
                    null
                } catch (error: Throwable) {
                    error
                }
            }
            assertTrue(transferStarted.await(5, TimeUnit.SECONDS))

            channel.cancel()
            channel.cancel()

            assertTrue(failure.await() is TrezorUsbDisconnectedException)
        }

        verify(exactly = 1) { connection.close() }
    }

    @Test
    fun rawChannel_afterLeaseClosed_rejectsStaleUse() = runTest {
        lateinit var channel: TrezorRawUsbChannel
        coordinator().withRawChannel {
            channel = it
        }

        assertSuspendThrows<TrezorUsbStaleChannelException> {
            channel.readPacket()
        }
    }

    @Test
    fun suspendRead_cancelled_releasesCoordinatorLease() = runTest {
        val transferStarted = CountDownLatch(1)
        every {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        } answers {
            transferStarted.countDown()
            CountDownLatch(1).await()
            -1
        }
        val coordinator = coordinator()
        val read = async(Dispatchers.IO) {
            coordinator.withTransport { transport ->
                transport.open()
                transport.readPacket()
            }
        }
        assertTrue(transferStarted.await(5, TimeUnit.SECONDS))

        read.cancelAndJoin()
        every {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        } returns ITrezorTransport.PACKET_SIZE

        coordinator.withRawChannel {}

        verify(exactly = 2) { usbManager.openDevice(device) }
    }

    @Test
    fun transport_wrongVendor_rejectsDeviceBeforeOpen() = runTest {
        every { device.vendorId } returns 0x0001

        assertSuspendThrows<TrezorTransportException> {
            UsbTrezorTransport(usbManager, device, Dispatchers.Unconfined).open()
        }

        verify(exactly = 0) { usbManager.openDevice(any()) }
    }

    @Test
    fun transport_bootloaderProduct_rejectsDeviceBeforeOpen() = runTest {
        every { device.productId } returns UsbTrezorTransport.PRODUCT_ID_BOOTLOADER

        assertSuspendThrows<TrezorTransportException> {
            UsbTrezorTransport(usbManager, device, Dispatchers.Unconfined).open()
        }

        verify(exactly = 0) { usbManager.openDevice(any()) }
    }

    @Test
    fun withRawChannel_blockAndCloseFail_preservesBlockFailure() = runTest {
        val blockFailure = IllegalStateException("block")
        every { connection.releaseInterface(usbInterface) } throws IllegalStateException("close")

        val actual = assertSuspendThrows<IllegalStateException> {
            coordinator().withRawChannel { throw blockFailure }
        }

        assertSame(blockFailure, actual)
        assertTrue(actual.suppressed.isNotEmpty())
        verify(exactly = 1) { connection.close() }
    }

    @Test
    fun rawChannel_afterCloseAndReopen_isStaleAndNewConnectionReceivesNothing() = runTest {
        val transport = UsbTrezorTransport(usbManager, device, Dispatchers.Unconfined)
        transport.open()
        val oldChannel = transport.rawChannel()
        transport.close()
        transport.open()

        assertSuspendThrows<TrezorUsbStaleChannelException> {
            oldChannel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
        }

        verify(exactly = 2) { usbManager.openDevice(device) }
        verify(exactly = 0) { connection.bulkTransfer(any(), any(), any(), any()) }
        verify(exactly = 1) { connection.close() }
    }

    @Test
    fun connect_twiceOnOneClient_bothSessionsSucceed() = runTest {
        val features = Features.newBuilder().setMajorVersion(2).setMinorVersion(8).setPatchVersion(1)
            .setInitialized(true).build()
        val featuresPacket = FramingCodec.encode(MessageType.MessageType_Features_VALUE, features.toByteArray()).single()
        every {
            connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any())
        } answers {
            featuresPacket.copyInto(secondArg<ByteArray>())
            ITrezorTransport.PACKET_SIZE
        }
        val transport = UsbTrezorTransport(usbManager, device, Dispatchers.Unconfined)
        val client = UsbTrezorClient(TrezorSession(transport, MessageTypeRegistry, Dispatchers.Unconfined))

        val first = client.connect { getFeatures() }
        val second = client.connect { getFeatures() }

        assertEquals("2.8.1", first.firmwareVersion)
        assertEquals("2.8.1", second.firmwareVersion)
        verify(exactly = 2) { usbManager.openDevice(device) }
        verify(exactly = 2) { connection.close() }
    }

    @Test
    fun rawChannel_transferWhileCloseHoldsInterface_throwsStaleWithoutTransfer() = runTest {
        val transport = UsbTrezorTransport(usbManager, device, Dispatchers.Unconfined)
        transport.open()
        val channel = transport.rawChannel()
        var transfersRejected = false
        every { connection.releaseInterface(usbInterface) } answers {
            assertThrows(TrezorUsbStaleChannelException::class.java) {
                channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
            }
            assertThrows(TrezorUsbStaleChannelException::class.java) { channel.readPacket() }
            transfersRejected = true
            true
        }

        transport.close()

        assertTrue(transfersRejected)
        verify(exactly = 0) { connection.bulkTransfer(any(), any(), any(), any()) }
    }

    @Test
    fun open_vendorInterfaceAfterHid_claimsVendorInterfaceAndUsesItsEndpoints() = runTest {
        val hidInterface = mockk<UsbInterface>()
        val hidIn = endpoint(UsbConstants.USB_DIR_IN, UsbConstants.USB_ENDPOINT_XFER_INT)
        val hidOut = endpoint(UsbConstants.USB_DIR_OUT, UsbConstants.USB_ENDPOINT_XFER_INT)
        every { hidInterface.interfaceClass } returns HID_CLASS
        every { hidInterface.endpointCount } returns 2
        every { hidInterface.getEndpoint(0) } returns hidIn
        every { hidInterface.getEndpoint(1) } returns hidOut
        every { device.interfaceCount } returns 2
        every { device.getInterface(0) } returns hidInterface
        every { device.getInterface(1) } returns usbInterface
        every { usbInterface.getEndpoint(0) } returns endpointOut
        every { usbInterface.getEndpoint(1) } returns endpointIn

        coordinator().withRawChannel { channel ->
            channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
            channel.readPacket()
        }

        verify(exactly = 1) { connection.claimInterface(usbInterface, true) }
        verify(exactly = 0) { connection.claimInterface(hidInterface, any()) }
        verify(exactly = 1) { connection.bulkTransfer(endpointOut, any(), ITrezorTransport.PACKET_SIZE, any()) }
        verify(exactly = 1) { connection.bulkTransfer(endpointIn, any(), ITrezorTransport.PACKET_SIZE, any()) }
    }

    @Test
    fun writePacket_notPacketSized_throwsBeforeTransferAndNextLeaseWorks() = runTest {
        val coordinator = coordinator()

        assertSuspendThrows<IllegalArgumentException> {
            coordinator.withRawChannel { it.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE - 1)) }
        }

        verify(exactly = 0) { connection.bulkTransfer(any(), any(), any(), any()) }
        verify(exactly = 1) { connection.close() }
        coordinator.withRawChannel { it.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE)) }
        verify(exactly = 1) { connection.bulkTransfer(endpointOut, any(), ITrezorTransport.PACKET_SIZE, any()) }
    }

    private fun coordinator() = TrezorUsbCoordinator(
        AndroidTrezorUsbBackend(usbManager, { true }, Dispatchers.Unconfined),
    )

    private fun endpoint(direction: Int, type: Int) = mockk<UsbEndpoint> {
        every { this@mockk.direction } returns direction
        every { this@mockk.type } returns type
    }

    private companion object {
        const val HID_CLASS = 0x03
        const val DEVICE_NAME = "test-trezor"
        const val READ_BYTE: Byte = 0x2A
        const val SHORT_PACKET_SIZE = 12
    }
}
