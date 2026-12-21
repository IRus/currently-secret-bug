package bench

import LinkedRequestMutex
import SegmentRequestMutex
import GraphMutex
import LazyGraphMutex
import LazyVertexGraphMutex
import VertexGraphMutex
import StripedVertexMutex
import Mutex
import MyMutex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex as CoroutineMutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import withLockFor

enum class Implementation {
    MY, GRAPH, LAZY, VERTEX, HYBRID, STRIPED, LINKED, SEGMENT;

    fun create(relation: (Int, Int) -> Boolean): Mutex<Int> = when (this) {
        MY -> MyMutex(relation)
        GRAPH -> GraphMutex(relation)
        LAZY -> LazyGraphMutex(relation)
        VERTEX -> VertexGraphMutex(relation)
        HYBRID -> LazyVertexGraphMutex(relation)
        STRIPED -> StripedVertexMutex(relation)
        LINKED -> LinkedRequestMutex(relation)
        SEGMENT -> SegmentRequestMutex(relation)
    }
}

class Workload @JvmOverloads constructor(implementation: Implementation, tryOwners: Boolean = false) {
    companion object {
        const val WORKERS = 7
        const val REPEATS = 512
        const val QUEUED = 128
    }

    private val custom = implementation.create { a, b -> a == b }
    private val standard = CoroutineMutex()
    private val overlapping = implementation.create { a, b -> a and b != 0 }
    private val wildcard = implementation.create { a, b -> a == 0 || b == 0 || a == b }
    private val busy = implementation.create { a, b -> a == b }.apply { checkNotNull(tryLockingBy(0)) }
    private val many = implementation.create { a, b -> a == b }.apply {
        // Vertex scans in slot order. Use await for sequential slots and put key 0 last.
        val keys = if (implementation == Implementation.VERTEX) 31 downTo 0 else 0..31
        if (tryOwners) for (key in keys) checkNotNull(tryLockingBy(key))
        else runBlocking { for (key in keys) awaitLockBy(key) }
    }

    fun drainPeak() {
        List(1024) { checkNotNull(custom.tryLockingBy(it)) }.asReversed().forEach { it.release() }
    }

    fun uncontended() = checkNotNull(custom.tryLockingBy(0)).release()
    fun rejected() = check(busy.tryLockingBy(0) == null)
    fun scan32() = compatibleAfterScan(32)
    fun compatibleAfterScan(key: Int) = checkNotNull(many.tryLockingBy(key)).release()
    fun conflictAfterScan() = check(many.tryLockingBy(0) == null)
    fun rejectHeld(key: Int) = check(many.tryLockingBy(key) == null)
    fun independent(key: Int) = checkNotNull(custom.tryLockingBy(key)).release()
    fun acquireRejectRelease(key: Int) = custom.cycle(key)
    fun displacedCycle() = busy.cycle(1)
    fun occasionalConflict() {
        displacedCycle()
        checkNotNull(busy.tryLockingBy(2)).release()
        checkNotNull(busy.tryLockingBy(3)).release()
    }

    private fun Mutex<Int>.cycle(key: Int) {
        val lock = checkNotNull(tryLockingBy(key))
        check(tryLockingBy(key) == null)
        lock.release()
    }

    fun standardUncontended() {
        check(standard.tryLock())
        standard.unlock()
    }

    fun shared() = batch { custom.withLockFor(0) { counters[0]++ } }
    fun distinct() = batch { custom.withLockFor(it) { counters[it]++ } }
    fun masks() = batch { worker ->
        val mask = worker + 1
        overlapping.withLockFor(mask) { counters[mask.countTrailingZeroBits()]++ }
    }

    // Measure queue buildup and handoff without spreading the workers over multiple threads.
    fun backlog() = queued(custom) { 0 }
    fun fanOut() = queued(wildcard) { it + 1 }

    private inline fun queued(mutex: Mutex<Int>, crossinline key: (Int) -> Int): Int = runBlocking {
        var count = 0
        val owner = checkNotNull(mutex.tryLockingBy(0))
        withTimeout(10_000) {
            repeat(QUEUED) { worker ->
                launch(start = CoroutineStart.UNDISPATCHED) { mutex.withLockFor(key(worker)) { count++ } }
            }
            owner.release()
        }
        check(count == QUEUED)
        count
    }

    fun standardShared() = batch { standard.withLock { counters[0]++ } }

    private val counters = IntArray(WORKERS)

    private inline fun batch(crossinline action: suspend (Int) -> Unit): Int = runBlocking {
        counters.fill(0)
        val start = CompletableDeferred<Unit>()
        withTimeout(10_000) {
            repeat(WORKERS) { worker ->
                launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    start.await()
                    repeat(REPEATS) { action(worker) }
                }
            }
            start.complete(Unit)
        }
        counters.sum().also { check(it == WORKERS * REPEATS) }
    }
}
