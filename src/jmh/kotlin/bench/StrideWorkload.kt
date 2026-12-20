package bench

import Lock
import StripedVertexMutex
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

enum class Population { LIVE, DRAINED, LAST }

class StrideWorkload(private val variant: String, peak: Int, population: Population, burstSize: Int) {
    private val implementation = if (variant == "MY") Implementation.MY else Implementation.STRIPED
    private val mutex = implementation.create { a, b -> a == b }
    private val batch = arrayOfNulls<Lock>(burstSize)

    init {
        val locks = List(peak) { checkNotNull(mutex.tryLockingBy(it)) }
        val remaining = when (population) {
            Population.LIVE -> peak
            Population.DRAINED -> {
                locks.asReversed().forEach(Lock::release)
                0
            }
            Population.LAST -> {
                require(peak > 8)
                locks.dropLast(1).forEach(Lock::release)
                1
            }
        }
        if (mutex is StripedVertexMutex<*>) checkLayout(peak, remaining)
    }

    // Historical spacing trials use the non-shrinking implementation.
    private fun checkLayout(peak: Int, remaining: Int) {
        val shrink = variant.startsWith("T")
        val stride = if (shrink) 32 else variant.toInt()
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        if (shrink && variant != "TRIM") check(mutex.field("TRIM_FREE") == variant.drop(1).toInt())
        var bank = mutex.field("first")
        val expected = if (shrink && remaining < peak) 1 + remaining else maxOf(1, (peak + 7) / 8)
        var banks = 0
        var occupied = 0
        while (bank != null) {
            val slots = bank.field("slots") as AtomicReferenceArray<*>
            check(slots.length() == 8 * stride)
            for (i in 0 until slots.length()) if (slots[i] != null) {
                check(i % stride == 0 && slots[i] is Lock)
                occupied++
            }
            banks++
            check(banks <= expected)
            val next = bank.field("next")
            // Even a fresh table must come from the requested revision.
            if (shrink) check(next !is AtomicReference<*>)
            bank = if (shrink) next else (next as AtomicReference<*>).get()
        }
        check(banks == expected)
        check(occupied == remaining)
    }

    fun pair(key: Int) = checkNotNull(mutex.tryLockingBy(key)).release()
    fun reject(key: Int) = check(mutex.tryLockingBy(key) == null)

    fun burst() {
        for (i in batch.indices) batch[i] = checkNotNull(mutex.tryLockingBy(i))
        for (i in batch.indices.reversed()) {
            batch[i]!!.release()
            batch[i] = null
        }
    }

    fun checkAfterBurst() {
        if (batch.isNotEmpty() && mutex is StripedVertexMutex<*>) checkLayout(batch.size, 0)
    }
}
