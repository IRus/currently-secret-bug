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
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(20)
class LazyVertexProgressTest {
    // Pause just one comparison. Both threads still evaluate the same stable relation.
    private class Gate(a: Int, b: Int) {
        private val pause = AtomicBoolean(true)
        private val reached = CountDownLatch(1)
        private val proceed = CountDownLatch(1)
        val graph = LazyVertexGraphMutex<Int> { x, y ->
            if (x == a && y == b && pause.compareAndSet(true, false)) {
                reached.countDown()
                check(proceed.await(10, TimeUnit.SECONDS))
            }
            x and y != 0
        }

        fun waitForPause() = assertTrue(reached.await(5, TimeUnit.SECONDS))
        fun resume() = proceed.countDown()
    }

    @Test
    fun stalledTryMustRetryEvenAfterPageRollover() = runBlocking {
        for (size in listOf(1, 7, 8, 9)) {
            val gate = Gate(2, 1)
            val graph = gate.graph
            val owner = graph.awaitLockBy(1)
            val gaps = List(size - 1) { graph.awaitLockBy(0) }
            val stale = async(Dispatchers.IO) { graph.tryLockingBy(2) }
            val winner = try {
                gate.waitForPause()
                val lock = assertNotNull(graph.tryLockingBy(2))
                repeat(32) { assertNotNull(graph.tryLockingBy(0)).release() }
                lock
            } finally {
                gate.resume()
            }
            assertNull(stale.await())
            winner.release()
            gaps.forEach(Lock::release)
            assertTrue(graph.holdsOnly(owner))
            owner.release()
        }
    }

    @Test
    fun publicationBeforeSubscriptionCannotMissRelease() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val owner = graph.awaitLockBy(1)
        val both = async(Dispatchers.IO) { graph.awaitLockBy(3) }
        val right = try {
            gate.waitForPause()
            assertNull(graph.tryLockingBy(2))
            val child = async(start = UNDISPATCHED) { graph.awaitLockBy(2) }
            owner.release()
            assertNotNull(graph.tryLockingBy(4)).release()
            child
        } finally {
            gate.resume()
        }
        withTimeout(2_000) {
            val lock = both.await()
            assertFalse(right.isCompleted)
            lock.release()
            right.await().release()
        }
        assertNotNull(graph.tryLockingBy(7)).release()
    }

    @Test
    fun repeatedReleaseCanFinishATransferAcrossRetiredPages() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val left = graph.awaitLockBy(1)
        val gaps = List(48) { graph.awaitLockBy(0) }
        val right = graph.awaitLockBy(2)
        val both = async(start = UNDISPATCHED) { graph.awaitLockBy(3) }
        val stalled = async(Dispatchers.IO) { right.release() }
        val granted = try {
            gate.waitForPause()
            gaps.forEach(Lock::release)
            left.release()
            right.release()
            withTimeout(2_000) { both.await() }
        } finally {
            gate.resume()
        }
        stalled.await()
        assertTrue(graph.holdsOnly(granted))
        granted.release()
    }

    @Test
    fun cancellationDuringTransferCannotInstallAStaleSubscription() = runBlocking {
        val gate = Gate(3, 1)
        val graph = gate.graph
        val left = graph.awaitLockBy(1)
        val right = graph.awaitLockBy(2)
        val both = async(start = UNDISPATCHED) { graph.awaitLockBy(3) }
        val stalled = async(Dispatchers.IO) { right.release() }
        try {
            gate.waitForPause()
            both.cancelAndJoin()
            assertNotNull(graph.tryLockingBy(2)).release()
        } finally {
            gate.resume()
        }
        stalled.await()
        assertTrue(graph.holdsOnly(left))
        left.release()
    }

    @Test
    fun olderOwnerSurvivesCompactionAndRetiredPagesDropOut() = runBlocking {
        val graph = LazyVertexGraphMutex<Int> { x, y -> x and y != 0 }
        val first = graph.awaitLockBy(1)
        repeat(4096) { graph.awaitLockBy(0).release() }
        assertNull(graph.tryLockingBy(1))
        assertTrue(graph.holdsOnly(first))
        fun Any.read(name: String) =
            (javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as AtomicReference<*>).get()
        val newest = checkNotNull(graph.read("newest"))
        val oldest = checkNotNull(newest.read("older"))
        assertNull(oldest.read("older"))
        first.release()
    }

    @Test
    fun releasingOldestSkipsAllPreviouslyCheckedCompatibleRequests() = runBlocking {
        var checks = 0
        val relation = { a: Int, b: Int ->
            checks++
            a and b != 0
        }
        suspend fun trace(mutex: Mutex<Int>, expected: Int) {
            val first = mutex.awaitLockBy(1)
            val gaps = List(1022) { mutex.awaitLockBy(0) }
            val waiter = async(start = UNDISPATCHED) { mutex.awaitLockBy(1) }
            checks = 0
            first.release()
            assertEquals(expected, checks)
            withTimeout(1_000) { waiter.await() }.release()
            gaps.forEach(Lock::release)
        }
        trace(VertexGraphMutex(relation), 1022)
        trace(LazyVertexGraphMutex(relation), 0)
        trace(StripedVertexMutex(relation), 0)
        trace(MyMutex(relation), 0)
    }
}
