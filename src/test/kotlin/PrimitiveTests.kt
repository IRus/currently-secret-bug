import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import org.junit.jupiter.api.Timeout

class PrimitiveLinkedContract : PrimitiveContract() {
    override fun <T> create(relation: (T,T) -> Boolean) = LinkedRequestMutex(relation)
}
class PrimitiveSegmentContract : PrimitiveContract() {
    override fun <T> create(relation: (T,T) -> Boolean) = SegmentRequestMutex(relation)
}

@Timeout(30)
abstract class PrimitiveContract : MutexContractTest() {
    @Test fun independentWritersSurviveRollover() = runBlocking {
        val m = create<Int> { a,b -> a == b }
        val permanent = List(31) { m.tryLockingBy(it)!! }
        val start = CompletableDeferred<Unit>()
        val jobs = List(8) { i ->
            launch(Dispatchers.Default) {
                val key = 32 + i
                start.await()
                repeat(1000) {
                    val lock = checkNotNull(m.tryLockingBy(key))
                    check(m.tryLockingBy(key) == null)
                    check(m.tryLockingBy(0) == null)
                    lock.release()
                    lock.release()
                }
            }
        }
        start.complete(Unit)
        jobs.joinAll()
        permanent.drop(1).forEach { it.release() }
        assertTrue(m.holdsExactly(permanent.first()))
        permanent.first().release()
        if (m is SegmentRequestMutex) assertEquals(1, m.segmentCount())
    }

    @Test fun delayedTryMustValidateTheScannedTail() = runBlocking {
        for (n in listOf(1,31,32,63,64)) {
            val scanned = CountDownLatch(1)
            val go = CountDownLatch(1)
            val m = create<Int> { a,b ->
                if (a == -1 && b == 0 && scanned.count > 0) {
                    scanned.countDown()
                    check(go.await(5, TimeUnit.SECONDS))
                }
                a == b
            }
            val owners = List(n) { assertNotNull(m.tryLockingBy(it)) }
            val reader = async(Dispatchers.Default) { m.tryLockingBy(-1) }
            val winner = try {
                assertTrue(scanned.await(5, TimeUnit.SECONDS))
                assertNotNull(m.tryLockingBy(-1))
            } finally { go.countDown() }
            assertNull(reader.await())
            winner.release()
            owners.forEach { it.release() }
        }
    }

    @Test fun cancellationAcrossPages() = runBlocking {
        val owner = mutex.awaitLockBy(1)
        val waiters = List(96) { launch(start = UNDISPATCHED) { mutex.withLockFor(3) { fail("cancelled") } } }
        val tail = async(start = UNDISPATCHED) { mutex.awaitLockBy(2) }
        for (i in 31..62) waiters[i].cancelAndJoin()
        assertFalse(tail.isCompleted)
        assertNull(mutex.tryLockingBy(2))
        waiters.forEach { it.cancelAndJoin() }
        withTimeout(2000) { tail.await() }.release()
        assertTrue(mutex.holdsExactly(owner))
        owner.release()
    }

    @Test fun repeatedReleaseCanFinishHandoff() = runBlocking {
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        val m = create<Int> { a, b ->
            if (a == 1 && b == 2 && armed.compareAndSet(true, false)) {
                entered.countDown()
                check(go.await(5, TimeUnit.SECONDS))
            }
            a == b
        }
        val older = m.awaitLockBy(2)
        val held = m.awaitLockBy(1)
        val pending = async(start = UNDISPATCHED) { m.awaitLockBy(1) }
        armed.set(true)
        val first = async(Dispatchers.Default) { held.release() }
        val grant = try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            held.release()
            withTimeout(2000) { pending.await() }
        } finally { go.countDown() }
        first.await()
        assertNull(m.tryLockingBy(1))
        grant.release()
        assertTrue(m.holdsExactly(older))
        older.release()
    }
}

class PrimitiveRetention {
    @Test fun cleanInteriorSegmentsWithLiveEndpoints() {
        val m = SegmentRequestMutex<Int> { a,b -> a == b }
        repeat(3) {
            val keys = List(1024) { m.tryLockingBy(it)!! }
            assertEquals(32, m.segmentCount())
            for (i in 1 until keys.lastIndex) {
                keys[i].release()
                keys[i].release()
            }
            assertEquals(2, m.segmentCount())
            assertNull(m.tryLockingBy(0))
            assertNull(m.tryLockingBy(1023))
            assertEquals(2, m.segmentCount(), "A failed try must not allocate an empty segment")
            keys.first().release()
            assertEquals(1, m.segmentCount())
            keys.last().release()
            assertEquals(1, m.segmentCount())
        }
    }
}

private fun Mutex<Int>.holdsExactly(owner: Lock) = when(this) {
    is LinkedRequestMutex -> holdsOnly(owner)
    is SegmentRequestMutex -> holdsOnly(owner)
    else -> error("Unexpected mutex")
}

class PrimitiveLinkedTry : MutexScenarios(::LinkedRequestMutex, checkProgress = true)
class PrimitiveSegmentTry : MutexScenarios(::SegmentRequestMutex, checkProgress = true)
class PrimitiveSegmentBoundary : MutexScenarios({ relation ->
    SegmentRequestMutex(relation).apply { repeat(31) { tryLockingBy(0)!!.release() } }
}, checkProgress = true)
class PrimitiveLinkedWait : WaiterScenarios(::LinkedRequestMutex)
class PrimitiveSegmentWait : WaiterScenarios(::SegmentRequestMutex)
