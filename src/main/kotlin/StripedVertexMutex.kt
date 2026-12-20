import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reusable independent slots for try, append-only pages for await and one edge per waiter.
 * The predicate must be pure, total, symmetric and fast. A scan may read a key after release.
 */
class StripedVertexMutex<E>(private val symmetricRelation: (E, E) -> Boolean) : Mutex<E> {
    private companion object {
        const val PAGE_SIZE = 8
        // Keep writes to neighbouring slots apart (128 bytes with compressed references).
        const val STRIDE = 32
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

    private class Bank<E>(val base: Long) {
        private val slots = AtomicReferenceArray<Vertex<E>?>(PAGE_SIZE * STRIDE)
        operator fun get(i: Int) = slots.get(i * STRIDE)
        fun put(i: Int, v: Vertex<E>) = slots.compareAndSet(i * STRIDE, null, v)
        fun clear(i: Int, v: Vertex<E>) = slots.compareAndSet(i * STRIDE, v, null)
        val next = AtomicReference<Bank<E>?>(null)
    }

    private sealed interface State<out E>
    private object Claiming : State<Nothing>
    private object Retry : State<Nothing>
    private object Rejected : State<Nothing>
    private class Failed(val cause: Throwable) : State<Nothing>
    private object Registering : State<Nothing>
    private object Held : State<Nothing>
    private object Removed : State<Nothing>
    private class Waiting<E>(
        val parent: Vertex<E>,
        val continuation: CancellableContinuation<Lock>,
    ) : State<E>

    private class Link<E>(val child: Vertex<E>, val edge: Waiting<E>, val next: Link<E>?)

    private class Vertex<E>(
        private val graph: StripedVertexMutex<E>,
        val element: E,
        val page: Page<E>,
        val index: Int,
        initial: State<E>,
        val bank: Bank<E>? = null,
    ) : Slot<E>, Lock {
        // For try, (page, index) is the observed queue end. The slot is set before publication.
        var slot = 0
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

    private val first = Bank<E>(0)

    private fun Page<E>.end(): Int {
        if (slots.get(PAGE_SIZE - 1) != null) return PAGE_SIZE
        for (i in 0 until PAGE_SIZE) if (slots.get(i) == null) return i
        return PAGE_SIZE
    }

    private fun enqueue(element: E): Vertex<E> {
        while (true) {
            val page = newest.get()
            val index = page.end()
            if (index == PAGE_SIZE) {
                val previous = if (page.retired.get() == PAGE_SIZE) page.previous() else page
                newest.compareAndSet(page, Page(previous))
            } else {
                val v = Vertex(this, element, page, index, Registering)
                if (page.slots.compareAndSet(index, null, v)) return v
            }
        }
    }

    // Only the starting offset depends on the thread. A lock may be released on any thread.
    private fun reserve(element: E, page: Page<E>, end: Int): Vertex<E> {
        val start = Thread.currentThread().id.toInt() and (PAGE_SIZE - 1)
        var bank = first
        while (true) {
            var candidate: Vertex<E>? = null
            for (offset in 0 until PAGE_SIZE) {
                val slot = (start + offset) and (PAGE_SIZE - 1)
                if (bank[slot] != null) continue
                if (candidate == null) candidate = Vertex(this, element, page, end, Claiming, bank)
                candidate.slot = slot
                if (bank.put(slot, candidate)) return candidate
            }
            bank = bank.next.get() ?: Bank<E>(bank.base + PAGE_SIZE).let {
                bank.next.compareAndExchange(null, it) ?: it
            }
        }
    }

    // A formerly empty queue slot cannot be empty again. A full page cannot become newest again.
    private fun unchanged(v: Vertex<E>): Boolean =
        if (v.index == PAGE_SIZE) newest.get() === v.page else v.page.slots.get(v.index) == null

    // Help lower numbered claims first. A higher numbered tentative claim can be revoked,
    // but only an actual owner justifies a rejection. No thread waits for a stalled claimant.
    private fun decide(root: Vertex<E>): State<E> {
        var v = root
        retry@ while (true) {
            val state = v.state.get()
            if (state !== Claiming) {
                if (v === root) {
                    if (state !== Held) v.bank!!.clear(v.slot, v)
                    return state
                }
                v = root
                continue
            }
            val own = v.bank!!
            var bank = first
            val decision = try {
                var result: State<E>? = null
                scan@ while (true) {
                    for (i in 0 until PAGE_SIZE) {
                        val other = bank[i] ?: continue
                        if (other === v || !symmetricRelation(v.element, other.element)) continue
                        var seen = other.state.get()
                        if (seen === Claiming) {
                            if (bank.base + i < own.base + v.slot) {
                                v = other
                                continue@retry
                            }
                            seen = other.state.compareAndExchange(Claiming, Retry)
                            if (seen === Claiming) bank.clear(i, other)
                        }
                        if (seen === Held) {
                            result = Rejected
                            break@scan
                        }
                    }
                    bank = bank.next.get() ?: break
                }
                result ?: if (unchanged(v)) Held else Retry
            } catch (failure: Throwable) {
                Failed(failure)
            }
            if (v.state.compareAndSet(Claiming, decision)) {
                if (decision !== Held) own.clear(v.slot, v)
                if (v === root) return decision
            }
            v = root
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

    override fun tryLockingBy(element: E): Lock? {
        while (true) {
            val page = newest.get()
            val end = page.end()
            if (conflict(element, page, end) != null) return null
            val v = reserve(element, page, end)
            when (val decision = decide(v)) {
                Held -> return v
                Rejected -> return null
                Retry -> continue
                is Failed -> throw decision.cause
                else -> error("Unresolved claim")
            }
        }
    }

    override suspend fun awaitLockBy(element: E): Lock = suspendCancellableCoroutine { continuation ->
        val v = enqueue(element)
        continuation.invokeOnCancellation { v.release() }
        advance(v, Registering, v, continuation)
    }

    // Search older waiters before fast owners. A conflicting try published after this
    // waiter cannot validate its queue cut. Thus previously checked slots stay safe to skip.
    private fun predecessor(element: E, before: Vertex<E>): Vertex<E>? {
        if (before.bank == null) conflict(element, before.page, before.index)?.let { return it }
        var bank = before.bank ?: first
        var start = if (before.bank == null) 0 else before.slot + 1
        while (true) {
            for (i in start until PAGE_SIZE) {
                val other = bank[i] ?: continue
                if (!symmetricRelation(element, other.element)) continue
                when (other.state.compareAndExchange(Claiming, Retry)) {
                    Held -> return other
                    Claiming -> bank.clear(i, other)
                    else -> Unit
                }
            }
            bank = bank.next.get() ?: return null
            start = 0
        }
    }

    // Only the winner of the exact state CAS installs the next reverse edge or resumes.
    private fun advance(
        v: Vertex<E>, expected: State<E>, cursor: Vertex<E>, continuation: CancellableContinuation<Lock>,
    ) {
        var state = expected
        var before = cursor
        while (v.state.get() === state) {
            val parent = try {
                predecessor(v.element, before)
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
        if (v.bank != null) {
            v.bank.clear(v.slot, v)
        } else if (v.page.slots.compareAndSet(v.index, v, Retired) &&
            v.page.retired.incrementAndGet() == PAGE_SIZE) {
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
        var bank = first
        while (true) {
            for (i in 0 until PAGE_SIZE) {
                val v = bank[i] ?: continue
                if (v !== lock || v.state.get() !== Held || v.children.get() != null) return false
                found = true
            }
            bank = bank.next.get() ?: break
        }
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
