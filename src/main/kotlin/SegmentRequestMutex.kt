import java.util.concurrent.atomic.AtomicReference

/** The conflict predicate must be pure, total, symmetric and stable. */
class SegmentRequestMutex<E>(private val conflicts: (E, E) -> Boolean) : Mutex<E> {
    private companion object { const val SIZE = 32 }
    private sealed interface Slot<out E>
    private object Retired : Slot<Nothing>
    private val tail = AtomicReference(CoroutineInternals.Page<Slot<E>>(0, null, SIZE))

    private class Node<E>(
        private val graph: SegmentRequestMutex<E>,
        override val element: E,
        val page: CoroutineInternals.Page<Slot<E>>,
        val index: Int,
        initial: Phase<E>,
    ) : Slot<E>, Request<E> {
        private companion object { val handles = RequestFields(Node::class.java) }
        override val fields get() = handles
        @Volatile override var phase = initial
            private set
        @Volatile override var children: Subscription<E>? = null
        override fun earlierConflict(key: E) = graph.conflict(key, page, index)
        override fun unlink() {
            if (page.slots.compareAndSet(index, this, Retired)) page.clean(index, Retired)
        }
    }

    private fun conflict(
        key: E, start: CoroutineInternals.Page<Slot<E>>, end: Int, checked: Long = -1, checkedEnd: Int = 0,
    ): Request<E>? {
        var page = start
        var limit = end
        while (true) {
            if (page.id < checked) return null
            val stop = if (page.id == checked) maxOf(checkedEnd, page.start()) else page.start()
            for (i in limit - 1 downTo stop) {
                val other = page.slots.get(i)
                if (other is Node && other.phase !== Removed && conflicts(key, other.element)) return other
            }
            if (page.id == checked) return null
            page = page.older() ?: return null
            limit = SIZE
        }
    }

    // Slots are one-shot. The first null is the publication boundary. A ticket
    // alone would let a stalled, unpublished waiter be overtaken by a later try.
    private fun publish(key: E, initial: Phase<E>): Node<E>? {
        var checked = -1L
        var checkedEnd = 0
        while (true) {
            val page = tail.get()
            val end = page.end()
            if (initial === Held) {
                if (conflict(key, page, end, checked, checkedEnd) != null) return null
                checked = page.id
                checkedEnd = end
            }
            if (end == SIZE) {
                // Check before allocating a successor for a request that may fail.
                page.advance(tail)
            } else {
                val node = Node(this, key, page, end, initial)
                if (page.publish(end, node)) return node
            }
        }
    }

    override fun tryLockingBy(element: E): Lock? = publish(element, Held)

    override suspend fun awaitLockBy(element: E): Lock = awaitRequest {
        checkNotNull(publish(element, Registering))
    }

    internal fun segmentCount(): Int = generateSequence(tail.get()) { it.older() }.count()

    internal fun holdsOnly(lock: Lock): Boolean {
        var found = false
        var page = tail.get()
        while (true) {
            for (i in 0 until SIZE) {
                val v = page.slots.get(i)
                if (v !is Node) continue
                if (v !== lock || found || v.phase !== Held || v.children != null) return false
                found = true
            }
            page = page.older() ?: return found
        }
    }
}
