import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/** Removing banks of zeroes must preserve the only owner of key 1. */
class StripedShrinkLincheckTest {
    private val mutex = StripedVertexMutex<Int> { a, b -> a and b != 0 }
    private lateinit var owners: List<Lock>
    private lateinit var neighbours: List<Lock>

    @Operation
    fun spare() {
        owners = List(8) { checkNotNull(mutex.tryLockingBy(0)) }
        checkNotNull(mutex.tryLockingBy(0)).release()
    }

    @Operation
    fun full() {
        owners = List(16) { checkNotNull(mutex.tryLockingBy(0)) }
    }

    @Operation
    fun middle() {
        repeat(8) { checkNotNull(mutex.tryLockingBy(0)) }
        owners = List(8) { checkNotNull(mutex.tryLockingBy(0)) }
        neighbours = List(8) { checkNotNull(mutex.tryLockingBy(0)) }
        checkNotNull(mutex.tryLockingBy(1))
    }

    @Operation
    fun drain() = owners.forEach(Lock::release)

    @Operation
    fun drainNext() = neighbours.forEach(Lock::release)

    @Operation
    fun tryOne(): Boolean = mutex.tryLockingBy(1) != null

    class Spec {
        private var taken = false
        fun spare() = Unit
        fun full() = Unit
        fun middle() { taken = true }
        fun drain() = Unit
        fun drainNext() = Unit
        fun tryOne(): Boolean {
            if (taken) return false
            taken = true
            return true
        }
    }

    @Test
    fun shrink() = checkShrink(useStress = false)

    @Test
    fun shrinkStress() = checkShrink(useStress = true)

    private fun checkShrink(useStress: Boolean) = runLincheck(
        this::class, useStress, modelInvocations = 1_000, checkProgress = true,
    ) {
        sequentialSpecification = Spec::class.java
        randomScenarios = 0
        for (setup in listOf(::spare, ::full)) {
            addCustomScenario {
                initial { actor(setup) }
                parallel {
                    thread {
                        actor(::drain)
                        actor(::tryOne)
                    }
                    thread { actor(::tryOne) }
                }
                post { actor(::tryOne) }
            }
        }
        addCustomScenario {
            initial { actor(::middle) }
            parallel {
                thread { actor(::drain) }
                thread { actor(::drainNext) }
                thread { actor(::tryOne) }
            }
            post { actor(::tryOne) }
        }
    }
}
