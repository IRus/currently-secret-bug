@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

class CancellationLincheckTest : CancellationScenarios(::MyMutex)
class GraphCancellationLincheckTest : CancellationScenarios(::GraphMutex)
class LazyGraphCancellationLincheckTest : CancellationScenarios(::LazyGraphMutex)
class VertexGraphCancellationLincheckTest : CancellationScenarios(::VertexGraphMutex)
class LazyVertexGraphCancellationLincheckTest : CancellationScenarios(::LazyVertexGraphMutex)
class StripedVertexGraphCancellationLincheckTest : CancellationScenarios(::StripedVertexMutex)
class LinkedCancellationLincheckTest : CancellationScenarios(::LinkedRequestMutex)
class SegmentCancellationLincheckTest : CancellationScenarios(::SegmentRequestMutex)

abstract class CancellationScenarios(create: ((Int, Int) -> Boolean) -> Mutex<Int>) {
    private val mutex = create { a, b -> (a and b) != 0 }
    private val first = checkNotNull(mutex.tryLockingBy(1))
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var second: Lock

    @Operation
    fun register() {
        // Run registration on the Lincheck actor up to the first suspension.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.awaitLockBy(3).release()
        }
    }

    @Operation
    fun prepareTransfer() {
        second = checkNotNull(mutex.tryLockingBy(2))
        register()
    }

    @Operation
    fun releaseSecond() = second.release()

    @Operation
    fun cancel() = scope.cancel()

    @Operation
    fun retained(): Boolean {
        // Only the first owner and at most one dependency can remain after both actors finish.
        if (mutex is VertexGraphMutex) return !mutex.holdsOnly(first)
        if (mutex is LazyVertexGraphMutex) return !mutex.holdsOnly(first)
        if (mutex is StripedVertexMutex) return !mutex.holdsOnly(first)
        if (mutex is LinkedRequestMutex) return !mutex.holdsOnly(first)
        if (mutex is SegmentRequestMutex) return !mutex.holdsOnly(first)
        if (mutex is LazyGraphMutex) return !mutex.holdsOnly(first)
        if (mutex is GraphMutex) return !mutex.holdsOnly(first)
        check(mutex is MyMutex)
        val owner = checkNotNull(mutex.head.load().node.nodeOrNull())
        check(owner === first)
        val waiter = owner.dependentHead.load().node.nodeOrNull()?.actualDependent ?: return false
        return waiter.finished.load()
    }

    class Spec {
        fun register() = Unit
        fun prepareTransfer() = Unit
        fun releaseSecond() = Unit
        fun cancel() = Unit
        fun retained() = false
    }

    @Test
    fun registration() = checkRace(transfer = false, useStress = false)

    @Test
    fun registrationStress() = checkRace(transfer = false, useStress = true)

    @Test
    fun transfer() = checkRace(transfer = true, useStress = false)

    @Test
    fun transferStress() = checkRace(transfer = true, useStress = true)

    private fun checkRace(transfer: Boolean, useStress: Boolean) =
        runLincheck(this::class, useStress, modelInvocations = 1_000) {
            sequentialSpecification = Spec::class.java
            randomScenarios = 0
            minimizeFailedScenario = false
            addCustomScenario {
                if (transfer) initial { actor(::prepareTransfer) }
                parallel {
                    thread { if (transfer) actor(::releaseSecond) else actor(::register) }
                    thread { actor(::cancel) }
                }
                post { actor(::retained) }
            }
        }
}
