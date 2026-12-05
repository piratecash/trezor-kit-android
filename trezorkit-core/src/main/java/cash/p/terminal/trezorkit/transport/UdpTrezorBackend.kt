package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorTransportException
import cash.p.terminal.trezorkit.TrezorUsbDisconnectedException
import cash.p.terminal.trezorkit.TrezorUsbShortPacketException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** The trezor-user-env emulator on 127.0.0.1:[port]; it has no permission model and is always attached. */
class UdpTrezorBackend(
    port: Int,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TrezorUsbBackend<InetSocketAddress> {
    private val address = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)

    override fun findDevice(): InetSocketAddress = address

    override fun createTransport(device: InetSocketAddress): TrezorUsbTransport =
        UdpTrezorTransport(device, dispatcher)

    override fun isAttached(device: InetSocketAddress): Boolean = true
}

/** One 64-byte datagram per packet, as the Trezor emulator speaks it. */
internal open class UdpTrezorTransport(
    private val address: InetSocketAddress,
    dispatcher: CoroutineDispatcher,
) : BlockingTrezorUsbTransport(dispatcher) {

    /** Seam for tests that need to hold a socket operation. */
    protected open fun newSocket(): DatagramSocket = DatagramSocket()

    override fun openConnection(): TrezorBlockingConnection {
        val socket = newSocket()
        try {
            socket.connect(address)
        } catch (error: Throwable) {
            socket.close()
            throw error
        }
        return UdpConnection(socket)
    }

    private inner class UdpConnection(private val socket: DatagramSocket) : TrezorBlockingConnection {

        override fun writePacket(packet: ByteArray) {
            try {
                socket.send(DatagramPacket(packet, packet.size))
            } catch (error: IOException) {
                throw transferFailure(error)
            }
        }

        override fun readPacket(deadlineNanos: Long): ByteArray {
            // One spare byte, so an oversized datagram is not silently truncated to a valid size.
            val datagram = DatagramPacket(ByteArray(ITrezorTransport.PACKET_SIZE + 1), ITrezorTransport.PACKET_SIZE + 1)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                try {
                    socket.soTimeout = pollTimeoutMs(deadlineNanos)
                    socket.receive(datagram)
                } catch (timeout: SocketTimeoutException) {
                    continue
                } catch (error: IOException) {
                    throw transferFailure(error)
                }
                if (datagram.length != ITrezorTransport.PACKET_SIZE) {
                    throw TrezorUsbShortPacketException("read", datagram.length)
                }
                return datagram.data.copyOf(ITrezorTransport.PACKET_SIZE)
            }
        }

        // DatagramSocket.close() is idempotent and serialised by the JDK.
        override fun close() {
            socket.close()
        }

        private fun transferFailure(error: IOException): Exception =
            if (socket.isClosed) {
                TrezorUsbDisconnectedException()
            } else {
                TrezorTransportException("Trezor UDP transfer failed", error)
            }
    }
}
