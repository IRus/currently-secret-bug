import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.invoke.MethodHandles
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

    private sealed interface Probe<out E>
    private class ScanOccupied : Probe<Nothing> {
        // Only this worker samples its outcomes. Other workers need no shared writes.
        val observer = Thread.currentThread().id
        var lastSucceeded = false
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
    ) : Slot<E>, Probe<E>, Lock {
        private companion object {
            private val STATE = MethodHandles.lookup().findVarHandle(Vertex::class.java, "state", State::class.java)
            private val CHILDREN = MethodHandles.lookup().findVarHandle(Vertex::class.java, "children", Link::class.java)
        }

        // For try, (page, index) is the observed queue end. The slot is set before publication.
        var slot = 0
        @Volatile var state = initial
            private set
        @Volatile var children: Link<E>? = null

        fun transition(expected: State<E>, update: State<E>) = STATE.compareAndSet(this, expected, update)
        fun updateChildren(expected: Link<E>?, update: Link<E>?) = CHILDREN.compareAndSet(this, expected, update)
        fun revoke() = STATE.compareAndExchange(this, Claiming, Retry) as State<*>

        @Suppress("UNCHECKED_CAST") // Every state written to this vertex has the same E.
        fun markRemoved() = STATE.getAndSet(this, Removed) as State<E>

        override fun release() = graph.remove(this)

        // Rare cancellation path. Copy the prefix, keeping concurrent readers' snapshots intact.
        fun unsubscribe(edge: Waiting<E>) {
            while (true) {
                val old = children ?: return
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
                if (updateChildren(old, head)) return
            }
        }
    }

    private val newest = AtomicReference(Page<E>(null))

    private val first = Bank<E>(0)

    // One repeated blocker is a direct lookup. Different blockers justify checking the
    // occupied slots that reserve already visits. Races may lose a hint, never a lock.
    @Volatile private var probe: Probe<E>? = null

    private fun remember(owner: Vertex<E>) {
        val previous = probe
        if (previous === owner) return
        if (previous is Vertex) {
            probe = ScanOccupied()
            return
        }
        probe = owner
        // Either remove sees the hint or this read observes the removal.
        if (owner.state !== Held) probe = null
    }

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
    private fun reserve(
        element: E, page: Page<E>, end: Int, start: Int, scan: Boolean, checked: Vertex<E>?,
    ): Vertex<E>? {
        var bank = first
        while (true) {
            var candidate: Vertex<E>? = null
            for (offset in 0 until PAGE_SIZE) {
                val slot = (start + offset) and (PAGE_SIZE - 1)
                val owner = bank[slot]
                if (owner != null) {
                    if (scan && owner !== checked && owner.state === Held &&
                        symmetricRelation(element, owner.element)) return null
                    continue
                }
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
    private fun decide(root: Vertex<E>, checked: Vertex<E>?): State<E> {
        var v = root
        retry@ while (true) {
            val state = v.state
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
                        // Only the root checked this exact vertex. Helpers and slot replacements must compare.
                        if (other === v || (other === checked && v === root)) continue
                        if (!symmetricRelation(v.element, other.element)) continue
                        var seen: State<*> = other.state
                        if (seen === Claiming) {
                            if (bank.base + i < own.base + v.slot) {
                                v = other
                                continue@retry
                            }
                            seen = other.revoke()
                            if (seen === Claiming) bank.clear(i, other)
                        }
                        if (seen === Held) {
                            remember(other)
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
            if (v.transition(Claiming, decision)) {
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
                if (other is Vertex && other.state !== Removed &&
                    symmetricRelation(element, other.element)) return other
            }
            page = page.previous() ?: return null
            limit = PAGE_SIZE
        }
    }

    override fun tryLockingBy(element: E): Lock? {
        val current = probe
        val hint = if (current is Vertex && current.state === Held) current else null
        // The Held read witnesses a conflict. A miss cannot authorize a grant.
        if (hint != null && symmetricRelation(element, hint.element)) return null
        val lock = tryPublish(element, hint, current is ScanOccupied)
        if (current is ScanOccupied && current.observer == Thread.currentThread().id) {
            // Alternating hits and misses benefit from the scan. Drop it after two successes.
            if (lock != null && current.lastSucceeded && probe === current) probe = null
            current.lastSucceeded = lock != null
        }
        return lock
    }

    private fun tryPublish(element: E, hint: Vertex<E>?, scan: Boolean): Lock? {
        val start = Thread.currentThread().id.toInt() and (PAGE_SIZE - 1)
        while (true) {
            val page = newest.get()
            val end = page.end()
            if (conflict(element, page, end) != null) return null
            val checked = hint ?: first[start]?.takeIf { it.state === Held }
            if (hint == null && checked != null && symmetricRelation(element, checked.element)) {
                if (!scan) remember(checked)
                return null
            }
            val v = reserve(element, page, end, start, scan, checked) ?: return null
            when (val decision = decide(v, checked)) {
                Held -> return v
                Rejected -> return null
                Retry -> continue
                is Failed -> throw decision.cause
                else -> error("Unresolved claim")
            }
        }
    }

    override suspend fun awaitLockBy(element: E): Lock = suspendCancellableCoroutine { continuation ->
        // Once requests queue up, prefer the existing newest-first queue scan.
        if (probe != null) probe = null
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
                when (other.revoke()) {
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
        while (v.state === state) {
            val parent = try {
                predecessor(v.element, before)
            } catch (failure: Throwable) {
                if (v.transition(state, Held)) {
                    v.release()
                    continuation.resumeWithException(failure)
                }
                return
            }
            if (parent == null) {
                if (v.transition(state, Held)) continuation.resume(v)
                return
            }
            val edge = Waiting(parent, continuation)
            if (!v.transition(state, edge)) return

            // Publish before rechecking both endpoints. A missed removal is repaired here.
            while (true) {
                val head = parent.children
                if (v.state !== edge) return
                if (parent.state === Removed) break
                if (!parent.updateChildren(head, Link(v, edge, head))) continue
                if (v.state === edge && parent.state !== Removed) return
                parent.unsubscribe(edge)
                break
            }
            state = edge
            before = parent
        }
    }

    private fun remove(v: Vertex<E>) {
        val old = v.markRemoved()
        if (v.bank != null) {
            // A replacement may occupy the same prefix. Forget the key but still probe that prefix.
            if (probe === v) probe = ScanOccupied()
            v.bank.clear(v.slot, v)
        } else if (v.page.slots.compareAndSet(v.index, v, Retired) &&
            v.page.retired.incrementAndGet() == PAGE_SIZE) {
            v.page.previous()
            newest.get().previous()
        }
        if (old is Waiting) old.parent.unsubscribe(old)

        // Keep the list visible while transferring, so a repeated release can help.
        val head = v.children ?: return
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
        v.children = null
    }

    internal fun holdsOnly(lock: Lock): Boolean {
        val cached = probe
        if (cached is Vertex && cached !== lock) return false
        var found = false
        var bank = first
        while (true) {
            for (i in 0 until PAGE_SIZE) {
                val v = bank[i] ?: continue
                if (v !== lock || v.state !== Held || v.children != null) return false
                found = true
            }
            bank = bank.next.get() ?: break
        }
        var page = newest.get()
        while (true) {
            for (i in 0 until PAGE_SIZE) {
                val v = page.slots.get(i)
                if (v !is Vertex) continue
                if (v !== lock || v.state !== Held || v.children != null) return false
                found = true
            }
            page = page.previous() ?: return found
        }
    }
}
