import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(20)
class VertexGraphProgressTest {
    // Stop one comparison without changing the relation's result.
    private class Gate(val a: Int, val b: Int, val stopAt: Int) {
        private val count = AtomicInteger()
        private val reached = CountDownLatch(1)
        private val proceed = CountDownLatch(1)
        val graph = VertexGraphMutex<Int> { x, y ->
            if (x == a && y == b && count.incrementAndGet() == stopAt) {
                reached.countDown()
                check(proceed.await(10, TimeUnit.SECONDS))
            }
            x and y != 0
        }

        fun waitForPause() = assertTrue(reached.await(5, TimeUnit.SECONDS))
        fun resume() = proceed.countDown()
    }

    @Test
    fun stalledTryCannotCommitAfterAnotherThreadOrdersIt() = runBlocking {
        // The second comparison happens after publication. A newcomer converts the
        // stalled reservation to an ordered request and can win before it resumes.
        for (owners in listOf(1, 8)) {
            val gate = Gate(2, 1, 2)
            val graph = gate.graph
            val first = graph.awaitLockBy(1)
            // Eight owners force concurrent insertion into a second page.
            val more = List(owners - 1) { graph.awaitLockBy(4 shl it) }
            val stalled = async(Dispatchers.IO) { graph.tryLockingBy(2) }
            val winner = try {
                gate.waitForPause()
                assertNotNull(graph.tryLockingBy(2))
            } finally {
                gate.resume()
            }
            assertNull(stalled.await())
            winner.release()
            more.forEach { it.release() }
            assertTrue(graph.holdsOnly(first))
            first.release()
        }
    }

    @Test
    fun failedEarlierTryCannotCauseASpuriousRejection() = runBlocking {
        val gate = Gate(3, 1, 2)
        val graph = gate.graph
        val gap = graph.awaitLockBy(4)
        val left = graph.awaitLockBy(1)
        gap.release()
        // The hole lets 3 publish before seeing 1. Pause during its ordered retry.
        val both = async(Dispatchers.IO) { graph.tryLockingBy(3) }
        val right = try {
            gate.waitForPause()
            assertNotNull(graph.tryLockingBy(2))
        } finally {
            gate.resume()
        }
        assertNull(both.await())
        right.release()
        assertTrue(graph.holdsOnly(left))
        left.release()
    }

    @Test
    fun stalledWaiterIsOrderedBeforeConflictingTry() = runBlocking {
        val gate = Gate(3, 1, 1)
        val graph = gate.graph
        val first = graph.awaitLockBy(1)
        val waiter = async(Dispatchers.IO) { graph.awaitLockBy(3) }
        try {
            gate.waitForPause()
            assertNull(graph.tryLockingBy(2))
            first.release()
            assertNotNull(graph.tryLockingBy(4)).release()
        } finally {
            gate.resume()
        }
        withTimeout(2_000) { waiter.await() }.release()
        assertNotNull(graph.tryLockingBy(3)).release()
    }

    @Test
    fun repeatedReleaseCanFinishAStalledHandoff() = runBlocking {
        val gate = Gate(1, 2, 2)
        val graph = gate.graph
        val first = graph.awaitLockBy(1)
        val second = graph.awaitLockBy(2)
        val waiter = async(start = UNDISPATCHED) { graph.awaitLockBy(1) }
        val releasing = async(Dispatchers.IO) { first.release() }
        val granted = try {
            gate.waitForPause()
            first.release()
            withTimeout(2_000) { waiter.await() }
        } finally {
            gate.resume()
        }
        releasing.await()
        assertNull(graph.tryLockingBy(1))
        granted.release()
        assertTrue(graph.holdsOnly(second))
        second.release()
    }

    @Test
    fun predecessorReleasedBeforeTheNewEdgeIsVisibleCannotLoseAWakeup() = runBlocking {
        val gate = Gate(3, 4, 2)
        val graph = gate.graph
        val first = graph.awaitLockBy(1)
        val second = graph.awaitLockBy(2)
        val guard = graph.awaitLockBy(4)
        val waiter = async(start = UNDISPATCHED) { graph.awaitLockBy(3) }
        val releasing = async(Dispatchers.IO) { first.release() }
        try {
            // The scan has selected second, but has not yet published that edge.
            gate.waitForPause()
            second.release()
        } finally {
            gate.resume()
        }
        releasing.await()
        withTimeout(2_000) { waiter.await() }.release()
        assertTrue(graph.holdsOnly(guard))
        guard.release()
    }

    @Test
    fun cancellationDuringEdgeReplacementCannotResurrectTheWaiter() = runBlocking {
        val gate = Gate(3, 2, 2)
        val graph = gate.graph
        val first = graph.awaitLockBy(1)
        val second = graph.awaitLockBy(2)
        val waiter = async(start = UNDISPATCHED) { graph.awaitLockBy(3) }
        val releasing = async(Dispatchers.IO) { first.release() }
        val replacement = try {
            gate.waitForPause()
            waiter.cancelAndJoin()
            second.release()
            assertNotNull(graph.tryLockingBy(3))
        } finally {
            gate.resume()
        }
        releasing.await()
        assertTrue(graph.holdsOnly(replacement))
        replacement.release()
    }
}
