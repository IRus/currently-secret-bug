package bench

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import tryOrAwaitLockBy
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

private val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
private val cpuNs = listOf(100, 1_000, 10_000, 100_000)
private val delaysMs = listOf(1, 10, 100)
private val concurrency = listOf(8, 64, 256, 1024)
private enum class Profile {
    HOT, MASKS, KEYS, PACED;
    fun key(i: Int) = when (this) {
        HOT, PACED -> 1
        MASKS -> i % 7 + 1
        KEYS -> 1 shl (i % 8)
    }
}

private data class Case(val profile: Profile, val clients: Int, val cpu: Int, val delayMs: Int)

private class Window {
    @Volatile var start = Long.MAX_VALUE
    @Volatile var stop = Long.MAX_VALUE
}

private class Client(capacity: Int) {
    val waits = LongArray(capacity)
    @Volatile var size = 0
    var completed = 0
    var pendingNs = 0L
    var holdNs = 0L
}

// Count allocations across all JVM threads. The scheduler can resume an operation on a different thread.
private fun allocated() = bean.getThreadAllocatedBytes(bean.allThreadIds).sum()

private fun measure(impl: Implementation, case: Case, round: Int): String = runBlocking {
    val mutex = impl.create { a, b -> a and b != 0 }
    val n = case.clients
    val window = Window()
    // Reserve sample space before collecting allocation counters. Fail on overflow, never drop the tail.
    val stats = Array(n) { Client(if (case.delayMs > 0) 4096 else 8_388_608 / n) }
    val start = CompletableDeferred<Unit>()
    val warm = CountDownLatch(n)
    val jobs = List(n) { index ->
        launch(Dispatchers.Default, start = UNDISPATCHED) {
            val state = stats[index]
            val key = case.profile.key(index)
            var first = true
            start.await()
            while (true) {
                val requested = System.nanoTime()
                val lock = mutex.tryOrAwaitLockBy(key)
                val entered = System.nanoTime()
                val finished: Long
                try {
                    if (first) {
                        warm.countDown()
                        first = false
                    }
                    if (entered < window.stop) {
                        if (case.delayMs > 0) delay(case.delayMs.toLong())
                        else while (System.nanoTime() - entered < case.cpu) { /* busy critical section */ }
                    }
                    finished = System.nanoTime()
                } finally {
                    lock.release()
                }
                val released = System.nanoTime()
                val lo = window.start
                val hi = window.stop
                // Include portions of waits spanning either edge of the measurement window.
                if (entered >= lo) {
                    state.pendingNs += max(0L, min(entered, hi) - max(requested, lo))
                    if (entered < hi) {
                        state.waits[state.size] = entered - requested
                        state.holdNs += finished - entered
                        state.size++
                    }
                }
                if (released >= lo && released < hi) state.completed++
                if (released >= hi) break
                if (case.profile == Profile.PACED) delay(1)
            }
        }
    }
    start.complete(Unit)
    check(warm.await(300, TimeUnit.SECONDS)) { "Warmup stalled: $case" }
    Thread.sleep(500)
    val before = allocated()
    window.start = System.nanoTime()
    val target = max(512, 2 * n)
    do {
        Thread.sleep(10)
        check(System.nanoTime() - window.start < 600_000_000_000L) { "Measurement stalled: $case" }
    } while (System.nanoTime() - window.start < 1_000_000_000L || stats.sumOf { it.size } < target)
    val bytes = allocated() - before
    window.stop = System.nanoTime()
    jobs.forEach { it.join() }
    val elapsed = window.stop - window.start
    val completed = stats.sumOf { it.completed }
    val waits = LongArray(stats.sumOf { it.size })
    var offset = 0
    for (state in stats) {
        state.waits.copyInto(waits, offset, 0, state.size)
        offset += state.size
    }
    waits.sort()
    check(completed > 0 && bytes > 0 && waits.size >= target)
    fun percentile(p: Int) = waits[((p.toLong() * waits.size + 99) / 100).toInt() - 1]
    listOf(round, impl, case.profile, n, case.cpu, case.delayMs, elapsed, completed, waits.size,
        completed * 1e9 / elapsed, percentile(50), percentile(99), bytes, bytes.toDouble() / completed,
        stats.sumOf { it.pendingNs }.toDouble() / elapsed, stats.sumOf { it.holdNs }.toDouble() / waits.size,
        stats.minOf { it.size }, stats.maxOf { it.size }).joinToString(",")
}

private const val HEADER = "round,implementation,profile,clients,cpu_ns,delay_ms,elapsed_ns,completed,samples," +
    "ops_sec,p50_ns,p99_ns,allocated_bytes,bytes_op,mean_waiting,mean_hold_ns,min_entries,max_entries"

object QueueBench {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 6) { "Expected profile clients cpu_ns delay_ms implementation round" }
        check(bean.isThreadAllocatedMemorySupported)
        bean.isThreadAllocatedMemoryEnabled = true
        // Explicit arguments allow isolated, independently repeatable JVM runs.
        val (profile, clients, cpu, delay, implementation) = args
        val case = Case(Profile.valueOf(profile), clients.toInt(), cpu.toInt(), delay.toInt())
        require(case.clients in concurrency)
        require(case.cpu in cpuNs && case.delayMs == 0 || case.cpu == 0 && case.delayMs in delaysMs)
        val round = args[5].toInt()
        println(HEADER)
        println(measure(Implementation.valueOf(implementation), case, round))
    }
}
