package bench

import LazyVertexGraphMutex
import LinkedRequestMutex
import Mutex
import MyMutex
import SegmentRequestMutex
import StripedVertexMutex
import kotlinx.coroutines.*
import withLockFor

class PrimitiveWorkload(kind: String, case: String) {
    private val equal: (Int,Int) -> Boolean = { a,b -> a == b }
    private val empty: (Int,Int) -> Boolean = { a,b -> a == 0 || b == 0 || a == b }
    private val masks: (Int,Int) -> Boolean = { a,b -> a and b != 0 }
    private val relation = when(case) {
        "fanOut" -> empty
        "masks" -> masks
        else -> equal
    }
    private val mutex: Mutex<Int> = when(kind) {
        "My" -> MyMutex(relation)
        "Hybrid" -> LazyVertexGraphMutex(relation)
        "Striped" -> StripedVertexMutex(relation)
        "Linked" -> LinkedRequestMutex(relation)
        "Segment" -> SegmentRequestMutex(relation)
        else -> error(kind)
    }

    init {
        when (case) {
            "rejected" -> checkNotNull(mutex.tryLockingBy(0))
            "live32", "rotating" -> repeat(32) { checkNotNull(mutex.tryLockingBy(it)) }
            "afterPeak" -> List(1024) { checkNotNull(mutex.tryLockingBy(it)) }.asReversed().forEach { it.release() }
        }
    }

    fun acquire(key: Int) = checkNotNull(mutex.tryLockingBy(key)).release()
    fun reject(key: Int) = check(mutex.tryLockingBy(key) == null)

    fun queue(fanOut: Boolean) = runBlocking {
        var n = 0
        withTimeout(10_000) {
            val owner = checkNotNull(mutex.tryLockingBy(0))
            repeat(128) { i ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    mutex.withLockFor(if (fanOut) i + 1 else 0) { n++ }
                }
            }
            owner.release()
        }
        check(n == 128)
    }

    fun parallelMasks() = runBlocking {
        val counts = IntArray(3)
        val start = CompletableDeferred<Unit>()
        withTimeout(10_000) {
            repeat(7) { i ->
                launch(Dispatchers.Default) {
                    val key = i + 1
                    start.await()
                    repeat(512) { mutex.withLockFor(key) { counts[key.countTrailingZeroBits()]++ } }
                }
            }
            start.complete(Unit)
        }
        check(counts.sum() == 7 * 512)
    }
}
