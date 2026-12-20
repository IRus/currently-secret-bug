import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Append-only registration pages, one earlier conflict per waiter and reverse subscriptions.
 * The predicate must be pure, total, symmetric and fast. A scan may read a key after release.
 */
class LazyVertexGraphMutex<E>(private val symmetricRelation: (E, E) -> Boolean) : Mutex<E> {
    private companion object {
        const val PAGE_SIZE = 8
    }

    private sealed interface Slot<out E>
    private object Retired : Slot<Nothing>

    private class Page<E>(previous: Page<E>?) {
        val slots = AtomicReferenceArray<Slot<E>?>(PAGE_SIZE)
        val retired = AtomicInteger()
        private val older = AtomicReference(previous)

        // A retired page never receives new registrations. Only shorten links over empty pages.
        fun previous(): Page<E>? {
            while (true) {
                val page = older.get() ?: return null
                if (page.retired.get() != PAGE_SIZE) return page
                older.compareAndSet(page, page.older.get())
            }
        }
    }

    private sealed interface State<out E>
    private object Registering : State<Nothing>
    private object Held : State<Nothing>
    private object Removed : State<Nothing>
    private class Waiting<E>(
        val parent: Vertex<E>,
        val continuation: CancellableContinuation<Lock>,
    ) : State<E>

    private class Link<E>(val child: Vertex<E>, val edge: Waiting<E>, val next: Link<E>?)

    private class Vertex<E>(
        private val graph: LazyVertexGraphMutex<E>,
        val element: E,
        val page: Page<E>,
        val index: Int,
        initial: State<E>,
    ) : Slot<E>, Lock {
        val state = AtomicReference(initial)
        val children = AtomicReference<Link<E>?>(null)

        override fun release() = graph.remove(this)

        // Rare cancellation path. Copy the prefix, keeping concurrent readers' snapshots intact.
        fun unsubscribe(edge: Waiting<E>) {
            while (true) {
                val old = children.get() ?: return
                var current = old
                var prefix: ArrayList<Link<E>>? = null
                while (current.edge !== edge) {
                    if (prefix == null) prefix = ArrayList()
                    prefix.add(current)
                    current = current.next ?: return
                }
                var head = current.next
                if (prefix != null) for (i in prefix.lastIndex downTo 0) {
                    val link = prefix[i]
                    head = Link(link.child, link.edge, head)
                }
                if (children.compareAndSet(old, head)) return
            }
        }
    }

    private val newest = AtomicReference(Page<E>(null))

    // Slots move from null to a unique vertex to Retired. Winning the publication CAS
    // proves no other admission extended the prefix after we picked this empty slot.
    private fun publish(element: E, initial: State<E>): Vertex<E>? {
        retry@ while (true) {
            val page = newest.get()
            for (i in 0 until PAGE_SIZE) {
                if (page.slots.get(i) != null) continue
                if (initial === Held && conflict(element, page, i) != null) return null
                val request = Vertex(this, element, page, i, initial)
                if (page.slots.compareAndSet(i, null, request)) return request
                continue@retry
            }
            newest.compareAndSet(page, Page(if (page.retired.get() == PAGE_SIZE) page.previous() else page))
        }
    }

    private fun conflict(element: E, start: Page<E>, end: Int): Vertex<E>? {
        var page = start
        var limit = end
        while (true) {
            for (i in limit - 1 downTo 0) {
                val other = page.slots.get(i)
                if (other is Vertex && other.state.get() !== Removed &&
                    symmetricRelation(element, other.element)) return other
            }
            page = page.previous() ?: return null
            limit = PAGE_SIZE
        }
    }

    override fun tryLockingBy(element: E): Lock? = publish(element, Held)

    override suspend fun awaitLockBy(element: E): Lock = suspendCancellableCoroutine { continuation ->
        val v = checkNotNull(publish(element, Registering))
        continuation.invokeOnCancellation { v.release() }
        advance(v, Registering, v, continuation)
    }

    // Only the winner of the exact state CAS installs the next reverse edge or resumes.
    private fun advance(
        v: Vertex<E>, expected: State<E>, cursor: Vertex<E>, continuation: CancellableContinuation<Lock>,
    ) {
        var state = expected
        var before = cursor
        while (v.state.get() === state) {
            val parent = try {
                conflict(v.element, before.page, before.index)
            } catch (failure: Throwable) {
                if (v.state.compareAndSet(state, Held)) {
                    v.release()
                    continuation.resumeWithException(failure)
                }
                return
            }
            if (parent == null) {
                if (v.state.compareAndSet(state, Held)) continuation.resume(v)
                return
            }
            val edge = Waiting(parent, continuation)
            if (!v.state.compareAndSet(state, edge)) return

            // Publish before rechecking both endpoints. A missed removal is repaired here.
            while (true) {
                val head = parent.children.get()
                if (v.state.get() !== edge) return
                if (parent.state.get() === Removed) break
                if (!parent.children.compareAndSet(head, Link(v, edge, head))) continue
                if (v.state.get() === edge && parent.state.get() !== Removed) return
                parent.unsubscribe(edge)
                break
            }
            state = edge
            before = parent
        }
    }

    private fun remove(v: Vertex<E>) {
        val old = v.state.getAndSet(Removed)
        if (v.page.slots.compareAndSet(v.index, v, Retired) && v.page.retired.incrementAndGet() == PAGE_SIZE) {
            v.page.previous()
            newest.get().previous()
        }
        if (old is Waiting) old.parent.unsubscribe(old)

        // Keep the list visible while transferring, so a repeated release can help.
        val head = v.children.get() ?: return
        if (head.next == null) {
            advance(head.child, head.edge, v, head.edge.continuation)
        } else {
            // Visit older subscriptions first, including with an unconfined dispatcher.
            val links = ArrayList<Link<E>>()
            var link: Link<E>? = head
            while (link != null) {
                links.add(link)
                link = link.next
            }
            for (i in links.lastIndex downTo 0) {
                val child = links[i]
                advance(child.child, child.edge, v, child.edge.continuation)
            }
        }
        v.children.set(null)
    }

    internal fun holdsOnly(lock: Lock): Boolean {
        var found = false
        var page = newest.get()
        while (true) {
            for (i in 0 until PAGE_SIZE) {
                val v = page.slots.get(i)
                if (v !is Vertex) continue
                if (v !== lock || v.state.get() !== Held || v.children.get() != null) return false
                found = true
            }
            page = page.previous() ?: return found
        }
    }
}
