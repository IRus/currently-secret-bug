import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(20)
class StripedVertexProgressTest {
    // Stop one thread in the bank scan without changing the relation's result.
    private class Gate(a: Int, b: Int) {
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
            val right = async(Dispatchers.IO) { graph.tryLockingBy(2) }
            val both = gate.whilePaused {
                // Stops at left in the queue, so it cannot revoke the claim in the bank.
                async(start = UNDISPATCHED) { graph.awaitLockBy(3) }.also { assertFalse(it.isCompleted) }
            }
            assertNull(right.await())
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
        val stale = async(Dispatchers.IO) { graph.tryLockingBy(1) }
        val owner = gate.whilePaused { withTimeout(2_000) { graph.awaitLockBy(1) } }
        assertNull(stale.await())
        guard.release()
        assertTrue(graph.holdsOnly(owner))
        owner.release()
    }

    @Test
    fun losingClaimCannotCauseSpuriousRejection() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val left = assertNotNull(graph.tryLockingBy(1))
        val both = async(Dispatchers.IO) { graph.tryLockingBy(3) }
        val right = gate.whilePaused { assertNotNull(graph.tryLockingBy(2)) }
        assertNull(both.await())
        left.release()
        assertTrue(graph.holdsOnly(right))
        right.release()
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
