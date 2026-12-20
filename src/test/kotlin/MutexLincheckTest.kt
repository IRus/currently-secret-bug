import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

class MutexLincheckTest : MutexScenarios(::MyMutex)
class GraphMutexLincheckTest : MutexScenarios(::GraphMutex)
class LazyGraphMutexLincheckTest : MutexScenarios(::LazyGraphMutex)
class VertexGraphMutexLincheckTest : MutexScenarios(::VertexGraphMutex, checkProgress = true)
class LazyVertexGraphMutexLincheckTest : MutexScenarios(::LazyVertexGraphMutex, checkProgress = true)
class StripedVertexMutexLincheckTest : MutexScenarios(::StripedVertexMutex, checkProgress = true)

abstract class MutexScenarios(
    create: ((Int, Int) -> Boolean) -> Mutex<Int>,
    private val checkProgress: Boolean = false,
) {
    private val mutex = create { a, b -> (a and b) != 0 }
    private val locks = arrayOfNulls<Lock>(4)

    // Each slot has a single writer. Different slots can request overlapping resources.
    @Operation(nonParallelGroup = "left")
    fun left() = toggle(1)

    @Operation(nonParallelGroup = "right")
    fun right() = toggle(2)

    @Operation(nonParallelGroup = "both")
    fun both() = toggle(3)

    enum class Result { ACQUIRED, BUSY, RELEASED }

    private fun toggle(mask: Int): Result {
        val lock = locks[mask]
        if (lock != null) {
            lock.release()
            locks[mask] = null
            return Result.RELEASED
        }
        locks[mask] = mutex.tryLockingBy(mask) ?: return Result.BUSY
        return Result.ACQUIRED
    }

    class Spec {
        private val held = mutableSetOf<Int>()

        fun left() = toggle(1)
        fun right() = toggle(2)
        fun both() = toggle(3)

        private fun toggle(mask: Int): Result {
            if (held.remove(mask)) return Result.RELEASED
            if (held.any { it and mask != 0 }) return Result.BUSY
            held.add(mask)
            return Result.ACQUIRED
        }
    }

    @Test
    fun tryAndRelease() = checkScenarios(useStress = false)

    @Test
    fun tryAndReleaseStress() = checkScenarios(useStress = true)

    private fun checkScenarios(useStress: Boolean) = runLincheck(this::class, useStress, checkProgress = checkProgress) {
        sequentialSpecification = Spec::class.java
        threads = 3
        operationsPerThread = 2
        randomScenarios = 20
        addCustomScenario {
            initial { actor(::left) }
            parallel {
                thread { actor(::both) }
                thread { actor(::right) }
            }
        }
        // A failed probe must not survive the release and reuse of its owner's slot.
        addCustomScenario {
            initial {
                actor(::left)
                actor(::both)
            }
            parallel {
                thread {
                    actor(::left)
                    actor(::right)
                }
                thread { actor(::both) }
            }
        }
    }
}
