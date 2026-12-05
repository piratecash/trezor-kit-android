package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorUsbAcquireTimeoutException
import cash.p.terminal.trezorkit.TrezorUsbDeviceNotFoundException
import cash.p.terminal.trezorkit.TrezorUsbPermissionDeniedException
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors

class TrezorUsbCoordinatorTest {
    private val backend = mockk<TrezorUsbBackend<String>>()
    private val transport = mockk<TrezorUsbTransport>()
    private val channel = mockk<TrezorRawUsbChannel>()

    @Before
    fun setUp() {
        every { backend.requiresPermissionGrant } returns true
        every { backend.findDevice() } returns DEVICE
        every { backend.hasPermission(DEVICE) } returns true
        coEvery { backend.requestPermission(DEVICE) } returns true
        every { backend.isAttached(DEVICE) } returns true
        every { backend.createTransport(DEVICE) } returns transport
        coEvery { transport.open() } just Runs
        every { transport.close() } just Runs
        every { transport.rawChannel() } returns channel
    }

    @Test
    fun withRawChannel_validDevice_opensAndClosesTransportOnce() = runTest {
        var received: TrezorRawUsbChannel? = null

        coordinator().withRawChannel { received = it }

        assertSame(channel, received)
        coVerify(exactly = 1) { transport.open() }
        verify(exactly = 1) { transport.close() }
    }

    @Test
    fun withRawChannel_anyCaller_findsDeviceOnCoordinatorDispatcher() = runTest {
        val executor = Executors.newSingleThreadExecutor { Thread(it, USB_THREAD) }
        var searchThread: String? = null
        every { backend.findDevice() } answers {
            searchThread = Thread.currentThread().name
            DEVICE
        }

        try {
            TrezorUsbCoordinator(backend, ACQUIRE_TIMEOUT_MS, executor.asCoroutineDispatcher()).withRawChannel {}
        } finally {
            executor.shutdown()
        }

        assertEquals(USB_THREAD, searchThread)
    }

    @Test
    fun withRawChannel_permissionMissing_requestsBeforeCreatingTransport() = runTest {
        every { backend.hasPermission(DEVICE) } returnsMany listOf(false, true)

        coordinator().withRawChannel {}

        coVerify(exactly = 1) { backend.requestPermission(DEVICE) }
        verify(exactly = 1) { backend.createTransport(DEVICE) }
    }

    @Test
    fun withRawChannel_permissionDenied_doesNotCreateTransport() = runTest {
        every { backend.hasPermission(DEVICE) } returns false
        coEvery { backend.requestPermission(DEVICE) } returns false

        assertSuspendThrows<TrezorUsbPermissionDeniedException> {
            coordinator().withRawChannel {}
        }

        verify(exactly = 0) { backend.createTransport(any()) }
    }

    @Test
    fun withRawChannel_noPermissionGrantRequired_skipsPermissionChecks() = runTest {
        every { backend.requiresPermissionGrant } returns false

        coordinator().withRawChannel {}

        verify(exactly = 0) { backend.hasPermission(any()) }
        coVerify(exactly = 0) { backend.requestPermission(any()) }
        verify(exactly = 1) { backend.createTransport(DEVICE) }
    }

    @Test
    fun withPermittedRawChannel_permissionGranted_runsBlockWithoutRequesting() = runTest {
        var blockRan = false

        coordinator().withPermittedRawChannel { blockRan = true }

        assertTrue(blockRan)
        coVerify(exactly = 0) { backend.requestPermission(any()) }
    }

    @Test
    fun withPermittedRawChannel_permissionMissing_throwsWithoutRequesting() = runTest {
        every { backend.hasPermission(DEVICE) } returns false

        assertSuspendThrows<TrezorUsbPermissionDeniedException> {
            coordinator().withPermittedRawChannel {}
        }

        coVerify(exactly = 0) { backend.requestPermission(any()) }
        verify(exactly = 0) { backend.createTransport(any()) }
    }

    @Test
    fun isUserOperationWaiting_promptingWaiter_trueUntilAcquired() = runTest {
        val coordinator = coordinator()
        val release = holdConnection(coordinator)
        var waitingInsideBlock = true
        val waiter = async { coordinator.withRawChannel { waitingInsideBlock = coordinator.isUserOperationWaiting } }
        yield()

        assertTrue(coordinator.isUserOperationWaiting)
        release.complete(Unit)
        waiter.await()

        assertFalse(waitingInsideBlock)
        assertFalse(coordinator.isUserOperationWaiting)
    }

    @Test
    fun isUserOperationWaiting_transportWaiter_true() = runTest {
        val coordinator = coordinator()
        val release = holdConnection(coordinator)
        val waiter = async { coordinator.withTransport {} }
        yield()

        assertTrue(coordinator.isUserOperationWaiting)
        release.complete(Unit)
        waiter.await()
    }

    @Test
    fun isUserOperationWaiting_permittedWaiter_false() = runTest {
        val coordinator = coordinator()
        val release = holdConnection(coordinator)
        val waiter = async { coordinator.withPermittedRawChannel {} }
        yield()

        assertFalse(coordinator.isUserOperationWaiting)
        release.complete(Unit)
        waiter.await()
    }

