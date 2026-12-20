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
class StripedShrinkWaiterLincheckTest : WaiterScenarios(::StripedVertexMutex, separateBanks = true)

abstract class WaiterScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>, separateBanks: Boolean = false) {
    private val mutex = create { a, b -> (a and b) != 0 }
    private val left: Lock
    private val right: Lock
    private var count = 0

    init {
        // Leave the two blockers alone in banks 2 and 3. Either release can retire a cursor.
        val prefix = List(if (separateBanks) 8 else 0) { checkNotNull(mutex.tryLockingBy(0)) }
        left = checkNotNull(mutex.tryLockingBy(1))
        val gaps = List(if (separateBanks) 7 else 0) { checkNotNull(mutex.tryLockingBy(0)) }
        right = checkNotNull(mutex.tryLockingBy(2))
        prefix.forEach(Lock::release)
        gaps.forEach(Lock::release)
    }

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
