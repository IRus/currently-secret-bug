import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

class MutexLincheckTest : MutexScenarios(::MyMutex)
class GraphMutexLincheckTest : MutexScenarios(::GraphMutex)

abstract class MutexScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>) {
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
    fun tryAndRelease() {
        val settings = LincheckSettings {
            modelChecking()
            scenarioGeneration {
                sequentialSpecification = Spec::class.java
                threads = 3
                operationsPerThread = 2
                randomScenarios = 20
                invocationsPerScenario = 100
                addCustomScenario {
                    initial { actor(::left) }
                    parallel {
                        thread { actor(::both) }
                        thread { actor(::right) }
                    }
                }
            }
        }
        Lincheck.runConcurrentTest(settings, this::class)
    }
}
