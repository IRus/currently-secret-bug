import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import org.junit.jupiter.api.Timeout
import org.jetbrains.lincheck.datastructures.Operation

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

class PrimitiveLinkedCancellation : PrimitiveCancellationScenarios(::LinkedRequestMutex)
class PrimitiveSegmentCancellation : PrimitiveCancellationScenarios(::SegmentRequestMutex)
abstract class PrimitiveCancellationScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>) {
    private val mutex = create { a, b -> (a and b) != 0 }
    private val first = checkNotNull(mutex.tryLockingBy(1))
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var second: Lock

    @Operation
    fun register() {
        // Run registration on the Lincheck actor up to the first suspension.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.awaitLockBy(3).release()
        }
    }

    @Operation
    fun prepareTransfer() {
        second = checkNotNull(mutex.tryLockingBy(2))
        register()
    }

    @Operation
    fun releaseSecond() = second.release()

    @Operation
    fun cancel() = scope.cancel()

    @Operation
    fun retained() = !mutex.holdsExactly(first)

    class Spec {
        fun register() = Unit
        fun prepareTransfer() = Unit
        fun releaseSecond() = Unit
        fun cancel() = Unit
        fun retained() = false
    }

    @Test
    fun registration() = checkRace(transfer = false, useStress = false)

    @Test
    fun registrationStress() = checkRace(transfer = false, useStress = true)

    @Test
    fun transfer() = checkRace(transfer = true, useStress = false)

    @Test
    fun transferStress() = checkRace(transfer = true, useStress = true)

    private fun checkRace(transfer: Boolean, useStress: Boolean) =
        runLincheck(this::class, useStress, modelInvocations = 1_000) {
            sequentialSpecification = Spec::class.java
            randomScenarios = 0
            minimizeFailedScenario = false
            addCustomScenario {
                if (transfer) initial { actor(::prepareTransfer) }
                parallel {
                    thread { if (transfer) actor(::releaseSecond) else actor(::register) }
                    thread { actor(::cancel) }
                }
                post { actor(::retained) }
            }
        }
}

class PrimitiveLinkedSibling : PrimitiveSiblingScenarios(::LinkedRequestMutex)
class PrimitiveSegmentSibling : PrimitiveSiblingScenarios(::SegmentRequestMutex)
abstract class PrimitiveSiblingScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>) {
    private val mutex = create { a, b -> a and b != 0 }
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private fun request(mask: Int) = scope.launch(start = UNDISPATCHED) {
        mutex.awaitLockBy(mask).release()
    }

    private val owner = checkNotNull(mutex.tryLockingBy(3))
    private val parent = request(7)
    private val left = request(1)
    private val middle = request(2)
    private val right = request(4)
    private val replacement = request(2)

    @Operation
    fun cancelMiddle() = middle.cancel()

    @Operation
    fun cancelParent() = parent.cancel()

    @Operation
    fun drains(): Boolean {
        // Only 4 can pass while the original owner holds 1 and 2.
        if (!right.isCompleted || left.isCompleted || replacement.isCompleted) return false
        owner.release()
        if (!left.isCompleted || !replacement.isCompleted) return false
        val probe = mutex.tryLockingBy(7) ?: return false
        val clean = mutex.holdsExactly(probe)
        probe.release()
        return clean
    }

    class Spec {
        fun cancelMiddle() = Unit
        fun cancelParent() = Unit
        fun drains() = true
    }

    @Test
    fun siblingTransfer() = checkRace(useStress = false)

    @Test
    fun siblingTransferStress() = checkRace(useStress = true)

    private fun checkRace(useStress: Boolean) = runLincheck(this::class, useStress, modelInvocations = 1_000) {
        sequentialSpecification = Spec::class.java
        randomScenarios = 0
        minimizeFailedScenario = false
        addCustomScenario {
            parallel {
                thread { actor(::cancelMiddle) }
                thread { actor(::cancelParent) }
            }
            post { actor(::drains) }
        }
    }
}
