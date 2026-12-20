import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/** A tentative fast claim races an ordered request, with and without an older blocker. */
class StripedAdmissionLincheckTest {
    private val mutex = StripedVertexMutex<Int> { a, b -> a and b != 0 }
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var left: Lock? = null
    private var right: Lock? = null
    private var both: Lock? = null

    @Operation
    fun holdLeft() {
        scope.launch(start = UNDISPATCHED) { left = mutex.awaitLockBy(1) }
        checkNotNull(left)
    }

    @Operation
    fun enqueueBoth(): Boolean {
        scope.launch(start = UNDISPATCHED) { both = mutex.awaitLockBy(3) }
        return both != null
    }

    @Operation
    fun tryRight(): Boolean {
        right = mutex.tryLockingBy(2)
        return right != null
    }

    @Operation
    fun drains(): Boolean {
        if (left != null && both != null) return false
        left?.release()
        if ((both == null) != (right != null)) return false
        right?.release()
        val owner = both ?: return false
        val clean = mutex.holdsOnly(owner)
        owner.release()
        return clean
    }

    class Spec {
        private var left = false
        private var right = false
        private var queued = false

        fun holdLeft() { left = true }
        fun enqueueBoth(): Boolean {
            queued = true
            return !left && !right
        }
        fun tryRight(): Boolean {
            right = !queued
            return right
        }
        fun drains() = true
    }

    @Test
    fun admission() = checkAdmission(useStress = false)

    @Test
    fun admissionStress() = checkAdmission(useStress = true)

    private fun checkAdmission(useStress: Boolean) = runLincheck(this::class, useStress, modelInvocations = 1_000) {
        sequentialSpecification = Spec::class.java
        randomScenarios = 0
        minimizeFailedScenario = false
        for (blocked in listOf(false, true)) {
            addCustomScenario {
                if (blocked) initial { actor(::holdLeft) }
                parallel {
                    thread { actor(::tryRight) }
                    thread { actor(::enqueueBoth) }
                }
                post { actor(::drains) }
            }
        }
    }
}
