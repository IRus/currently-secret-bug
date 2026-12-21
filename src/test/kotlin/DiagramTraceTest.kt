import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class DiagramTraceTest {
    internal data class Op(val name: String, val id: String, val mask: Int = 0)
    private fun take(id: String, mask: Int) = Op("try", id, mask)
    private fun waitFor(id: String, mask: Int) = Op("await", id, mask)
    private fun release(id: String) = Op("release", id)

    private val a = take("A", 1)
    private val b = take("B", 2)
    private val scenarios = listOf(
        listOf(a, b, take("C", 4), waitFor("D", 3), release("B"), take("E", 2), release("A")),
        listOf(a, waitFor("B", 3), take("C", 2), waitFor("C", 2), Op("cancel", "B")),
        listOf(take("A", 3), waitFor("B", 1), waitFor("C", 2), release("A"), take("D", 4), release("A")),
        listOf(a, b, waitFor("C", 3), release("B"), release("A")),
        listOf(a, take("B", 6), take("C", 8), waitFor("D", 3), waitFor("E", 4), release("B"), release("A")),
        listOf(waitFor("A", 1), b, take("C", 4), waitFor("D", 3), release("A"),
            take("E", 1), release("B"), release("D"), take("E", 1)),
        listOf(a, b, take("C", 2), take("D", 2), take("E", 1), take("F", 2), take("G", 4), take("H", 8)),
    )

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    @Test
    fun registrationChecksForOneAndEightKeys() = runBlocking {
        var checks = 0
        val relation = { a: Int, b: Int ->
            checks++
            a and b != 0
        }
        suspend fun trace(mutex: Mutex<Int>, keys: Int, lastChecks: Int, rows: Int? = null) {
            val tickets = List(1024) { i ->
                checks = 0
                async(start = UNDISPATCHED) { mutex.tryOrAwaitLockBy(1 shl (i % keys)) }
            }
            assertEquals(lastChecks, checks)
            assertEquals(keys, tickets.count { it.isCompleted })
            if (mutex is GraphMutex<*>) {
                assertEquals(rows, (mutex.field("rows") as List<*>).size)
            }
            withTimeout(5_000) { tickets.forEach { it.await().release() } }
        }
        trace(MyMutex(relation), keys = 1, lastChecks = 2)
        trace(GraphMutex(relation), keys = 1, lastChecks = 2, rows = 0)
        trace(MyMutex(relation), keys = 8, lastChecks = 16)
        trace(GraphMutex(relation), keys = 8, lastChecks = 1031, rows = 1016)
        trace(LazyGraphMutex(relation), keys = 1, lastChecks = 2)
        trace(LazyGraphMutex(relation), keys = 8, lastChecks = 16)
        trace(LazyVertexGraphMutex(relation), keys = 1, lastChecks = 2)
        trace(StripedVertexMutex(relation), keys = 1, lastChecks = 2)
        trace(LinkedRequestMutex(relation), keys = 1, lastChecks = 2)
        trace(SegmentRequestMutex(relation), keys = 1, lastChecks = 2)
        trace(LazyVertexGraphMutex(relation), keys = 8, lastChecks = 16)
        trace(StripedVertexMutex(relation), keys = 8, lastChecks = 16)
        trace(LinkedRequestMutex(relation), keys = 8, lastChecks = 16)
        trace(SegmentRequestMutex(relation), keys = 8, lastChecks = 16)
    }

    @Test
    fun fanOutDefersScanningTheCompatiblePrefixUntilRelease() = runBlocking {
        var checks = 0
        val relation = { a: Int, b: Int ->
            checks++
            a == b || (a == -1 && b >= 32) || (b == -1 && a >= 32)
        }
        suspend fun trace(mutex: Mutex<Int>, expected: Int) {
            val prefix = List(32) { mutex.awaitLockBy(it) }
            val gate = mutex.awaitLockBy(-1)
            val children = List(32) { i ->
                async(start = UNDISPATCHED) { mutex.awaitLockBy(32 + i) }
            }
            checks = 0
            gate.release()
            assertEquals(expected, checks)
            withTimeout(1_000) { children.forEach { it.await().release() } }
            prefix.forEach(Lock::release)
        }
        trace(GraphMutex(relation), expected = 32)
        trace(LazyGraphMutex(relation), expected = 32 * 32)
        trace(LazyVertexGraphMutex(relation), expected = 32 * 32)
        trace(StripedVertexMutex(relation), expected = 32 * 32)
        trace(LinkedRequestMutex(relation), expected = 32 * 32)
        trace(SegmentRequestMutex(relation), expected = 32 * 32)
    }

    @Test
    fun pageMatchesAllImplementations() = checkBattleTraces(scenarios)
}