    @Test
    fun isUserOperationWaiting_waiterTimesOut_false() = runTest {
        val coordinator = coordinator(ACQUIRE_TIMEOUT_MS)
        val release = holdConnection(coordinator)

        assertSuspendThrows<TrezorUsbAcquireTimeoutException> {
            coordinator.withRawChannel {}
        }

        assertFalse(coordinator.isUserOperationWaiting)
        release.complete(Unit)
    }

    @Test
    fun isUserOperationWaiting_waiterCancelled_false() = runTest {
        val coordinator = coordinator()
        val release = holdConnection(coordinator)
        val waiter = async { coordinator.withRawChannel {} }
        yield()

        waiter.cancelAndJoin()

        assertFalse(coordinator.isUserOperationWaiting)
        release.complete(Unit)
    }

    @Test
    fun withRawChannel_slowPermission_doesNotConsumeAcquireTimeout() = runTest {
        every { backend.hasPermission(DEVICE) } returnsMany listOf(false, true)
        coEvery { backend.requestPermission(DEVICE) } coAnswers {
            delay(ACQUIRE_TIMEOUT_MS * 2)
            true
        }

        coordinator(ACQUIRE_TIMEOUT_MS).withRawChannel {}

        verify(exactly = 1) { backend.createTransport(DEVICE) }
    }

    @Test
    fun withRawChannel_outerTimeoutDuringPermission_preservesCancellation() = runTest {
        every { backend.hasPermission(DEVICE) } returns false
        coEvery { backend.requestPermission(DEVICE) } coAnswers {
            CompletableDeferred<Boolean>().await()
        }

        assertSuspendThrows<TimeoutCancellationException> {
            withTimeout(ACQUIRE_TIMEOUT_MS) {
                coordinator(ACQUIRE_TIMEOUT_MS * 10).withRawChannel {}
            }
        }
        coVerify(exactly = 1) { backend.requestPermission(DEVICE) }
    }

    @Test
    fun withRawChannel_noDevice_throwsTypedError() = runTest {
        every { backend.findDevice() } throws TrezorUsbDeviceNotFoundException()

        assertSuspendThrows<TrezorUsbDeviceNotFoundException> {
            coordinator().withRawChannel {}
        }
    }

    @Test
    fun withRawChannel_concurrentCalls_areSerialized() = runTest {
        val coordinator = coordinator()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async {
            coordinator.withRawChannel {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = async {
            coordinator.withRawChannel {
                secondEntered.complete(Unit)
            }
        }

        yield()
        assertFalse(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.await()
        second.await()

        assertTrue(secondEntered.isCompleted)
        verify(exactly = 2) { backend.createTransport(DEVICE) }
    }

    @Test
    fun withRawChannel_waiterExceedsAcquireTimeout_throwsTypedError() = runTest {
        val coordinator = coordinator(ACQUIRE_TIMEOUT_MS)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = async {
            coordinator.withRawChannel {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()

        assertSuspendThrows<TrezorUsbAcquireTimeoutException> {
            coordinator.withRawChannel {}
        }

        releaseFirst.complete(Unit)
        first.await()
    }

    @Test
    fun acquireMutex_cancelledAfterLockAcquired_releasesMutex() = runTest {
        val mutex = Mutex()
        val lockAcquired = CompletableDeferred<Unit>()
        val completeHandoff = CompletableDeferred<Unit>()
        val waiter = async {
            acquireTrezorUsbMutex(mutex, ACQUIRE_TIMEOUT_MS) {
                lockAcquired.complete(Unit)
                completeHandoff.await()
            }
        }

        lockAcquired.await()
        waiter.cancelAndJoin()

        assertTrue(waiter.isCancelled)
        withTimeout(ACQUIRE_TIMEOUT_MS) {
            mutex.lock()
            mutex.unlock()
        }
    }

    @Test
    fun withRawChannel_blockAndCloseFail_preservesBlockFailure() = runTest {
        val blockFailure = IllegalStateException("block")
        every { transport.close() } throws IllegalStateException("close")

        val actual = assertSuspendThrows<IllegalStateException> {
            coordinator().withRawChannel { throw blockFailure }
        }

        assertSame(blockFailure, actual)
        assertTrue(actual.suppressed.isNotEmpty())
    }

    /** Holds the connection with a non-prompting lease until the returned signal completes. */
    private suspend fun TestScope.holdConnection(coordinator: TrezorUsbCoordinator): CompletableDeferred<Unit> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        launch {
            coordinator.withPermittedRawChannel {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        return release
    }

    private fun coordinator(acquireTimeoutMs: Long = TrezorUsbCoordinator.DEFAULT_ACQUIRE_TIMEOUT_MS) =
        // Unconfined runs the device search inline, so virtual-time tests keep their timing.
        TrezorUsbCoordinator(backend, acquireTimeoutMs, Dispatchers.Unconfined)

    private companion object {
        const val DEVICE = "test-trezor"
        const val ACQUIRE_TIMEOUT_MS = 10L
        const val USB_THREAD = "trezor-usb-test"
    }
}
