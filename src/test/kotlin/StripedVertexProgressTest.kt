import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

abstract class StripedRaceFixture {
    protected val stripe get() = Thread.currentThread().id and 7L

    // Choose a real JVM thread so the order of tentative slots is reproducible.
    protected fun <T> onStripe(slot: Long = (stripe + 4) and 7L, action: () -> T): FutureTask<T> {
        val task = FutureTask(action)
        generateSequence { Thread(task) }.take(64).first { it.id and 7L == slot }.start()
        return task
    }

    // Stop one thread in the bank scan without changing the relation's result.
    protected class Gate(a: Int, b: Int) {
        private val pause = AtomicBoolean(true)
        private val reached = CountDownLatch(1)
        private val proceed = CountDownLatch(1)
        val graph = StripedVertexMutex<Int> { x, y ->
            if (x == a && y == b && pause.compareAndSet(true, false)) {
                reached.countDown()
                check(proceed.await(10, TimeUnit.SECONDS))
            }
            x and y != 0
        }

        suspend fun <T> whilePaused(action: suspend () -> T): T = try {
            assertTrue(reached.await(5, TimeUnit.SECONDS))
            action()
        } finally {
            proceed.countDown()
        }
    }
}

@Timeout(20)
class StripedVertexProgressTest : StripedRaceFixture() {
    @Test
    fun compatibleClaimsScanTheQueueOnlyOnce() = runBlocking {
        suspend fun visitsPerOwner(create: ((Int, Int) -> Boolean) -> Mutex<Int>): List<Int> {
            val arrivals = CountDownLatch(8)
            val visits = AtomicIntegerArray(32)
            val graph = create { x, y ->
                if (x >= 32 && y < 32) visits.incrementAndGet(y)
                if (x >= 32 && y == 0) {
                    arrivals.countDown()
                    check(arrivals.await(5, TimeUnit.SECONDS))
                }
                x == y
            }
            val owners = List(32) { graph.awaitLockBy(it) }
            val attempts = List(8) { async(Dispatchers.IO) { graph.tryLockingBy(32 + it) } }
            val locks = attempts.map { assertNotNull(it.await()) }
            locks.forEach(Lock::release)
            owners.forEach(Lock::release)
            return List(32) { visits.get(it) }
        }
        // All eight scans reach key zero before the first publication. With one queue
        // position, at least the seven losers must revisit the whole prefix.
        assertTrue(visitsPerOwner(::LazyVertexGraphMutex).all { it >= 15 })
        assertEquals(List(32) { 8 }, visitsPerOwner(::StripedVertexMutex))
        // MyMutex also skips the checked suffix while its boundary stays live.
        assertEquals(List(32) { 8 }, visitsPerOwner(::MyMutex))
    }

    @Test
    fun changedQueueEndPreventsBargingEvenAcrossPageRollover() = runBlocking {
        for (size in listOf(1, 7, 8, 9)) {
            val gate = Gate(2, 4)
            val graph = gate.graph
            val left = graph.awaitLockBy(1)
            val gaps = List(size - 1) { graph.awaitLockBy(0) }
            val guard = assertNotNull(graph.tryLockingBy(4))
            val right = onStripe { graph.tryLockingBy(2) }
            val both = gate.whilePaused {
                // Stops at left in the queue, so it cannot revoke the claim in the bank.
                async(start = UNDISPATCHED) { graph.awaitLockBy(3) }.also { assertFalse(it.isCompleted) }
            }
            assertNull(right.get(5, TimeUnit.SECONDS))
            both.cancelAndJoin()
            assertNotNull(graph.tryLockingBy(2)).release()
            guard.release()
            gaps.forEach(Lock::release)
            assertTrue(graph.holdsOnly(left))
            left.release()
        }
    }

