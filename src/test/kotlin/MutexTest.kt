@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

import kotlinx.coroutines.CoroutineStart.LAZY
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(30)
class MutexTest {
    private val mutex = MyMutex<Int> { a, b -> a and b != 0 }

    @Test
    fun retryChecksNewRequestsAndSkipsTheKnownSuffix() = runBlocking {
        for (newKey in listOf(2, 4)) {
            val scanning = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val visits = AtomicInteger()
            val racing = MyMutex<Int> { a, b ->
                if (a == 2 && b == 1 && visits.incrementAndGet() == 1) {
                    scanning.countDown()
                    check(proceed.await(5, TimeUnit.SECONDS))
                }
                a == b
            }
            val first = assertNotNull(racing.tryLockingBy(1))
            val contender = async(Dispatchers.Default) { racing.tryLockingBy(2) }
            val newcomer = try {
                assertTrue(scanning.await(5, TimeUnit.SECONDS))
                assertNotNull(racing.tryLockingBy(newKey))
            } finally {
                proceed.countDown()
            }
            val result = contender.await()
            if (newKey == 2) assertNull(result) else assertNotNull(result).release()
            assertEquals(if (newKey == 2) 2 else 1, visits.get())
            newcomer.release()
            first.release()
        }
    }

    @Test
    fun oneReleaseCanGrantTwoDisjointRequests() = runBlocking {
        val first = mutex.awaitLockBy(3)
        val left = async(start = UNDISPATCHED) { mutex.awaitLockBy(1) }
        val right = async(start = UNDISPATCHED) { mutex.awaitLockBy(2) }
        first.release()
        withTimeout(1_000) {
            left.join()
            right.join()
        }
        left.await().release()
        right.await().release()
    }

    @Test
    fun sameKeyWaitersRunInRegistrationOrder() = runBlocking {
        val first = mutex.awaitLockBy(1)
        val order = mutableListOf<Int>()
        val jobs = List(8) { id ->
            launch(start = UNDISPATCHED) { mutex.withLockFor(1) { order.add(id) } }
        }
        first.release()
        withTimeout(1_000) { jobs.joinAll() }
        assertEquals(jobs.indices.toList(), order)
    }

    @Test
    fun waitsForBothIndependentOwners() = runBlocking {
        val left = mutex.awaitLockBy(1)
        val right = assertNotNull(mutex.tryLockingBy(2))
        val both = async(start = UNDISPATCHED) { mutex.awaitLockBy(3) }
        assertFalse(both.isCompleted)
        right.release()
        yield()
        assertFalse(both.isCompleted)
        left.release()
        val lock = withTimeout(1_000) { both.await() }
        assertNull(mutex.tryLockingBy(1))
        assertNull(mutex.tryLockingBy(2))
        lock.release()
        assertNotNull(mutex.tryLockingBy(3)).release()
    }

    @Test
    fun cancellingMiddleWaiterUnblocksOnlyCompatibleRequests() = runBlocking {
        val left = mutex.awaitLockBy(1)
        val both = launch(start = UNDISPATCHED) { mutex.withLockFor(3) { error("cancelled") } }
        assertNull(mutex.tryLockingBy(2))
        val right = async(start = UNDISPATCHED) { mutex.awaitLockBy(2) }
        val nextLeft = async(start = UNDISPATCHED) { mutex.awaitLockBy(1) }
        both.cancelAndJoin()
        withTimeout(1_000) { right.await() }.release()
        assertFalse(nextLeft.isCompleted)
        left.release()
        withTimeout(1_000) { nextLeft.await() }.release()
    }

    @Test
    fun cancelAfterHandoffBeforeDispatch() = runBlocking {
        val first = mutex.awaitLockBy(1)
        val waiter = launch(start = UNDISPATCHED) { mutex.withLockFor(1) { error("cancelled") } }
        first.release()
        waiter.cancelAndJoin()
        assertTrue(waiter.isCancelled)
        assertNotNull(mutex.tryLockingBy(1)).release()
    }

    @Test
    fun repeatedReleaseCannotUnlockAnotherOwner() {
        val first = assertNotNull(mutex.tryLockingBy(1))
        first.release()
        val second = assertNotNull(mutex.tryLockingBy(1))
        first.release()
        assertNull(mutex.tryLockingBy(1))
        second.release()
    }

