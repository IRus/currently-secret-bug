package bench

import MyMutex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import withLockFor

class Workload {
    companion object {
        const val WORKERS = 7
        const val REPEATS = 512
    }

    private val custom = MyMutex<Int> { a, b -> a == b }
    private val standard = Mutex()
    private val busy = MyMutex<Int> { a, b -> a == b }.apply { checkNotNull(tryLockingBy(0)) }
    private val many = MyMutex<Int> { a, b -> a == b }.apply {
        repeat(32) { checkNotNull(tryLockingBy(it)) }
    }

    fun uncontended() = checkNotNull(custom.tryLockingBy(0)).release()
    fun rejected() = check(busy.tryLockingBy(0) == null)
    fun scan32() = checkNotNull(many.tryLockingBy(32)).release()

    fun standardUncontended() {
        check(standard.tryLock())
        standard.unlock()
    }

    fun shared() = batch { custom.withLockFor(0) { counters[0]++ } }
    fun distinct() = batch { custom.withLockFor(it) { counters[it]++ } }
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
