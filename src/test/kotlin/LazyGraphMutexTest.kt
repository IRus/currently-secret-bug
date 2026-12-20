import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LazyGraphMutexTest : GraphMutexContractTest() {
    override fun <T> create(relation: (T, T) -> Boolean) = LazyGraphMutex(relation)

    @Test
    fun transferContinuesPastTheOldBlocker() = runBlocking {
        val visited = mutableListOf<Int>()
        val graph = create<Int> { a, b ->
            if (a == 3) visited.add(b)
            a and b != 0
        }
        val left = graph.awaitLockBy(1)
        val oldGap = graph.awaitLockBy(16)
        val right = graph.awaitLockBy(2)
        val newGap = graph.awaitLockBy(4)
        val both = async(Dispatchers.Unconfined, start = UNDISPATCHED) { graph.awaitLockBy(3) }
        assertEquals(listOf(4, 2), visited)
        val newer = graph.awaitLockBy(8)
        right.release()
        assertFalse(both.isCompleted)
        assertEquals(listOf(4, 2, 16, 1), visited)
        left.release()
        assertTrue(both.isCompleted)
        assertEquals(listOf(4, 2, 16, 1), visited)
        both.await().release()
        newer.release()
        newGap.release()
        oldGap.release()
    }

    @Test
    fun cancellingMiddleSiblingAndThenParentSplitsTheWaiters() = runBlocking {
        val owner = mutex.awaitLockBy(1)
        fun request(mask: Int) = async(Dispatchers.Unconfined, start = UNDISPATCHED) { mutex.awaitLockBy(mask) }
        val parent = request(7)
        val left = request(1)
        val middle = request(2)
        val right = request(4)
        val replacement = request(2)
        middle.cancelAndJoin()
        assertFalse(replacement.isCompleted)
        parent.cancelAndJoin()
        assertFalse(left.isCompleted)
        assertTrue(replacement.isCompleted)
        assertTrue(right.isCompleted)
        replacement.await().release()
        right.await().release()
        owner.release()
        assertTrue(left.isCompleted)
        left.await().release()
        assertNotNull(mutex.tryLockingBy(7)).release()
    }

    @Test
    fun failedTransferReleasesItsDependents() = runBlocking {
        supervisorScope {
            val graph = create<Int> { a, b ->
                if (a or b == 7) error("predicate")
                a and b != 0
            }
            val first = graph.awaitLockBy(1)
            val second = graph.awaitLockBy(4)
            val failing = async(start = UNDISPATCHED) { graph.awaitLockBy(6) }
            val dependent = async(start = UNDISPATCHED) { graph.awaitLockBy(2) }
            second.release()
            withTimeout(1_000) {
                val failure = assertFailsWith<IllegalStateException> { failing.await() }
                assertEquals("predicate", failure.message)
                dependent.await().release()
            }
            assertTrue(graph.holdsOnly(first))
            first.release()
        }
    }
}