    @Test
    fun throwingActionReleasesLock() = runBlocking {
        assertFailsWith<IllegalStateException> { mutex.withLockFor(1) { error("action") } }
        assertNotNull(mutex.tryLockingBy(1)).release()
    }

    @Test
    fun failedPredicateCannotLeaveAPermanentOwner() {
        val failing = MyMutex<Int> { a, b ->
            if (a != b) error("predicate")
            true
        }
        val first = assertNotNull(failing.tryLockingBy(1))
        assertFailsWith<IllegalStateException> { failing.tryLockingBy(2) }
        first.release()
        assertNotNull(failing.tryLockingBy(2)).release()
    }

    @Test
    fun predicateFailureDuringAwaitUnlinksWaiter() = runBlocking {
        val failing = MyMutex<Int> { a, b ->
            if (a != b) error("predicate")
            true
        }
        val first = failing.awaitLockBy(1)
        assertFailsWith<IllegalStateException> { failing.awaitLockBy(2) }
        first.release()
        assertNotNull(failing.tryLockingBy(2)).release()
    }

    @Test
    fun predicateFailureDuringTransferReachesWaiter() = runBlocking {
        supervisorScope {
            val failing = MyMutex<Int> { a, b ->
                if (a or b == 7) error("predicate")
                a and b != 0
            }
            val first = failing.awaitLockBy(1)
            val second = failing.awaitLockBy(4)
            val waiter = async(start = UNDISPATCHED) { failing.awaitLockBy(6) }
            second.release()
            val failure = assertFailsWith<IllegalStateException> { withTimeout(1_000) { waiter.await() } }
            assertEquals("predicate", failure.message)
            first.release()
            assertNotNull(failing.tryLockingBy(6)).release()
        }
    }

    @Test
    fun cancellationDuringRegistrationLeavesNoDependent() = runBlocking {
        lateinit var waiter: Job
        val cancelling = MyMutex<Int> { _, _ ->
            waiter.cancel()
            true
        }
        val first = cancelling.awaitLockBy(1)
        waiter = launch(start = LAZY) { cancelling.awaitLockBy(2) }
        waiter.join()
        assertTrue(waiter.isCancelled)
        val owner = assertNotNull(cancelling.head.load().node.nodeOrNull())
        assertNull(owner.dependentHead.load().node.nodeOrNull())
        first.release()
    }

    @Test
    fun cancellationDuringTransferLeavesNoDependent() = runBlocking {
        lateinit var waiter: Job
        val cancelling = MyMutex<Int> { a, b ->
            if ((a == 5 && b == 1) || (a == 1 && b == 5)) waiter.cancel()
            a and b != 0
        }
        val first = cancelling.awaitLockBy(1)
        val second = cancelling.awaitLockBy(4)
        waiter = launch(start = UNDISPATCHED) { cancelling.awaitLockBy(5) }
        second.release()
        waiter.join()
        assertTrue(waiter.isCancelled)
        val owner = assertNotNull(cancelling.head.load().node.nodeOrNull())
        assertNull(owner.dependentHead.load().node.nodeOrNull())
        first.release()
    }

    @Test
    fun overlappingMasksAndCancellations() = runBlocking {
        val active = AtomicInteger()
        withTimeout(15_000) {
            repeat(100) {
                coroutineScope {
                    val jobs = List(12) { worker ->
                        launch(Dispatchers.Default) {
                            repeat(25) { step ->
                                val mask = 1 + (worker + step) % 7
                                mutex.withLockFor(mask) {
                                    val old = active.getAndUpdate { it or mask }
                                    check(old and mask == 0) { "Acquired $mask while $old held" }
                                    try {
                                        yield()
                                    } finally {
                                        active.getAndUpdate { it and mask.inv() }
                                    }
                                }
                            }
                        }
                    }
                    yield()
                    jobs.filterIndexed { index, _ -> index % 4 == 0 }.forEach { it.cancel() }
                    jobs.joinAll()
                }
                assertEquals(0, active.get())
                assertNotNull(mutex.tryLockingBy(7)).release()
            }
        }
    }
}
