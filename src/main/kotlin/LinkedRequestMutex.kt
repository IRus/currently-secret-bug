@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

import kotlinx.coroutines.internal.LockFreeLinkedListHead
import kotlinx.coroutines.internal.LockFreeLinkedListNode

/** The conflict predicate must be pure, total, symmetric and stable. */
class LinkedRequestMutex<E>(private val conflicts: (E, E) -> Boolean) : Mutex<E> {
    private val head = LockFreeLinkedListHead()

    private class Node<E>(
        private val graph: LinkedRequestMutex<E>,
        override val element: E,
        initial: Phase<E>,
    ) : LockFreeLinkedListNode(), Request<E> {
        private companion object { val handles = RequestFields(Node::class.java) }
        override val fields get() = handles
        @Volatile override var phase = initial
            private set
        @Volatile override var children: Subscription<E>? = null
        override fun earlierConflict(key: E) = graph.conflict(key, prevNode)
        override fun unlink() { remove() }
    }

    // Only the tail grows. Backward traversal may encounter obsolete nodes, but
    // no new owner can enter the prefix. The tail.next CAS validates the cut.
    @Suppress("UNCHECKED_CAST")
    private fun conflict(key: E, start: LockFreeLinkedListNode, checked: LockFreeLinkedListNode = head): Request<E>? {
        var current = start
        while (current !== head && current !== checked) {
            val other = current as Node<E>
            if (other.phase !== Removed && conflicts(key, other.element)) return other
            current = other.prevNode
        }
        return null
    }

    override fun tryLockingBy(element: E): Lock? {
        var checked: LockFreeLinkedListNode = head
        var candidate: Node<E>? = null
        while (true) {
            val tail = head.prevNode
            if (conflict(element, tail, checked) != null) return null
            if (candidate == null) candidate = Node(this, element, Held)
            if (CoroutineInternals.append(tail, candidate, head)) return candidate
            // Unpublished candidate. Its links are reset before the next CAS.
            checked = tail
        }
    }

    override suspend fun awaitLockBy(element: E): Lock = awaitRequest {
        Node(this, element, Registering).also { check(head.addLast(it, 0)) }
    }

    internal fun holdsOnly(lock: Lock): Boolean {
        val node = head.nextNode
        return node === lock && node is Node<*> && node.nextNode === head &&
            node.phase === Held && node.children == null
    }
}
