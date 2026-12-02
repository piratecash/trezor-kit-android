package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorUsbStaleChannelException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockingTrezorUsbTransportTest {

    @Test
    fun open_callerCancelledAfterOpenSucceeded_closesOwnConnectionAndAllowsReopen() = runTest {
        lateinit var caller: Job
        var cancelOnOpen = true
        val transport = FakeTransport(onOpen = { if (cancelOnOpen) caller.cancel() })

        caller = launch { transport.open() }
        caller.join()
        cancelOnOpen = false
        transport.open()

        assertTrue(caller.isCancelled)
        assertTrue(transport.connections[0].closed)
        assertFalse(transport.connections[1].closed)
    }

    @Test
    fun open_alreadyOpen_rejectedWithoutTouchingExistingConnection() = runTest {
        val transport = FakeTransport()
        transport.open()
        val channel = transport.rawChannel()

        assertSuspendThrows<IllegalStateException> { transport.open() }

        channel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
        assertEquals(1, transport.connections.size)
        assertFalse(transport.connections[0].closed)
        assertEquals(1, transport.connections[0].written)
    }

    @Test
    fun rawChannel_afterCloseAndReopen_isStaleAndNewConnectionReceivesNothing() = runTest {
        val transport = FakeTransport()
        transport.open()
        val oldChannel = transport.rawChannel()
        transport.close()
        transport.open()

        assertSuspendThrows<TrezorUsbStaleChannelException> {
            oldChannel.writePacket(ByteArray(ITrezorTransport.PACKET_SIZE))
        }
        oldChannel.cancel()

        assertFalse(transport.connections[1].closed)
        assertEquals(0, transport.connections[1].written)
    }

    private class FakeConnection : TrezorBlockingConnection {
        var written = 0
            private set
        var closed = false
            private set

        override fun writePacket(packet: ByteArray) {
            written++
        }

        override fun readPacket(deadlineNanos: Long) = ByteArray(ITrezorTransport.PACKET_SIZE)

        override fun close() {
            closed = true
        }
    }

    private class FakeTransport(
        private val onOpen: () -> Unit = {},
    ) : BlockingTrezorUsbTransport(Dispatchers.IO) {
        val connections = mutableListOf<FakeConnection>()

        override fun openConnection(): TrezorBlockingConnection =
            FakeConnection().also {
                connections += it
                onOpen()
            }
    }
}
