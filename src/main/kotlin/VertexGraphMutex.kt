import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Experiment with independent vertex updates and one materialized edge per waiter.
 * The relation must be pure, total, symmetric and fast. A reader can outlive a release.
 */
class VertexGraphMutex<E>(private val symmetricRelation: (E, E) -> Boolean) : Mutex<E> {
    private companion object {
        const val PAGE_SIZE = 8
    }

    private class Page<E> {
        val slots = AtomicReferenceArray<Vertex<E>?>(PAGE_SIZE)
        val next = AtomicReference<Page<E>?>()
    }

    private sealed interface State<out E>
    private object Trying : State<Nothing>
    private class Registering(val continuation: CancellableContinuation<Lock>) : State<Nothing>
    private class Ordered(val number: Long, val continuation: CancellableContinuation<Lock>?) : State<Nothing>
    private class Waiting<E>(
        val number: Long,
        val older: Vertex<E>?,
        val continuation: CancellableContinuation<Lock>,
    ) : State<E>
    private object Held : State<Nothing>
    private object Removed : State<Nothing>
    private class Failed(val cause: Throwable) : State<Nothing>

    private class Vertex<E>(
        private val graph: VertexGraphMutex<E>,
        val element: E,
        val page: Page<E>,
        initial: State<E>,
    ) : Lock {
        var index = 0 // Set before the publishing slot CAS.
        val state = AtomicReference(initial)
        @Volatile var observed = false

        fun unlink() {
            page.slots.compareAndSet(index, this, null)
        }

        override fun release() = graph.remove(this)
    }

    private val first = Page<E>()
    private val sequence = AtomicLong()

    private fun publish(element: E, initial: State<E>): Vertex<E>? {
        var page = first
        while (true) {
            var candidate: Vertex<E>? = null
            for (i in 0 until page.slots.length()) {
                val current = page.slots.get(i)
                if (current != null) {
                    if (initial === Trying && symmetricRelation(element, current.element)) {
                        val state = current.state.get()
                        if (state === Held || state is Waiting) return null
                    }
                    continue
                }
                if (candidate == null) candidate = Vertex(this, element, page, initial)
                // Spread simultaneous publishers over free cells. The slot is only a
                // storage location, never an ordering or coroutine ownership token.
                if (initial === Trying && page !== first) {
                    val preferred = Thread.currentThread().id.toInt() and (PAGE_SIZE - 1)
                    if (preferred != i && page.slots.get(preferred) == null) {
                        candidate.index = preferred
                        if (page.slots.compareAndSet(preferred, null, candidate)) return candidate
                    }
                }
                candidate.index = i
                if (page.slots.compareAndSet(i, null, candidate)) return candidate
            }
            page = page.next.get() ?: Page<E>().let { page.next.compareAndExchange(null, it) ?: it }
        }
    }

    // Only waiters and concurrent conflicts need ordering. Claiming a ticket disables
    // an in-flight unordered try, even if its owner already finished scanning.
    private fun order(v: Vertex<E>): State<E> {
        val state = v.state.get()
        if (state !== Trying && state !is Registering) return state
        val ticket = Ordered(sequence.incrementAndGet(), (state as? Registering)?.continuation)
        val seen = v.state.compareAndExchange(state, ticket)
        return if (seen === state) ticket else seen
    }

    private inline fun visit(action: (Vertex<E>) -> Unit) {
        var page = first
        while (true) {
            for (i in 0 until page.slots.length()) page.slots.get(i)?.let(action)
            page = page.next.get() ?: return
        }
    }