    @Test
    fun waiterCanRevokeAStalledClaim() = runBlocking {
        val gate = Gate(1, 4)
        val graph = gate.graph
        val guard = assertNotNull(graph.tryLockingBy(4))
        val stale = onStripe { graph.tryLockingBy(1) }
        val owner = gate.whilePaused {
            assertFalse(graph.holdsOnly(guard))
            withTimeout(2_000) { graph.awaitLockBy(1) }
        }
        assertNull(stale.get(5, TimeUnit.SECONDS))
        guard.release()
        assertTrue(graph.holdsOnly(owner))
        owner.release()
    }

    @Test
    fun losingClaimCannotCauseSpuriousRejection() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val left = assertNotNull(onStripe(1) { graph.tryLockingBy(1) }.get(5, TimeUnit.SECONDS))
        val both = onStripe(0) { graph.tryLockingBy(3) }
        val right = gate.whilePaused {
            assertFalse(graph.holdsOnly(left))
            // Right checked left, then published in slot 2. Helping slot 0 must check left again.
            assertNotNull(onStripe(1) { graph.tryLockingBy(2) }.get(5, TimeUnit.SECONDS))
        }
        assertNull(both.get(5, TimeUnit.SECONDS))
        left.release()
        assertTrue(graph.holdsOnly(right))
        right.release()
    }

    @Test
    fun localConflictDoesNotPublishEvenOnFirstAttempt() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val owner = assertNotNull(graph.tryLockingBy(1))
        val rejected = onStripe(stripe) { graph.tryLockingBy(3) }
        gate.whilePaused { assertTrue(graph.holdsOnly(owner)) }
        assertNull(rejected.get(5, TimeUnit.SECONDS))
        owner.release()
    }

    @Test
    fun releasingDuringFirstProbeCannotLeaveAStaleBlocker() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val owner = assertNotNull(graph.tryLockingBy(1))
        val survivor = assertNotNull(graph.tryLockingBy(4))
        val rejected = onStripe(stripe) { graph.tryLockingBy(3) }
        gate.whilePaused { owner.release() }
        assertNull(rejected.get(5, TimeUnit.SECONDS))
        assertTrue(graph.holdsOnly(survivor))
        assertNotNull(graph.tryLockingBy(3)).release()
        survivor.release()
    }

    @Test
    fun compatibleTrafficReturnsToOneCheckPerOwner() {
        val visits = IntArray(32)
        val graph = StripedVertexMutex<Int> { a, b ->
            if (a == 32) visits[b]++
            a == b
        }
        val owners = List(32) { assertNotNull(graph.tryLockingBy(it)) }
        fun compatibleAttempt() {
            visits.fill(0)
            assertNotNull(graph.tryLockingBy(32)).release()
        }
        assertNull(graph.tryLockingBy(0))
        compatibleAttempt()
        assertEquals(List(32) { 1 }, visits.toList())
        assertNull(graph.tryLockingBy(1))
        compatibleAttempt()
        assertTrue(visits.sum() > owners.size)
        repeat(2) { compatibleAttempt() }
        assertEquals(List(32) { 1 }, visits.toList())
        owners.dropLast(1).forEach(Lock::release)
        assertTrue(graph.holdsOnly(owners.last()))
        owners.last().release()
    }

    @Test
    fun repeatedRejectionDoesNotPublishAClaim() = runBlocking {
        for (prefix in listOf(0, 24)) {
            val gate = Gate(3, 1)
            val graph = gate.graph
            val earlier = List(prefix) { assertNotNull(graph.tryLockingBy(0)) }
            val owner = assertNotNull(graph.tryLockingBy(1))
            earlier.forEach(Lock::release)
            assertNull(onStripe { graph.tryLockingBy(1) }.get(5, TimeUnit.SECONDS))
            val rejected = onStripe { graph.tryLockingBy(3) }
            gate.whilePaused { assertTrue(graph.holdsOnly(owner)) }
            assertNull(rejected.get(5, TimeUnit.SECONDS))
            owner.release()
        }
    }

    @Test
    fun rotatingConflictsCanRejectBeforeTheFirstFreeSlot() = runBlocking {
        val gate = Gate(4, 4)
        val graph = gate.graph
        val first = assertNotNull(graph.tryLockingBy(1))
        val second = assertNotNull(graph.tryLockingBy(2))
        val third = assertNotNull(graph.tryLockingBy(4))
        assertNull(graph.tryLockingBy(1))
        assertNull(graph.tryLockingBy(2))
        val rejected = onStripe(stripe) { graph.tryLockingBy(4) }
        gate.whilePaused {
            first.release()
            second.release()
            assertTrue(graph.holdsOnly(third))
        }
        assertNull(rejected.get(5, TimeUnit.SECONDS))
        third.release()
    }

    @Test
    fun replacingADisplacedBlockerDoesNotForceAnotherClaim() = runBlocking {
        val gate = Gate(6, 2)
        val graph = gate.graph
        val first = assertNotNull(graph.tryLockingBy(1))
        val previous = assertNotNull(graph.tryLockingBy(2))
        assertNull(graph.tryLockingBy(2))
        previous.release()
        val replacement = assertNotNull(graph.tryLockingBy(2))
        val rejected = onStripe(stripe) { graph.tryLockingBy(6) }
        gate.whilePaused {
            first.release()
            assertTrue(graph.holdsOnly(replacement))
        }
        assertNull(rejected.get(5, TimeUnit.SECONDS))
        replacement.release()
    }

    @Test
    fun tentativeClaimInPreviouslyBlockingSlotCannotReject() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val previous = assertNotNull(graph.tryLockingBy(2))
        val left = assertNotNull(graph.tryLockingBy(1))
        assertNull(onStripe { graph.tryLockingBy(2) }.get(5, TimeUnit.SECONDS))
        previous.release()
        val both = onStripe(stripe) { graph.tryLockingBy(3) }
        val right = gate.whilePaused {
            assertFalse(graph.holdsOnly(left))
            assertNotNull(graph.tryLockingBy(2))
        }
        assertNull(both.get(5, TimeUnit.SECONDS))
        left.release()
        assertTrue(graph.holdsOnly(right))
        right.release()
    }

    @Test
    fun compatibleProbeCannotGrantAcrossSlotReuse() = runBlocking {
        val gate = Gate(2, 1)
        val graph = gate.graph
        val first = assertNotNull(graph.tryLockingBy(1))
        assertNull(onStripe { graph.tryLockingBy(1) }.get(5, TimeUnit.SECONDS))
        val right = onStripe { graph.tryLockingBy(2) }
        val replacement = gate.whilePaused {
            assertTrue(graph.holdsOnly(first))
            first.release()
            assertNotNull(graph.tryLockingBy(2))
        }
        assertNull(right.get(5, TimeUnit.SECONDS))
        first.release()
        assertTrue(graph.holdsOnly(replacement))
        assertNotNull(graph.tryLockingBy(1)).release()
        replacement.release()
        assertNotNull(graph.tryLockingBy(2)).release()
    }

    @Test
    fun waiterSkipsReusedSlotsAcrossBanks() = runBlocking {
        val visits = mutableListOf<Int>()
        val graph = StripedVertexMutex<Int> { x, y ->
            if (x == -1) visits.add(y)
            x and y != 0
        }
        val owners = List(24) { 1 shl it }.associateWith { assertNotNull(graph.tryLockingBy(it)) }
        val waiter = async(start = UNDISPATCHED) { graph.awaitLockBy(-1) }
        val replacements = mutableListOf<Lock>()
        for (i in 0 until owners.size) {
            assertFalse(waiter.isCompleted)
            assertEquals(i + 1, visits.size)
            val old = owners.getValue(visits.last())
            old.release()
            replacements += assertNotNull(graph.tryLockingBy(0))
            old.release()
        }
        val owner = withTimeout(2_000) { waiter.await() }
        assertEquals(owners.keys, visits.toSet())
        assertEquals(owners.size, visits.size)
        replacements.forEach(Lock::release)
        assertTrue(graph.holdsOnly(owner))
        owner.release()
    }
}
