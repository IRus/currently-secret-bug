import java.util.concurrent.atomic.*;
import kotlin.coroutines.CoroutineContext;
import kotlinx.coroutines.internal.*;

// Experimental JVM bridge to the internal APIs of kotlinx.coroutines 1.11.0.
final class CoroutineInternals {
    static boolean append(LockFreeLinkedListNode tail, LockFreeLinkedListNode node, LockFreeLinkedListHead head) {
        return tail.addNext(node, head);
    }

    static final class Page<T> extends Segment<Page<T>> {
        final AtomicReferenceArray<T> slots;
        // Hints only advance across published or permanently retired cells.
        // A stale write can repeat work but cannot skip an active request.
        private volatile int published;
        private volatile int retired;

        Page(long id, Page<T> prev, int size) {
            super(id, prev, prev == null ? 1 : 0);
            slots = new AtomicReferenceArray<>(size);
        }
        public int getNumberOfSlots() { return slots.length(); }
        public void onCancellation(int index, Throwable cause, CoroutineContext context) {
            throw new AssertionError("Cancellation is registered on the request");
        }
        Page<T> older() { return getPrev(); }
        int end() {
            int i = published;
            while (i < slots.length() && slots.get(i) != null) i++;
            return i;
        }
        boolean publish(int index, T value) {
            if (!slots.compareAndSet(index, null, value)) return false;
            published = index + 1;
            return true;
        }
        int start() { return retired; }
        void clean(int index, T marker) {
            if (index == retired) {
                int i = index + 1;
                while (i < slots.length() && slots.get(i) == marker) i++;
                retired = i;
            }
            onSlotCleaned();
        }
        void advance(AtomicReference<Page<T>> tail) {
            Page<T> next = getNext();
            if (next == null) {
                Page<T> candidate = new Page<>(id + 1, this, slots.length());
                next = trySetNext(candidate) ? candidate : getNext();
            }
            if (!next.tryIncPointers$kotlinx_coroutines_core()) return;
            Page<T> unpin = tail.compareAndSet(this, next) ? this : next;
            if (unpin.decPointers$kotlinx_coroutines_core()) unpin.remove();
        }
    }
}
