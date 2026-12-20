import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.BitSet
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Each request waits for every earlier conflict, including pending requests.
 * The predicate must be pure, total, symmetric, fast and stable for the lifetime of a request.
 * Only bookkeeping and predicate checks run under the monitor. Critical sections may suspend.
 */
class GraphMutex<Element>(
    private val symmetricRelation: (Element, Element) -> Boolean,
) : Mutex<Element> {
    private val occupied = BitSet()
    private var firstFree = 0
    private var newest: Request? = null
    private val rows = ArrayList<Request>()

    // An immediate conflict postpones the scan of older requests until the predecessor leaves.
    // This marker never enters rows and is never mutated.
    private val deferred = BitSet(0)

    private inner class Request(
        val element: Element,
        var slot: Int,
        var continuation: CancellableContinuation<Lock>?,
        var blockers: BitSet?,
    ) : Lock {
        var older: Request? = newest
        var newer: Request? = null
        var nextReady: Request? = null
        var failure: Throwable? = null

        override fun release() = remove(this)
    }

    override fun tryLockingBy(element: Element): Lock? = synchronized(occupied) {
        var current = newest
        while (current != null) {
            if (symmetricRelation(element, current.element)) return null
            current = current.older
        }
        insert(element, null, null)
    }

    override suspend fun awaitLockBy(element: Element): Lock = suspendCancellableCoroutine { continuation ->
        val immediate: Boolean
        val request = synchronized(occupied) {
            val blockers = dependencies(element, newest)
            immediate = blockers == null
            insert(element, blockers, if (immediate) null else continuation)
        }
        // This handler also covers cancellation between resume and dispatch.
        continuation.invokeOnCancellation { request.release() }
        if (immediate) continuation.resume(request)
    }

    private fun dependencies(element: Element, start: Request?): BitSet? {
        var blockers: BitSet? = null
        var current = start
        while (current != null) {
            if (symmetricRelation(element, current.element)) {
                if (current === start) return deferred
                if (blockers == null) blockers = BitSet()
                blockers.set(current.slot)
            }
            current = current.older
        }
        return blockers
    }

    private fun insert(
        element: Element,
        blockers: BitSet?,
        continuation: CancellableContinuation<Lock>?,
    ): Request {
        val slot = occupied.nextClearBit(firstFree)
        val request = Request(element, slot, continuation, blockers)
        occupied.set(slot)
        firstFree = slot + 1
        newest?.newer = request
        newest = request
        if (blockers != null && blockers !== deferred) rows.add(request)
        return request
    }

    private fun remove(request: Request) {
        var ready = synchronized(occupied) { detach(request) }
        // A continuation can run inline and recursively enter the mutex.
        while (ready != null) {
            val waiter = ready
            ready = waiter.nextReady
            waiter.nextReady = null
            val continuation = waiter.continuation!!
            waiter.continuation = null
            val failure = waiter.failure
            if (failure == null) {
                continuation.resume(waiter)
            } else {
                waiter.release()
                continuation.resumeWithException(failure)
            }
        }
    }

    private fun detach(request: Request): Request? {
        val slot = request.slot
        if (slot < 0) return null
        request.slot = -1
        occupied.clear(slot)
        firstFree = minOf(firstFree, slot)

        val older = request.older
        val newer = request.newer
        if (newer == null) newest = older else newer.older = older
        older?.newer = newer
        request.older = null
        request.newer = null

        // Remove the row and clear its column before the slot can be reused.
        var ready: Request? = null
        for (index in rows.lastIndex downTo 0) {
            val waiter = rows[index]
            val blockers = waiter.blockers!!
            blockers.clear(slot)
            if (waiter === request || blockers.isEmpty) {
                rows[index] = rows.last()
                rows.removeAt(rows.lastIndex)
                waiter.blockers = null
                if (waiter !== request) {
                    waiter.nextReady = ready
                    ready = waiter
                }
            }
        }

        // At most one deferred request can point to the removed node.
        if (newer != null && newer.blockers === deferred) {
            val blockers = try {
                dependencies(newer.element, older)
            } catch (failure: Throwable) {
                newer.failure = failure
                null
            }
            newer.blockers = blockers
            if (blockers == null) {
                newer.nextReady = ready
                ready = newer
            } else if (blockers !== deferred) {
                rows.add(newer)
            }
        }
        return ready
    }

    internal fun holdsOnly(lock: Lock): Boolean = synchronized(occupied) {
        newest === lock && occupied.cardinality() == 1 && rows.isEmpty()
    }
}
