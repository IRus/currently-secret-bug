package bench

import StripedVertexMutex
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

class StrideWorkload(variant: String, peak: Int, drained: Boolean) {
    private val implementation = if (variant == "MY") Implementation.MY else Implementation.STRIPED
    private val mutex = implementation.create { a, b -> a == b }

    init {
        val locks = List(peak) { checkNotNull(mutex.tryLockingBy(it)) }
        if (drained) locks.asReversed().forEach { it.release() }
        if (mutex is StripedVertexMutex<*>) checkLayout(variant.toInt(), peak, drained)
    }

    // Fail during setup if a fork loaded the wrong classes or if the table started shrinking.
    private fun checkLayout(stride: Int, peak: Int, drained: Boolean) {
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        var bank = mutex.field("first")
        var banks = 0
        var occupied = 0
        while (bank != null) {
            val slots = bank.field("slots") as AtomicReferenceArray<*>
            check(slots.length() == 8 * stride)
            for (i in 0 until slots.length()) if (slots[i] != null) {
                check(i % stride == 0)
                occupied++
            }
            banks++
            bank = (bank.field("next") as AtomicReference<*>).get()
        }
        check(banks == maxOf(1, (peak + 7) / 8))
        check(occupied == if (drained) 0 else peak)
    }

    fun pair(key: Int) = checkNotNull(mutex.tryLockingBy(key)).release()
    fun reject(key: Int) = check(mutex.tryLockingBy(key) == null)
}
