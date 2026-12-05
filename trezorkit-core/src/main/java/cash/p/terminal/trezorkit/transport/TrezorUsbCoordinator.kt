package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorUsbAcquireTimeoutException
import cash.p.terminal.trezorkit.TrezorUsbDisconnectedException
import cash.p.terminal.trezorkit.TrezorUsbPermissionDeniedException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serializes access to the one Trezor USB connection shared by protobuf and native clients.
 */
class TrezorUsbCoordinator internal constructor(
    private val backend: TrezorUsbBackend<*>,
    private val acquireTimeoutMs: Long,
    private val dispatcher: CoroutineDispatcher,
) {
    constructor(backend: TrezorUsbBackend<*>, acquireTimeoutMs: Long = DEFAULT_ACQUIRE_TIMEOUT_MS) :
        this(backend, acquireTimeoutMs, Dispatchers.IO)

    init {
        require(acquireTimeoutMs > 0) { "Acquire timeout must be positive" }
    }

    private val mutex = Mutex()
    private val userOperationWaiters = AtomicInteger(0)

    /** True while a prompting acquisition ([withTransport], [withRawChannel]) waits for the connection. */
    val isUserOperationWaiting: Boolean
        get() = userOperationWaiters.get() > 0

    suspend fun <T> withTransport(block: suspend (ITrezorTransport) -> T): T =
        withUsbTransport(prompting = true, block)

    suspend fun <T> withRawChannel(block: suspend (TrezorRawUsbChannel) -> T): T =
        withRawUsbChannel(prompting = true, block)

    /** Like [withRawChannel], but never asks for USB permission: throws [TrezorUsbPermissionDeniedException] instead. */
    suspend fun <T> withPermittedRawChannel(block: suspend (TrezorRawUsbChannel) -> T): T =
        withRawUsbChannel(prompting = false, block)

    private suspend fun <T> withRawUsbChannel(
        prompting: Boolean,
        block: suspend (TrezorRawUsbChannel) -> T,
    ): T =
        withUsbTransport(prompting) { transport ->
            transport.open()
            block(transport.rawChannel())
        }

    private suspend fun <T> withUsbTransport(
        prompting: Boolean,
        block: suspend (TrezorUsbTransport) -> T,
    ): T {
        acquireMutex(prompting)
        try {
            val transport = backend.createPermittedTransport(prompting)
            return useTransport(transport) {
                block(transport)
            }
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun <T> useTransport(
        transport: TrezorUsbTransport,
        block: suspend () -> T,
    ): T {
        var primaryFailure: Throwable? = null
        try {
            return block()
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            try {
                transport.close()
            } catch (cleanupFailure: Throwable) {
                primaryFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
            }
        }
    }

    private suspend fun acquireMutex(prompting: Boolean) {
        if (prompting) userOperationWaiters.incrementAndGet()
        try {
            acquireTrezorUsbMutex(mutex, acquireTimeoutMs)
        } finally {
            if (prompting) userOperationWaiters.decrementAndGet()
        }
    }

    private suspend fun <D : Any> TrezorUsbBackend<D>.createPermittedTransport(
        prompting: Boolean,
    ): TrezorUsbTransport {
        // Enumeration is native I/O on some backends; callers may be on the UI thread.
        val device = withContext(dispatcher) { findDevice() }
        if (requiresPermissionGrant) ensurePermission(device, prompting)
        return createTransport(device)
    }

    private suspend fun <D : Any> TrezorUsbBackend<D>.ensurePermission(device: D, prompting: Boolean) {
        if (hasPermission(device)) return
        if (!prompting) throw TrezorUsbPermissionDeniedException()
        val granted = requestPermission(device)
        if (!isAttached(device)) throw TrezorUsbDisconnectedException()
        if (!granted || !hasPermission(device)) {
            throw TrezorUsbPermissionDeniedException()
        }
    }

    companion object {
        const val DEFAULT_ACQUIRE_TIMEOUT_MS = 60_000L
    }
}

internal suspend fun acquireTrezorUsbMutex(
    mutex: Mutex,
    acquireTimeoutMs: Long,
    afterLockAcquired: suspend () -> Unit = {},
) {
    var lockAcquired = false
    var handoffComplete = false
    try {
        withTimeoutOrNull(acquireTimeoutMs) {
            mutex.lock()
            lockAcquired = true
            afterLockAcquired()
        } ?: throw TrezorUsbAcquireTimeoutException()
        handoffComplete = true
    } finally {
        if (lockAcquired && !handoffComplete) {
            mutex.unlock()
        }
    }
}
