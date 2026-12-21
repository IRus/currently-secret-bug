@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.BitSet
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.assertEquals

/** Capture actual fields at rest after each operation, with inline coroutine dispatch. */
private data class TraceKey(val id: String, val mask: Int)
private typealias Fields = Map<String, Any>

private fun Any.field(name: String): Any? =
    javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

private fun Any.ref(name: String) = (field(name) as AtomicReference<*>).get()
private fun Any.id() = (field("element") as TraceKey).id
private fun Any.array(name: String) = field(name) as AtomicReferenceArray<*>
private fun BitSet.indices() = stream().toArray().toList()

// Scenarios never cross a page or a bank. Fail on growth rather than truncate the trace.
private fun Any.slots(stride: Int = 1): List<Any?> {
    val slots = array("slots")
    check(slots.length() == 8 * stride)
    return List(8) { slots.get(it * stride) }
}

internal fun StripedVertexMutex<*>.banksAtRest(): List<Any> = buildList {
    var bank = this@banksAtRest.field("first")
    var previous = -1L
    while (bank != null) {
        val base = bank.field("base") as Long
        check(base > previous && bank.field("bypass") == null)
        previous = base
        check(bank.slots(bank.array("slots").length() / 8).all { it == null || it is Lock })
        add(bank)
        bank = bank.field("next")
    }
}

// A caller may retain a released Lock. Its bank must not keep the old suffix alive.
internal fun checkDetached(bank: Any) {
    check(bank.field("next") === bank && bank.field("bypass") == null)
    check(bank.slots(bank.array("slots").length() / 8).all { it?.javaClass?.simpleName == "Retired" })
}

private fun StripedVertexMutex<*>.bankSlots(): List<Any?> {
    val bank = banksAtRest().single()
    return bank.slots(bank.array("slots").length() / 8)
}

internal fun captureShrink(free: Int): String {
    val graph = StripedVertexMutex<Int> { a, b -> a == b }
    val owners = (1..17).associateWith { checkNotNull(graph.tryLockingBy(it)) }
    val original = graph.banksAtRest()
    fun snapshot() = graph.banksAtRest().map { bank ->
        val base = bank.field("base") as Long
        check(original[(base / 8).toInt()] === bank)
        val slots = bank.slots(bank.array("slots").length() / 8)
        mapOf("base" to base, "keys" to slots.map { it?.field("element") ?: 0 })
    }
    val frames = buildList {
        add(snapshot())
        for (i in 9..16) owners.getValue(i).release()
        add(snapshot())
        owners.getValue(17).release()
        add(snapshot())
        val last = checkNotNull(graph.tryLockingBy(18))
        add(snapshot())
        last.release()
        for (i in 1 until free) owners.getValue(i).release()
        add(snapshot())
        owners.getValue(free).release()
        add(snapshot())
    }
    for (i in free + 1..8) owners.getValue(i).release()
    return frames.joinToString(",\n", "[\n", "\n]\n", transform = { it.json() })
}

private fun List<Any?>.cells() = joinToString("") {
    when (it?.javaClass?.simpleName) {
        null -> "."
        "Retired" -> "-"
        "Vertex", "Node" -> it.id()
        else -> error("Unknown slot")
    }
}

