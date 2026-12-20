import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

abstract class GraphMutexContractTest : MutexContractTest() {
    @Test
    fun queuedRequestsMatchTheOrderedConflictGraph() = runBlocking {
        // Unconfined dispatch makes grants observable immediately after each mutation.
        val random = Random(42)
        val requests = mutableListOf<Pair<Int, Deferred<Lock>>>()
        repeat(2_000) { step ->
            if (requests.isEmpty() || (requests.size < 40 && random.nextInt(10) < 6)) {
                val mask = random.nextInt(16)
                val ticket = async(Dispatchers.Unconfined, start = UNDISPATCHED) { mutex.awaitLockBy(mask) }
                requests += mask to ticket
            } else {
                val (_, ticket) = requests.removeAt(random.nextInt(requests.size))
                if (ticket.isCompleted) ticket.await().release() else ticket.cancelAndJoin()
            }
            var older = 0
            for ((mask, ticket) in requests) {
                assertEquals(older and mask == 0, ticket.isCompleted, "step=$step mask=$mask prior=$older")
                older = older or mask
            }
        }
        withTimeout(3_000) { requests.forEach { (_, ticket) -> ticket.await().release() } }
        assertNotNull(mutex.tryLockingBy(15)).release()
    }

    @Test
    fun selfCompatibleRequestsAndNullKeys() = runBlocking {
        val rw = create<String?> { a, b -> a != null || b != null }
        val reader = rw.awaitLockBy(null)
        val other = assertNotNull(rw.tryLockingBy(null))
        val writer = async(start = UNDISPATCHED) { rw.awaitLockBy("write") }
        assertNull(rw.tryLockingBy(null))
        reader.release()
        assertFalse(writer.isCompleted)
        other.release()
        withTimeout(1_000) { writer.await() }.release()
    }

    @Test
    fun cancellationAndFanOutCrossWordBoundaries() = runBlocking {
        val graph = create<Int> { a, b -> a == b || a == -1 || b == -1 }
        val owners = List(130) { graph.awaitLockBy(it) }
        val all = async(start = UNDISPATCHED) { graph.awaitLockBy(-1) }
        val waiting = List(130) { key ->
            async(start = UNDISPATCHED) { graph.awaitLockBy(key) }
        }
        // Each waiter depends on its original owner as well as the earlier wildcard.
        for (i in owners.indices step 2) owners[i].release()
        assertFalse(all.isCompleted)
        all.cancelAndJoin()
        withTimeout(3_000) {
            for (i in owners.indices step 2) waiting[i].await().release()
            for (i in 1 until owners.size step 2) {
                assertFalse(waiting[i].isCompleted)
                owners[i].release()
                waiting[i].await().release()
            }
        }
        assertNotNull(graph.tryLockingBy(-1)).release()
    }

    @Test
    fun oldReleaseCannotClearAnEdgeToANewOccupant() = runBlocking {
        val first = mutex.awaitLockBy(1)
        val second = mutex.awaitLockBy(2)
        // Compatible neighbours force both waiters to record non-adjacent dependencies.
        val gap = mutex.awaitLockBy(8)
        val both = async(Dispatchers.Unconfined, start = UNDISPATCHED) { mutex.awaitLockBy(3) }
        first.release()
        assertFalse(both.isCompleted)
        val replacement = assertNotNull(mutex.tryLockingBy(4))
        val otherGap = mutex.awaitLockBy(16)
        val last = async(Dispatchers.Unconfined, start = UNDISPATCHED) { mutex.awaitLockBy(4) }
        first.release()
        second.release()
        withTimeout(1_000) { both.await() }.release()
        assertFalse(last.isCompleted)
        assertNull(mutex.tryLockingBy(4))
        replacement.release()
        withTimeout(1_000) { last.await() }.release()
        gap.release()
        otherGap.release()
    }

    @Test
    fun firstResumedWaiterCanCancelAnotherReadyWaiter() = runBlocking {
        val owner = mutex.awaitLockBy(3)
        val jobs = mutableListOf<Job>()
        var entered = 0
        repeat(2) { index ->
            jobs += launch(Dispatchers.Unconfined, start = UNDISPATCHED) {
                mutex.withLockFor(1 shl index) {
                    entered++
                    jobs[1 - index].cancel()
                }
            }
        }
        val next = async(start = UNDISPATCHED) { mutex.awaitLockBy(3) }
        owner.release()
        withTimeout(1_000) {
            jobs.forEach { it.join() }
            next.await().release()
        }
        assertEquals(1, entered)
        assertNotNull(mutex.tryLockingBy(3)).release()
    }

    @Test
    fun resumeRunsOutsideMonitor() = runBlocking {
        val owner = mutex.awaitLockBy(1)
        val job = launch(Dispatchers.Unconfined, start = UNDISPATCHED) {
            mutex.withLockFor(1) {
                CompletableFuture.runAsync { assertNotNull(mutex.tryLockingBy(2)).release() }
                    .get(2, TimeUnit.SECONDS)
            }
        }
        owner.release()
        job.join()
    }

    @Test
    fun equalKeysCanHaveDifferentConflicts() {
        data class Key(val id: Int)
        val left = Key(1)
        val right = left.copy()
        val identity = create<Key> { a, b -> a === b }
        val first = assertNotNull(identity.tryLockingBy(left))
        val second = assertNotNull(identity.tryLockingBy(right))
        first.release()
        assertNull(identity.tryLockingBy(right))
        assertNotNull(identity.tryLockingBy(left)).release()
        second.release()
    }
}

class GraphMutexTest : GraphMutexContractTest() {
    override fun <T> create(relation: (T, T) -> Boolean) = GraphMutex(relation)
}

class VertexGraphMutexTest : GraphMutexContractTest() {
    override fun <T> create(relation: (T, T) -> Boolean) = VertexGraphMutex(relation)
}

class LazyVertexGraphMutexTest : GraphMutexContractTest() {
    override fun <T> create(relation: (T, T) -> Boolean) = LazyVertexGraphMutex(relation)
}

class StripedVertexMutexTest : GraphMutexContractTest() {
    override fun <T> create(relation: (T, T) -> Boolean) = StripedVertexMutex(relation)
}
