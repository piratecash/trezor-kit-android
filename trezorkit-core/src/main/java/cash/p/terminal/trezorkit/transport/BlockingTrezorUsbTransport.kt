package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorUsbOperationTimeoutException
import cash.p.terminal.trezorkit.TrezorUsbStaleChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.atomic.AtomicReference

/** One open period of a [BlockingTrezorUsbTransport]; its methods block the calling thread. */
interface TrezorBlockingConnection {
    /** Receives only packets of exactly [ITrezorTransport.PACKET_SIZE] bytes. */
    fun writePacket(packet: ByteArray)

    fun readPacket(deadlineNanos: Long): ByteArray

    /** Idempotent; a transfer running on this connection fails once it has started. */
    fun close()
}

/**
 * Base for transports whose I/O blocks a thread: the suspend API and the raw channel run the same
 * blocking calls, and every outbound packet is size-checked before it reaches the device.
 *
 * Each [open] creates its own [TrezorBlockingConnection]. A raw channel stays bound to the connection
 * it was taken from, so after [close] and a new [open] it can never reach the new connection.
 */
abstract class BlockingTrezorUsbTransport(
    private val dispatcher: CoroutineDispatcher,
) : TrezorUsbTransport {

    private val current = AtomicReference<TrezorBlockingConnection?>()

    /** Opens the device; on failure releases whatever it acquired. */
    protected abstract fun openConnection(): TrezorBlockingConnection

    /** What the raw channel's [TrezorRawUsbChannel.cancel] does to the connection it is bound to. */
    protected open fun cancel(connection: TrezorBlockingConnection) {
        release(connection)
    }

    final override suspend fun open() {
        check(current.get() == null) { "Transport is already open" }
        var installed: TrezorBlockingConnection? = null
        try {
            runInterruptible(dispatcher) {
                val connection = openConnection()
                if (!current.compareAndSet(null, connection)) {
                    connection.close()
                    error("Transport is already open")
                }
                installed = connection
            }
        } catch (cancellation: CancellationException) {
            // The blocking open may have succeeded before the caller was cancelled: undo only that open.
            installed?.let { releaseSuppressingInto(it, cancellation) }
            throw cancellation
        }
    }

    /** Returns once the current connection's own [TrezorBlockingConnection.close] has returned. */
    final override fun close() {
        current.get()?.let(::release)
    }

    final override suspend fun writePacket(packet: ByteArray) = runInterruptible(dispatcher) {
        writeCheckedPacket(requireCurrent(), packet)
    }

    final override suspend fun readPacket(): ByteArray = runInterruptible(dispatcher) {
        readCurrentPacket(requireCurrent(), Long.MAX_VALUE)
    }

    final override fun rawChannel(): TrezorRawUsbChannel {
        val connection = requireCurrent()
        return object : TrezorRawUsbChannel {
            override fun writePacket(packet: ByteArray) {
                writeCheckedPacket(connection, packet)
            }

            override fun readPacket(): ByteArray = readCurrentPacket(connection, Long.MAX_VALUE)

            override fun readPacket(deadlineNanos: Long): ByteArray =
                readCurrentPacket(connection, deadlineNanos)

            override fun cancel() {
                this@BlockingTrezorUsbTransport.cancel(connection)
            }
        }
    }

    /** Closes [connection] while it is still referenced, so a concurrent [close] also waits on its close. */
    protected fun release(connection: TrezorBlockingConnection) {
        try {
            connection.close()
        } finally {
            current.compareAndSet(connection, null)
        }
    }

    /** Timeout for the next blocking poll, so a read notices interruption and its deadline in time. */
    protected fun pollTimeoutMs(deadlineNanos: Long): Int {
        if (deadlineNanos == Long.MAX_VALUE) return POLL_TIMEOUT_MS
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0) throw TrezorUsbOperationTimeoutException()
        val remainingMillis =
            (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND
        return remainingMillis.coerceAtMost(POLL_TIMEOUT_MS.toLong()).toInt()
    }

    private fun writeCheckedPacket(connection: TrezorBlockingConnection, packet: ByteArray) {
        require(packet.size == ITrezorTransport.PACKET_SIZE) {
            "Packet must be exactly ${ITrezorTransport.PACKET_SIZE} bytes, got ${packet.size}"
        }
        requireCurrent(connection)
        connection.writePacket(packet)
    }

    private fun readCurrentPacket(connection: TrezorBlockingConnection, deadlineNanos: Long): ByteArray {
        requireCurrent(connection)
        return connection.readPacket(deadlineNanos)
    }

    private fun requireCurrent(): TrezorBlockingConnection =
        current.get() ?: throw TrezorUsbStaleChannelException()

    private fun requireCurrent(connection: TrezorBlockingConnection) {
        if (current.get() !== connection) throw TrezorUsbStaleChannelException()
    }

    private fun releaseSuppressingInto(connection: TrezorBlockingConnection, primary: Throwable) {
        try {
            release(connection)
        } catch (cleanupFailure: Exception) {
            primary.addSuppressed(cleanupFailure)
        }
    }

    private companion object {
        const val POLL_TIMEOUT_MS = 1_000
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