private fun snapshot(mutex: Mutex<TraceKey>): Fields {
    val edges = mutableListOf<String>() // child -> parent
    val fields = linkedMapOf<String, Any>("edges" to edges)
    when (mutex) {
        is LinkedRequestMutex, is SegmentRequestMutex -> {
            val nodes = if (mutex is LinkedRequestMutex) {
                val head = mutex.field("head") as kotlinx.coroutines.internal.LockFreeLinkedListHead
                val list = mutableListOf<Request<*>>()
                var cur = head.nextNode
                while (cur !== head) {
                    list.add(cur as Request<*>)
                    cur = cur.nextNode
                }
                fields["chain"] = list.joinToString("") { it.id() }
                list
            } else {
                val page = checkNotNull(mutex.ref("tail"))
                val slots = page.array("slots")
                check(slots.length() == 32 && (mutex as SegmentRequestMutex).segmentCount() == 1)
                val cells = List(slots.length()) { slots.get(it) }
                fields["segment"] = cells.cells()
                fields["start"] = page.field("retired") as Int
                fields["end"] = page.field("published") as Int
                cells.filterIsInstance<Request<*>>()
            }
            for (owner in nodes) {
                var link = owner.children
                while (link != null) {
                    check(link.edge === link.child.phase && link.edge.owner === owner)
                    edges += link.child.id() + owner.id()
                    link = link.next
                }
            }
        }
        is MyMutex -> {
            val nodes = generateSequence(mutex.head.load().node.nodeOrNull()) {
                it.loadNext().node.nodeOrNull()
            }.toList()
            fields["chain"] = nodes.joinToString("") { it.element.id }
            for (p in nodes) {
                var link = p.dependentHead.load().node.nodeOrNull()
                while (link != null) {
                    check(link.actualDependent.ref("dependency") === link)
                    edges += link.actualDependent.element.id + p.element.id
                    link = link.loadNext().node.nodeOrNull()
                }
            }
        }
        is GraphMutex, is LazyGraphMutex -> {
            val nodes = generateSequence(mutex.field("newest")) { it.field("older") }.toList()
            fields["chain"] = nodes.joinToString("") { it.id() }
            if (mutex is GraphMutex) {
                val occupied = mutex.field("occupied") as BitSet
                val slots = nodes.associateBy { it.field("slot") as Int }
                assertEquals(occupied.indices(), slots.keys.sorted())
                fields["slots"] = (0 until occupied.length()).joinToString("") { slots[it]?.id() ?: "." }
                fields["occupied"] = occupied.indices()
                val deferred = nodes.filter { it.field("blockers") === mutex.field("deferred") }
                fields["deferred"] = deferred.joinToString("") { it.id() }
                for (v in deferred) edges += v.id() + checkNotNull(v.field("older")).id()
                fields["rows"] = (mutex.field("rows") as List<*>).filterNotNull().associate { v ->
                    val bits = (v.field("blockers") as BitSet).indices()
                    bits.forEach { edges += v.id() + slots.getValue(it).id() }
                    v.id() to bits
                }
            } else {
                for (p in nodes) {
                    var child = p.field("firstWaiter")
                    while (child != null) {
                        check(child.field("blocker") === p)
                        edges += child.id() + p.id()
                        child = child.field("nextWaiter")
                    }
                }
            }
        }
        is VertexGraphMutex -> {
            val page = checkNotNull(mutex.field("first"))
            check(page.ref("next") == null)
            val cells = page.slots()
            fields["page"] = cells.cells()
            val active = cells.filterNotNull()
            fields["observed"] = active.filter { it.field("observed") == true }.joinToString("") { it.id() }
            val tickets = mutableMapOf<String, Long>()
            for (v in active) {
                val state = checkNotNull(v.ref("state"))
                if (state.javaClass.simpleName == "Waiting") {
                    edges += v.id() + checkNotNull(state.field("older")).id()
                    tickets[v.id()] = state.field("number") as Long
                }
            }
            fields["tickets"] = tickets
        }
        is LazyVertexGraphMutex, is StripedVertexMutex -> {
            fun Any.vertexField(name: String) = if (mutex is StripedVertexMutex) field(name) else ref(name)
            val page = checkNotNull(mutex.ref("newest"))
            check(page.ref("older") == null)
            val cells = page.slots()
            fields["page"] = cells.cells()
            val vertices = cells.filterNotNull().filter { it.javaClass.simpleName == "Vertex" }.toMutableList()
            if (mutex is StripedVertexMutex) {
                val fast = mutex.bankSlots()
                fields["bank"] = fast.cells()
                vertices.addAll(fast.filterNotNull())
                mutex.field("probe")?.let { probe ->
                    fields["probe"] = when (probe.javaClass.simpleName) {
                        "Vertex" -> {
                            check(fast.any { it === probe })
                            probe.id()
                        }
                        "ScanOccupied" -> if (probe.field("lastSucceeded") == true) "scan1" else "scan0"
                        else -> error("Unknown probe")
                    }
                }
            }
            for (p in vertices) {
                var link = p.vertexField("children")
                while (link != null) {
                    val child = checkNotNull(link.field("child"))
                    val state = checkNotNull(child.vertexField("state"))
                    check(link.field("edge") === state && state.field("parent") === p)
                    edges += child.id() + p.id()
                    link = link.field("next")
                }
            }
        }
        else -> error("Unexpected mutex")
    }
    return fields
}

// Only fixed ASCII identifiers, masks, slots and counters from the scenarios are encoded.
private fun Any.json(): String = when (this) {
    is String -> {
        check(all { it.isLetterOrDigit() || it == '.' || it == '-' })
        "\"" + this + "\""
    }
    is Number -> toString()
    is Map<*, *> -> entries.joinToString(",", "{", "}") { (k, v) -> k!!.json() + ":" + v!!.json() }
    is List<*> -> joinToString(",", "[", "]") { it!!.json() }
    else -> error("Unsupported trace value")
}

