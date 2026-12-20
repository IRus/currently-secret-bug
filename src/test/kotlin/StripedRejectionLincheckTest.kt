import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/** Race two contenders with a release, first with a cached owner and then with a bank scan. */
class StripedRejectionLincheckTest {
    private val mutex = StripedVertexMutex<Int> { a, b -> a == b }
    private lateinit var previous: Lock

    @Operation
    fun fillBank() {
        repeat(7) { checkNotNull(mutex.tryLockingBy(it)) }
        previous = checkNotNull(mutex.tryLockingBy(7))
        check(mutex.tryLockingBy(7) == null)
    }

    @Operation
    fun changeBlocker() = check(mutex.tryLockingBy(0) == null)

    @Operation
    fun releasePrevious() = previous.release()

    @Operation
    fun trySeven(): Boolean = mutex.tryLockingBy(7) != null

    class Spec {
        private var released = false
        private var taken = false

        fun fillBank() = Unit
        fun changeBlocker() = Unit
        fun releasePrevious() { released = true }
        fun trySeven(): Boolean {
            if (!released || taken) return false
            taken = true
            return true
        }
    }

    @Test
    fun rejection() = checkRejection(useStress = false)

    @Test
    fun rejectionStress() = checkRejection(useStress = true)

    private fun checkRejection(useStress: Boolean) = runLincheck(
        this::class, useStress, modelInvocations = 1_000, checkProgress = true,
    ) {
        sequentialSpecification = Spec::class.java
        randomScenarios = 0
        for (rotate in listOf(false, true)) {
            addCustomScenario {
                initial {
                    actor(::fillBank)
                    if (rotate) actor(::changeBlocker)
                }
                parallel {
                    thread {
                        actor(::releasePrevious)
                        actor(::releasePrevious)
                    }
                    thread { actor(::trySeven) }
                    thread { actor(::trySeven) }
                }
                // Exactly one of the three attempts must succeed.
                post { actor(::trySeven) }
            }
        }
    }
}