    // A held conflicting lock must precede an unresolved or waiting vertex. A later
    // request could not have become an owner without first resolving that conflict.
    private inline fun newestConflict(v: Vertex<E>, ticket: Long, pending: (Vertex<E>) -> Nothing): Vertex<E>? {
        var newest: Vertex<E>? = null
        var latest = -1L
        visit { other ->
            if (v === other || !symmetricRelation(v.element, other.element)) return@visit
            val number = when (val state = order(other)) {
                is Ordered -> if (state.number < ticket) pending(other) else return@visit
                is Waiting -> state.number
                Held -> 0L
                else -> return@visit
            }
            if (number < ticket && number > latest) {
                newest = other
                latest = number
            }
        }
        return newest
    }

    // Resolve only conflicting, older reservations. Restarting at the root after a
    // decision keeps the call stack bounded even with a long chain of stopped threads.
    private fun decide(root: Vertex<E>): State<E> {
        var v = root
        retry@ while (true) {
            val initial = order(v)
            if (initial !is Ordered) {
                if (v === root) return initial
                v = root
                continue
            }
            val decision = try {
                val blocker = newestConflict(v, initial.number) {
                    v = it
                    continue@retry
                }
                when {
                    initial.continuation != null -> Waiting(initial.number, blocker, initial.continuation)
                    blocker == null -> Held
                    else -> Removed
                }
            } catch (e: Throwable) {
                Failed(e)
            }
            if (v.state.compareAndSet(initial, decision) && (decision === Removed || decision is Failed)) {
                v.unlink()
            }
            v = root
        }
    }

    private fun compatible(v: Vertex<E>): Boolean {
        visit { other ->
            if (other !== v && symmetricRelation(v.element, other.element)) return false
        }
        return true
    }

    override fun tryLockingBy(element: E): Lock? {
        val v = publish(element, Trying) ?: return null
        try {
            if (compatible(v) && v.state.compareAndSet(Trying, Held)) return v
        } catch (e: Throwable) {
            if (v.state.compareAndSet(Trying, Failed(e))) {
                v.unlink()
                throw e
            }
        }
        return when (val decision = decide(v)) {
            Held -> v
            Removed -> null
            is Failed -> throw decision.cause
            else -> error("Unresolved try")
        }
    }

    override suspend fun awaitLockBy(element: E): Lock = suspendCancellableCoroutine { continuation ->
        val v = checkNotNull(publish(element, Registering(continuation)))
        val decision = decide(v)
        if (decision is Failed) {
            continuation.resumeWithException(decision.cause)
        } else {
            continuation.invokeOnCancellation { v.release() }
            advance(v)
        }
    }

    // A waiter needs only one live predecessor. Once that edge disappears, a fresh
    // scan finds any remaining earlier conflicts, including non-transitive ones.
    private fun advance(v: Vertex<E>) {
        while (true) {
            val edge = v.state.get() as? Waiting ?: return
            val older = edge.older
            if (older == null) {
                if (v.state.compareAndSet(edge, Held)) edge.continuation.resume(v)
                return
            }
            // Pair with remove: either the remover sees the published edge or we
            // see the removal here. Edges only point to already admitted vertices.
            older.observed = true
            if (older.state.get() !== Removed) return
            val next = try {
                newestConflict(v, edge.number) { error("Earlier conflict was not resolved at admission") }
            } catch (e: Throwable) {
                if (v.state.compareAndSet(edge, Held)) {
                    v.release()
                    edge.continuation.resumeWithException(e)
                }
                return
            }
            v.state.compareAndSet(edge, Waiting(edge.number, next, edge.continuation))
        }
    }

    private fun remove(v: Vertex<E>) {
        // Releasing the same handle can finish a stalled scan. The slot CAS and
        // the CAS on the waiter's exact edge keep both operations idempotent.
        v.state.getAndSet(Removed)
        v.unlink()
        if (!v.observed) return
        visit { other ->
            if ((other.state.get() as? Waiting)?.older === v) advance(other)
        }
        v.observed = false
    }

    internal fun holdsOnly(lock: Lock): Boolean {
        var found = false
        visit {
            if (it !== lock || it.state.get() !== Held) return false
            found = true
        }
        return found
    }
}
