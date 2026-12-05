package cash.p.terminal.trezorkit.transport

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class UdpTrezorTransportTest {
    private val emulator = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
    private val backend = UdpTrezorBackend(emulator.localPort, Dispatchers.IO)
    private val coordinator = TrezorUsbCoordinator(backend)

    @After
    fun tearDown() {
        emulator.close()
    }

    @Test
    fun rawChannel_writeThenRead_exchangesOneDatagramPerPacket() = runTest {
        val request = ByteArray(ITrezorTransport.PACKET_SIZE) { 1 }
        val response = ByteArray(ITrezorTransport.PACKET_SIZE) { 2 }

        val received = coordinator.withRawChannel { channel ->
            channel.writePacket(request)
            val datagram = receiveFromClient()
            assertArrayEquals(request, datagram.data.copyOf(datagram.length))
            emulator.send(DatagramPacket(response, response.size, datagram.socketAddress))
            channel.readPacket()
        }

        assertArrayEquals(response, received)
    }

    @Test
    fun rawChannel_notPacketSizedWrite_throwsWithoutSending() = runTest {
        assertSuspendThrows<IllegalArgumentException> {
            coordinator.withRawChannel { it.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE - 1)) }
        }

        emulator.soTimeout = NOTHING_SENT_WAIT_MS
        assertThrows(SocketTimeoutException::class.java) { receiveFromClient() }
    }

    @Test
    fun rawChannel_shortDatagram_throwsShortPacket() = runTest {
        assertSuspendThrows<TrezorUsbShortPacketException> {
            coordinator.withRawChannel { channel ->
                channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
                emulator.send(DatagramPacket(ByteArray(SHORT_SIZE), SHORT_SIZE, receiveFromClient().socketAddress))
                channel.readPacket()
            }
        }
    }

    @Test
    fun rawChannel_oversizedDatagram_throwsWrongSizePacket() = runTest {
        assertSuspendThrows<TrezorUsbShortPacketException> {
            coordinator.withRawChannel { channel ->
                channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
                val oversized = ITrezorTransport.PACKET_SIZE + 1
                emulator.send(DatagramPacket(ByteArray(oversized), oversized, receiveFromClient().socketAddress))
                channel.readPacket()
            }
        }
    }

    // runBlocking: the session's operation timeout must run on real time, not runTest's virtual clock.
    @Test
    fun connect_twiceOnOneClient_bothSessionsSucceed() = runBlocking {
        val transport = backend.createTransport(backend.findDevice())
        val client = UsbTrezorClient(TrezorSession(transport, MessageTypeRegistry))
        val peer = thread { repeat(2) { answerInitializeWithFeatures() } }

        val first = client.connect { getFeatures() }
        val second = client.connect { getFeatures() }
        peer.join()

        assertEquals(FIRMWARE_VERSION, first.firmwareVersion)
        assertEquals(FIRMWARE_VERSION, second.firmwareVersion)
    }

    @Test
    fun close_concurrentCloses_bothReturnAfterSocketClosed() = runTest {
        val firstCloseEntered = CountDownLatch(1)
        val releaseFirstClose = CountDownLatch(1)
        val socket = object : DatagramSocket() {
            private val first = AtomicBoolean(true)

            override fun close() {
                if (first.getAndSet(false)) {
                    firstCloseEntered.countDown()
                    releaseFirstClose.await()
                }
                super.close()
            }
        }
        val transport = object : UdpTrezorTransport(emulatorAddress(), Dispatchers.IO) {
            override fun newSocket(): DatagramSocket = socket
        }
        transport.open()

        val firstClose = thread { transport.close() }
        firstCloseEntered.await()
        var closedWhenSecondReturned = false
        // A close that waits for the first one is also correct, so the second close must not block the test.
        val secondClose = thread {
            transport.close()
            closedWhenSecondReturned = socket.isClosed
        }
        secondClose.join(SECOND_CLOSE_WAIT_MS)
        releaseFirstClose.countDown()
        firstClose.join()
        secondClose.join()

        assertTrue(closedWhenSecondReturned)
        assertTrue(socket.isClosed)
    }

    @Test
    fun rawChannel_deadlinePassesWithoutReply_throwsTimeout() = runTest {
        assertSuspendThrows<TrezorUsbOperationTimeoutException> {
            coordinator.withRawChannel { it.readPacket(System.nanoTime() + DEADLINE_NANOS) }
        }
    }

    @Test
    fun rawChannel_cancelDuringRead_throwsDisconnectedOrStale() = runTest {
        coordinator.withRawChannel { channel ->
            val readStarting = CountDownLatch(1)
            val read = async(Dispatchers.IO) {
                readStarting.countDown()
                assertSuspendThrows<TrezorTransportException> { channel.readPacket() }
            }
            readStarting.await()
            Thread.sleep(READ_BLOCK_WAIT_MS)
            channel.cancel()
            // Disconnected if the reader was already in receive(), stale if cancel came first.
            val failure = read.await()
            assertTrue(failure is TrezorUsbDisconnectedException || failure is TrezorUsbStaleChannelException)
        }
    }

    private fun answerInitializeWithFeatures() {
        val request = receiveFromClient()
        val features = Features.newBuilder().setMajorVersion(2).setMinorVersion(8).setPatchVersion(1)
            .setInitialized(true).build()
        FramingCodec.encode(MessageType.MessageType_Features_VALUE, features.toByteArray()).forEach { packet ->
            emulator.send(DatagramPacket(packet, packet.size, request.socketAddress))
        }
    }

    private fun emulatorAddress() = InetSocketAddress(emulator.localAddress, emulator.localPort)

    private fun receiveFromClient(): DatagramPacket =
        DatagramPacket(ByteArray(BUFFER_SIZE), BUFFER_SIZE).also(emulator::receive)

    private companion object {
        const val SHORT_SIZE = 12
        const val BUFFER_SIZE = 128
        const val DEADLINE_NANOS = 50_000_000L
        const val NOTHING_SENT_WAIT_MS = 200
        const val READ_BLOCK_WAIT_MS = 300L
        const val FIRMWARE_VERSION = "2.8.1"
        const val SECOND_CLOSE_WAIT_MS = 2_000L
    }
}
