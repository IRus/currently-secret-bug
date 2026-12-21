import java.lang.invoke.MethodHandles
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal sealed interface Phase<out E>
internal object Registering : Phase<Nothing>
internal object Held : Phase<Nothing>
internal object Removed : Phase<Nothing>
internal class Waiting<E>(val owner: Request<E>) : Phase<E>
internal class Subscription<E>(
    val child: Request<E>,
    val edge: Waiting<E>,
    val continuation: CancellableContinuation<Lock>,
    val next: Subscription<E>?,
)

// The list node already has a superclass. Keep the two CAS fields on each concrete
// request instead of allocating two atomic wrappers per successful try.
internal class RequestFields(type: Class<*>) {
    private val lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
    private val phase = lookup.findVarHandle(type, "phase", Phase::class.java)
    private val children = lookup.findVarHandle(type, "children", Subscription::class.java)

    fun <E> transition(v: Request<E>, from: Phase<E>, to: Phase<E>) = phase.compareAndSet(v, from, to)
    fun <E> update(v: Request<E>, from: Subscription<E>?, to: Subscription<E>?) = children.compareAndSet(v, from, to)

    @Suppress("UNCHECKED_CAST")
    fun <E> finish(v: Request<E>) = phase.getAndSet(v, Removed) as Phase<E>
}

internal interface Request<E> : Lock {
    val element: E
    val phase: Phase<E>
    var children: Subscription<E>?
    val fields: RequestFields
    fun earlierConflict(key: E): Request<E>?
    fun unlink()

    override fun release() {
        val old = fields.finish(this)
        unlink()
        if (old is Waiting) old.owner.unsubscribe(old)
        // Keep the snapshot visible until handoff completes. A second release can help.
        val head = children ?: return
        if (head.next == null) {
            advance(head.child, head.edge, this, head.continuation)
        } else {
            val siblings = ArrayList<Subscription<E>>()
            var item: Subscription<E>? = head
            while (item != null) {
                siblings.add(item)
                item = item.next
            }
            for (i in siblings.lastIndex downTo 0) {
                val s = siblings[i]
                advance(s.child, s.edge, this, s.continuation)
            }
        }
        children = null
    }
}

private fun <E> Request<E>.unsubscribe(edge: Waiting<E>) {
    while (true) {
        val old = children ?: return
        var item = old
        var prefix: ArrayList<Subscription<E>>? = null
        while (item.edge !== edge) {
            if (prefix == null) prefix = ArrayList()
            prefix.add(item)
            item = item.next ?: return
        }
        var rest = item.next
        if (prefix != null) for (i in prefix.lastIndex downTo 0) {
            val s = prefix[i]
            rest = Subscription(s.child, s.edge, s.continuation, rest)
        }
        if (fields.update(this, old, rest)) return
    }
}

internal suspend inline fun <E> awaitRequest(crossinline register: () -> Request<E>): Lock =
    suspendCancellableCoroutine { continuation ->
        val v = register()
        continuation.invokeOnCancellation { v.release() }
        advance(v, Registering, v, continuation)
    }

// Every cursor moves toward older requests. Only the CAS winner can resume the
// continuation or install a replacement edge. Cancellation owns the Removed state.
internal fun <E> advance(
    v: Request<E>, expected: Phase<E>, cursor: Request<E>, continuation: CancellableContinuation<Lock>,
) {
    var state = expected
    var before = cursor
    while (v.phase === state) {
        val owner = try {
            before.earlierConflict(v.element)
        } catch (failure: Throwable) {
            if (v.fields.transition(v, state, Held)) {
                v.release()
                continuation.resumeWithException(failure)
            }
            return
        }
        if (owner == null) {
            if (v.fields.transition(v, state, Held)) continuation.resume(v)
            return
        }
        val edge = Waiting(owner)
        if (!v.fields.transition(v, state, edge)) return
        // Recheck both endpoints after publication to cover a missed release.
        while (true) {
            val head = owner.children
            if (v.phase !== edge) return
            if (owner.phase === Removed) break
            if (!owner.fields.update(owner, head, Subscription(v, edge, continuation, head))) continue
            if (v.phase === edge && owner.phase !== Removed) return
            owner.unsubscribe(edge)
            break
        }
        state = edge
        before = owner
    }
}
