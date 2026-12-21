import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/** Removing an interior waiter races with its parent transferring the whole sibling list. */
class LazySiblingLincheckTest : SiblingScenarios(::LazyGraphMutex)
class LazyVertexSiblingLincheckTest : SiblingScenarios(::LazyVertexGraphMutex)
class StripedVertexSiblingLincheckTest : SiblingScenarios(::StripedVertexMutex)
class LinkedSiblingLincheckTest : SiblingScenarios(::LinkedRequestMutex)
class SegmentSiblingLincheckTest : SiblingScenarios(::SegmentRequestMutex)

abstract class SiblingScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>) {
    private val mutex = create { a, b -> a and b != 0 }
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private fun request(mask: Int) = scope.launch(start = UNDISPATCHED) {
        mutex.awaitLockBy(mask).release()
    }

    private val owner = checkNotNull(mutex.tryLockingBy(3))
    private val parent = request(7)
    private val left = request(1)
    private val middle = request(2)
    private val right = request(4)
    private val replacement = request(2)

    @Operation
    fun cancelMiddle() = middle.cancel()

    @Operation
    fun cancelParent() = parent.cancel()

    @Operation
    fun drains(): Boolean {
        // Only 4 can pass while the original owner holds 1 and 2.
        if (!right.isCompleted || left.isCompleted || replacement.isCompleted) return false
        owner.release()
        if (!left.isCompleted || !replacement.isCompleted) return false
        val probe = mutex.tryLockingBy(7) ?: return false
        val clean = when (mutex) {
            is LazyGraphMutex -> mutex.holdsOnly(probe)
            is LazyVertexGraphMutex -> mutex.holdsOnly(probe)
            is StripedVertexMutex -> mutex.holdsOnly(probe)
            is LinkedRequestMutex -> mutex.holdsOnly(probe)
            is SegmentRequestMutex -> mutex.holdsOnly(probe)
            else -> error("Unknown graph")
        }
        probe.release()
        return clean
    }

    class Spec {
        fun cancelMiddle() = Unit
        fun cancelParent() = Unit
        fun drains() = true
    }

    @Test
    fun siblingTransfer() = checkRace(useStress = false)

    @Test
    fun siblingTransferStress() = checkRace(useStress = true)

    private fun checkRace(useStress: Boolean) = runLincheck(this::class, useStress, modelInvocations = 1_000) {
        sequentialSpecification = Spec::class.java
        randomScenarios = 0
        minimizeFailedScenario = false
        addCustomScenario {
            parallel {
                thread { actor(::cancelMiddle) }
                thread { actor(::cancelParent) }
            }
            post { actor(::drains) }
        }
    }
}
