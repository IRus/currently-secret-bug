import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Like [GraphMutex], but each waiter follows only its nearest earlier conflict.
 * The relation must be pure, total, symmetric, fast and stable while requests are live.
 * All list changes happen under the monitor. Continuations resume outside it.
 */
class LazyGraphMutex<Element>(
    private val symmetricRelation: (Element, Element) -> Boolean,
) : Mutex<Element> {
    private val monitor = Any()
    private var newest: Request? = null

    private inner class Request(
        val element: Element,
        var continuation: CancellableContinuation<Lock>?,
    ) : Lock {
        // Registration order includes owners and suspended requests.
        var older: Request? = newest
        var newer: Request? = null

        // Each blocker owns a list of direct waiters. Cancellation unlinks in O(1).
        var firstWaiter: Request? = null
        var blocker: Request? = null
        var previousWaiter: Request? = null
        var nextWaiter: Request? = null

        var nextReady: Request? = null
        var failure: Throwable? = null

        fun attachTo(parent: Request) {
            blocker = parent
            nextWaiter = parent.firstWaiter
            nextWaiter?.previousWaiter = this
            parent.firstWaiter = this
        }

        fun unlinkWaiter() {
            val parent = blocker ?: return
            val previous = previousWaiter
            if (previous == null) parent.firstWaiter = nextWaiter else previous.nextWaiter = nextWaiter
            nextWaiter?.previousWaiter = previous
            blocker = null
            previousWaiter = null
            nextWaiter = null
        }

        override fun release() = remove(this)
    }

    override fun tryLockingBy(element: Element): Lock? = synchronized(monitor) {
        if (firstConflict(element, newest) != null) return null
        insert(element, null)
    }

    override suspend fun awaitLockBy(element: Element): Lock = suspendCancellableCoroutine { continuation ->
        val immediate: Boolean
        val request = synchronized(monitor) {
            val blocker = firstConflict(element, newest)
            immediate = blocker == null
            val request = insert(element, if (immediate) null else continuation)
            if (blocker != null) request.attachTo(blocker)
            request
        }
        continuation.invokeOnCancellation { request.release() }
        if (immediate) continuation.resume(request)
    }

    private fun firstConflict(element: Element, start: Request?): Request? {
        var current = start
        while (current != null) {
            if (symmetricRelation(element, current.element)) return current
            current = current.older
        }
        return null
    }

    private fun insert(element: Element, continuation: CancellableContinuation<Lock>?): Request {
        val request = Request(element, continuation)
        newest?.newer = request
        newest = request
        return request
    }

    private fun remove(request: Request) {
        var ready = synchronized(monitor) { detach(request, null) }
        while (ready != null) {
            val waiter = ready
            ready = waiter.nextReady
            waiter.nextReady = null
            val continuation = checkNotNull(waiter.continuation)
            waiter.continuation = null
            val failure = waiter.failure
            if (failure == null) {
                continuation.resume(waiter)
            } else {
                // A failed predicate must not strand this waiter's own dependents.
                ready = synchronized(monitor) { detach(waiter, ready) }
                continuation.resumeWithException(failure)
            }
        }
    }

    private fun detach(request: Request, readyHead: Request?): Request? {
        val newer = request.newer
        val older = request.older
        if (newer == null && newest !== request) return readyHead // Already removed.
        if (newer == null) newest = older else newer.older = older
        older?.newer = newer
        request.newer = null
        request.older = null
        request.unlinkWaiter()

        var ready = readyHead
        while (true) {
            val waiter = request.firstWaiter ?: return ready
            waiter.unlinkWaiter()
            // The interval between waiter and request was already checked. It can only shrink.
            val blocker = try {
                firstConflict(waiter.element, older)
            } catch (failure: Throwable) {
                waiter.failure = failure
                null
            }
            if (blocker == null) {
                waiter.nextReady = ready
                ready = waiter
            } else {
                waiter.attachTo(blocker)
            }
        }
    }

    internal fun holdsOnly(lock: Lock): Boolean = synchronized(monitor) {
        val sole = newest ?: return false
        sole === lock && sole.older == null && sole.firstWaiter == null && sole.blocker == null
    }
}