private fun capture(steps: List<DiagramTraceTest.Op>) = runBlocking {
    val checks = mutableListOf<String>()
    val relation = { a: TraceKey, b: TraceKey ->
        checks += a.id + b.id
        a.mask and b.mask != 0
    }
    // At each predicate call, record whether the current try has already published a claim.
    val checkSlots = mutableListOf<Int>()
    lateinit var striped: StripedVertexMutex<TraceKey>
    striped = StripedVertexMutex { a, b ->
        checkSlots += striped.bankSlots().indexOfFirst { it?.id() == a.id }
        relation(a, b)
    }
    val implementations = mapOf(
        "MY" to MyMutex(relation), "GRAPH" to GraphMutex(relation),
        "LAZY" to LazyGraphMutex(relation), "VERTEX" to VertexGraphMutex(relation),
        "HYBRID" to LazyVertexGraphMutex(relation), "STRIPED" to striped,
        "LINKED" to LinkedRequestMutex(relation), "SEGMENT" to SegmentRequestMutex(relation),
    )
    val held = mutableMapOf<Pair<String, String>, Lock>()
    val pending = mutableMapOf<Pair<String, String>, Deferred<Lock>>()
    val live = linkedMapOf<String, Int>()
    val frames = steps.map { op ->
        val key = TraceKey(op.id, op.mask)
        val frame = linkedMapOf<String, Any>("op" to listOf(op.name, op.id, op.mask))
        if (op.name == "await" || op.name == "try") {
            if (op.name == "await" || live.values.none { it and op.mask != 0 }) live[op.id] = op.mask
        } else live.remove(op.id)
        val waiting = live.keys.filter { id ->
            live.keys.takeWhile { it != id }.any { live.getValue(it) and live.getValue(id) != 0 }
        }
        frame["live"] = live.toMap()
        frame["waiting"] = waiting.joinToString("")
        for ((name, mutex) in implementations) {
            checks.clear()
            checkSlots.clear()
            val request = name to op.id
            when (op.name) {
                "try" -> {
                    val lock = mutex.tryLockingBy(key)
                    assertEquals(op.id in live, lock != null)
                    if (lock != null) held[request] = lock
                }
                "await" -> pending[request] = async(Dispatchers.Unconfined, start = UNDISPATCHED) {
                    mutex.awaitLockBy(key)
                }
                "cancel" -> checkNotNull(pending.remove(request)).cancelAndJoin()
                "release" -> held.getValue(request).release()
                else -> error("Unknown operation")
            }
            for ((id, job) in pending.filterValues { it.isCompleted }) {
                held[id] = job.await()
                pending.remove(id)
            }
            assertEquals(waiting, pending.keys.filter { it.first == name }.map { it.second })
            val fields = snapshot(mutex)
            val edges = fields.getValue("edges") as List<*>
            assertEquals(waiting.toSet(), edges.map { (it as String).take(1) }.toSet())
            for (edge in edges) {
                val (child, parent) = (edge as String).map { it.toString() }
                check(live.keys.indexOf(parent) < live.keys.indexOf(child))
                check(live.getValue(parent) and live.getValue(child) != 0)
            }
            val trace = fields + ("checks" to checks.toList())
            frame[name] = if (mutex === striped && op.name == "try" && checks.isNotEmpty()) {
                check(checkSlots.size == checks.size)
                trace + ("checkSlots" to checkSlots.toList())
            } else trace
        }
        frame.json()
    }
    check(pending.isEmpty())
    held.values.forEach(Lock::release)
    frames.joinToString(",\n", "[\n", "\n]")
}

internal fun checkBattleTraces(scenarios: List<List<DiagramTraceTest.Op>>) {
    val task = FutureTask {
        scenarios.joinToString(",\n", "[\n", "\n]\n", transform = ::capture)
    }
    // Choose a real JVM thread with a reproducible initial bank offset. No production hooks.
    generateSequence { Thread(task) }.take(64).first { it.id % 8 == 0L }.start()
    checkTrace("traces", task.get(30, TimeUnit.SECONDS))
}

internal fun checkTrace(name: String, actual: String) {
    val file = File("docs/$name.json")
    if (!file.isFile || file.readText() != actual) {
        File("build/$name.json").writeText(actual)
        error("Inspect build/$name.json and update docs/$name.json")
    }
}
