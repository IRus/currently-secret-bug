@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.BitSet
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals

/** Serial operations with inline resumption. Inspect private fields only while both mutexes are idle. */
class DiagramTraceTest {
    private data class Key(val id: String, val mask: Int)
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
    )

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun BitSet.slots() = stream().toArray().joinToString(",", "[", "]")

    // Verify the two fixed registration orders in benchmarks/queues.md independently of timing.
    @Test
    fun queueReportMatchesBothImplementations() = runBlocking {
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
        trace(LazyVertexGraphMutex(relation), keys = 8, lastChecks = 16)
        trace(StripedVertexMutex(relation), keys = 8, lastChecks = 16)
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
    }

    private fun record(steps: List<Op>) = runBlocking {
        val checks = mutableListOf<String>()
        val predicate = { x: Key, y: Key ->
            checks += "\"${x.id}${y.id}\""
            x.mask and y.mask != 0
        }
        val list = MyMutex(predicate)
        val graph = GraphMutex(predicate)
        val held = mutableMapOf<Pair<Mutex<Key>, String>, Lock>()
        val pending = mutableMapOf<Pair<Mutex<Key>, String>, Deferred<Lock>>()
        val linkIds = IdentityHashMap<Any, Int>()

        suspend fun run(mutex: Mutex<Key>, op: Op): String {
            checks.clear()
            val ticket = mutex to op.id
            val key = Key(op.id, op.mask)
            when (op.name) {
                "try" -> mutex.tryLockingBy(key)?.let { held[ticket] = it }
                "await" -> pending[ticket] = async(Dispatchers.Unconfined, start = UNDISPATCHED) {
                    mutex.awaitLockBy(key)
                }
                "cancel" -> checkNotNull(pending.remove(ticket)).cancelAndJoin()
                "release" -> held.getValue(ticket).release()
            }
            for ((id, job) in pending.filterValues { it.isCompleted }) {
                held[id] = job.await()
                pending.remove(id)
            }
            return checks.joinToString(",", "[", "]")
        }

        val result = steps.map { op ->
            val listChecks = run(list, op)
            val graphChecks = run(graph, op)
            val links = mutableListOf<String>()
            val order = generateSequence(list.head.load().node.nodeOrNull()) {
                it.loadNext().node.nodeOrNull()
            }.toList()
            for (owner in order) {
                var edge = owner.dependentHead.load().node.nodeOrNull()
                while (edge != null) {
                    val waiter = edge.actualDependent
                    check((waiter.field("dependency") as AtomicReference<*>).get() === edge)
                    val number = linkIds.getOrPut(edge) { linkIds.size + 1 }
                    links += """["${owner.element.id}","${waiter.element.id}",$number]"""
                    edge = edge.loadNext().node.nodeOrNull()
                }
            }

            val requests = generateSequence(graph.field("newest")) { it.field("older") }.toList()
            fun Any.id() = (field("element") as Key).id
            assertEquals(order.map { it.element.id }, requests.map { it.id() })
            val slots = requests.joinToString(",", "{", "}") { "\"${it.id()}\":${it.field("slot")}" }
            val occupied = (graph.field("occupied") as BitSet).slots()
            val deferred = requests.filter { it.field("blockers") === graph.field("deferred") }
                .joinToString("") { it.id() }
            val rows = (graph.field("rows") as List<*>).filterNotNull().joinToString(",", "{", "}") {
                "\"${it.id()}\":${(it.field("blockers") as BitSet).slots()}"
            }
            for (request in requests) {
                val id = request.id()
                val waiting = request.field("blockers") != null
                assertEquals(waiting, (list to id) in pending)
                assertEquals(waiting, (graph to id) in pending)
            }
            """{"op":["${op.name}","${op.id}",${op.mask}],"slots":$slots,"links":$links,"occupied":$occupied,"rows":$rows,"deferred":"$deferred","myChecks":$listChecks,"graphChecks":$graphChecks}"""
        }
        check(pending.isEmpty())
        held.values.forEach(Lock::release)
        result.joinToString(",\n", "[\n", "\n]")
    }

    @Test
    fun pageMatchesBothImplementations() {
        val frames = scenarios.joinToString(",\n", "[\n", "\n]", transform = ::record)
        val html = File("docs/operations.html").readText()
        val embedded = html.substringAfter("""<script type="application/json" id="frames">""")
            .substringBefore("</script>").trim()
        if (embedded != frames) {
            File("build/diagram-frames.json").writeText(frames)
            error("Replace the frames JSON in docs/operations.html with build/diagram-frames.json and rerun the test")
        }
    }

    @Test
    fun pageMatchesAllSixImplementations() = checkBattleTraces(scenarios + listOf(
        listOf(waitFor("A", 1), b, take("C", 4), waitFor("D", 3), release("A"),
            take("E", 1), release("B"), release("D"), take("E", 1))
    ))
}
