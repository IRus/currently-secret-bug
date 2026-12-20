import kotlinx.coroutines.sync.Mutex as CoroutineMutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

class WaiterLincheckTest : WaiterScenarios(::MyMutex)
class GraphWaiterLincheckTest : WaiterScenarios(::GraphMutex)
class LazyGraphWaiterLincheckTest : WaiterScenarios(::LazyGraphMutex)
class VertexGraphWaiterLincheckTest : WaiterScenarios(::VertexGraphMutex)
class LazyVertexGraphWaiterLincheckTest : WaiterScenarios(::LazyVertexGraphMutex)
class StripedVertexGraphWaiterLincheckTest : WaiterScenarios(::StripedVertexMutex)

abstract class WaiterScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>) {
    private val mutex = create { a, b -> (a and b) != 0 }
    private val left = checkNotNull(mutex.tryLockingBy(1))
    private val right = checkNotNull(mutex.tryLockingBy(2))
    private var count = 0

    @Operation(runOnce = true)
    fun releaseLeft() = left.release()

    @Operation(runOnce = true)
    fun releaseRight() = right.release()

    @Operation(promptCancellation = true)
    suspend fun increment(): Int {
        val lock = mutex.awaitLockBy(3)
        return try {
            ++count
        } finally {
            lock.release()
        }
    }

    class Spec {
        private val gate = CoroutineMutex(locked = true)
        private var remaining = 2
        private var count = 0

        fun releaseLeft() = release()
        fun releaseRight() = release()

        private fun release() {
            if (--remaining == 0) gate.unlock()
        }

        suspend fun increment() = gate.withLock { ++count }
    }

    @Test
    fun transferAndCancellation() = checkScenarios(useStress = false)

    @Test
    fun transferAndCancellationStress() = checkScenarios(useStress = true)

    private fun checkScenarios(useStress: Boolean) = runLincheck(this::class, useStress) {
        sequentialSpecification = Spec::class.java
        operationsBefore = 0
        operationsAfter = 0
        threads = 3
        operationsPerThread = 1
        randomScenarios = 10
        addCustomScenario {
            parallel {
                thread { actor(::releaseLeft) }
                thread { actor(::releaseRight) }
                thread { actor(::increment) }
            }
        }
    }
}
