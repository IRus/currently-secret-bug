import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Timeout(20)
class StripedShrinkTest : StripedRaceFixture() {
    @Test
    fun publishedSnapshotsMatchTheBankChain() {
        val frames = onStripe(0) { captureShrink(free = 7) }.get(5, TimeUnit.SECONDS)
        checkTrace("shrink", frames)
    }

    @Test
    fun peakCapacityIsReclaimedRegardlessOfReleaseOrder() {
        val graph = StripedVertexMutex<Int> { a, b -> a == b }
        val first = graph.banksAtRest().single()
        for (size in listOf(9, 17, 256, 1024)) {
            val ids = List(size) { it }
            for (order in listOf(ids, ids.reversed(), ids.shuffled(Random(size)))) {
                val owners = ids.map { assertNotNull(graph.tryLockingBy(it)) }
                val banks = graph.banksAtRest()
                assertEquals((size + 7) / 8, banks.size)
                order.forEach { owners[it].release() }
                assertSame(first, graph.banksAtRest().single())
                banks.drop(1).forEach(::checkDetached)
            }
        }
        val survivor = assertNotNull(graph.tryLockingBy(-1))
        List(1023) { assertNotNull(graph.tryLockingBy(it)) }.asReversed().forEach(Lock::release)
        assertSame(first, graph.banksAtRest().single())
        assertTrue(graph.holdsOnly(survivor))
        survivor.release()
    }

    @Test
    fun lastOwnerDoesNotPinTheEmptyMiddle() {
        val graph = StripedVertexMutex<Int> { a, b -> a == b }
        val owners = List(1024) { assertNotNull(graph.tryLockingBy(it)) }
        val last = graph.banksAtRest().last()
        owners.dropLast(1).forEach(Lock::release)
        assertEquals(2, graph.banksAtRest().size)
        assertSame(last, graph.banksAtRest().last())
        assertTrue(graph.holdsOnly(owners.last()))
        assertNull(graph.tryLockingBy(1023))
        val more = List(16) { assertNotNull(graph.tryLockingBy(it)) }
        assertEquals(3, graph.banksAtRest().size)
        assertNull(graph.tryLockingBy(1023))
        owners.last().release()
        more.forEach(Lock::release)
        assertEquals(1, graph.banksAtRest().size)
    }

    @Test
    fun decisionResumesAfterTwoRemovedBanks() = runBlocking {
        val gate = Gate(2, 4)
        val graph = gate.graph
        val head = List(8) { assertNotNull(graph.tryLockingBy(0)) }
        val guard = assertNotNull(graph.tryLockingBy(4))
        val middle = List(15) { assertNotNull(graph.tryLockingBy(0)) }
        val owner = assertNotNull(graph.tryLockingBy(3))
        head.forEach(Lock::release)
        val writer = onStripe { graph.tryLockingBy(2) }
        gate.whilePaused {
            middle.forEach(Lock::release)
            guard.release()
            assertEquals(2, graph.banksAtRest().size)
        }
        assertNull(writer.get(5, TimeUnit.SECONDS))
        assertTrue(graph.holdsOnly(owner))
        owner.release()
        assertEquals(1, graph.banksAtRest().size)
    }

    @Test
    fun waiterContinuesPastARemovedMiddleBank() = runBlocking {
        val graph = StripedVertexMutex<Int> { a, b -> a and b != 0 }
        val head = List(8) { assertNotNull(graph.tryLockingBy(0)) }
        val middle = assertNotNull(graph.tryLockingBy(1))
        val gaps = List(7) { assertNotNull(graph.tryLockingBy(0)) }
        val tail = assertNotNull(graph.tryLockingBy(2))
        val both = async(start = UNDISPATCHED) { graph.awaitLockBy(3) }
        head.forEach(Lock::release)
        gaps.forEach(Lock::release)
        middle.release()
        assertEquals(2, graph.banksAtRest().size)
        assertFalse(both.isCompleted)
        tail.release()
        val owner = withTimeout(2_000) { both.await() }
        assertTrue(graph.holdsOnly(owner))
        owner.release()
    }

    @Test
    fun ninthOwnerReusesTheSpareUntilTheFirstBankHasRoom() {
        val graph = StripedVertexMutex<Int> { a, b -> a == b }
        val owners = List(8) { assertNotNull(graph.tryLockingBy(it)) }
        assertNotNull(graph.tryLockingBy(8)).release()
        val spare = graph.banksAtRest()[1]
        repeat(64) {
            assertNotNull(graph.tryLockingBy(8)).release()
            assertSame(spare, graph.banksAtRest()[1])
        }
        owners.take(6).forEach(Lock::release)
        assertSame(spare, graph.banksAtRest()[1])
        owners[6].release()
        assertEquals(1, graph.banksAtRest().size)
        owners.last().release()
    }

    @Test
    fun pausedWriterCannotPublishOrExtendThroughADetachedTail() = runBlocking {
        // Stop just before a free slot, or at the last slot before an append.
        for (offset in listOf(0, 7)) for (regrow in listOf(false, true)) {
            val gate = Gate(2, 4)
            val graph = gate.graph
            val seed = assertNotNull(graph.tryLockingBy(1))
            val prefix = List(7 + offset) { assertNotNull(graph.tryLockingBy(0)) }
            val last = assertNotNull(graph.tryLockingBy(4))
            val old = graph.banksAtRest()[1]
            assertNull(graph.tryLockingBy(1))
            seed.release() // Enable the occupied-slot scan in reserve.
            val replacement = assertNotNull(graph.tryLockingBy(0))
            val writer = onStripe(stripe) { graph.tryLockingBy(2) }
            val newOwners = gate.whilePaused {
                prefix.forEach(Lock::release)
                replacement.release()
                last.release()
                assertEquals(1, graph.banksAtRest().size)
                List(if (regrow) 9 else 0) { assertNotNull(graph.tryLockingBy(0)) }.also {
                    if (regrow) assertNotSame(old, graph.banksAtRest()[1])
                }
            }
            val acquired = assertNotNull(writer.get(5, TimeUnit.SECONDS))
            last.release()
            assertNull(graph.tryLockingBy(2))
            newOwners.forEach(Lock::release)
            assertTrue(graph.holdsOnly(acquired))
            acquired.release()
            assertEquals(1, graph.banksAtRest().size)
        }
    }

    @Test
    fun anEmptySpareBecomingAnInteriorBankDoesNotSurviveTheDrain() = runBlocking {
        val gate = Gate(2, 4)
        val graph = gate.graph
        val seed = assertNotNull(graph.tryLockingBy(1))
        val head = List(7) { assertNotNull(graph.tryLockingBy(0)) }
        val tail = List(7) { assertNotNull(graph.tryLockingBy(0)) }
        val guard = assertNotNull(graph.tryLockingBy(4))
        assertNull(graph.tryLockingBy(1))
        seed.release()
        val replacement = assertNotNull(graph.tryLockingBy(0))
        val writer = onStripe(stripe) { graph.tryLockingBy(2) }
        gate.whilePaused {
            // The writer has passed every slot. The head is still full, so the empty tail stays.
            tail.forEach(Lock::release)
            guard.release()
            assertEquals(2, graph.banksAtRest().size)
        }
        val owner = assertNotNull(writer.get(5, TimeUnit.SECONDS))
        assertEquals(2, graph.banksAtRest().size)
        head.forEach(Lock::release)
        replacement.release()
        assertTrue(graph.holdsOnly(owner))
        owner.release()
        assertEquals(1, graph.banksAtRest().size)
    }

    @Test
    fun closingCannotHideATentativeClaim() = runBlocking {
        val gate = Gate(2, 4)
        val graph = gate.graph
        val guard = assertNotNull(graph.tryLockingBy(4))
        val prefix = List(7) { assertNotNull(graph.tryLockingBy(0)) }
        val writer = onStripe { graph.tryLockingBy(2) }
        gate.whilePaused {
            prefix.forEach(Lock::release)
            guard.release()
            assertEquals(2, graph.banksAtRest().size)
        }
        val acquired = assertNotNull(writer.get(5, TimeUnit.SECONDS))
        assertTrue(graph.holdsOnly(acquired))
        assertNull(graph.tryLockingBy(2))
        acquired.release()
        assertEquals(1, graph.banksAtRest().size)
    }

    @Test
    fun competingReleasesAndRegrowthLeaveOneVisibleOwner() = runBlocking {
        val graph = StripedVertexMutex<Int> { a, b -> a and b != 0 }
        val order = Random(23)
        repeat(300) {
            val owners = List(48) { assertNotNull(graph.tryLockingBy(0)) }.shuffled(order)
            val winner = owners.chunked(3).map { batch ->
                async(Dispatchers.Default) {
                    batch.forEach(Lock::release)
                    val extra = List(4) { assertNotNull(graph.tryLockingBy(0)) }
                    graph.tryLockingBy(1).also { extra.forEach(Lock::release) }
                }
            }.awaitAll().filterNotNull().single()
            assertTrue(graph.holdsOnly(winner))
            assertNull(graph.tryLockingBy(1))
            winner.release()
            assertEquals(1, graph.banksAtRest().size)
        }
    }

    @Test
    fun revokingTheLastClaimCanRetireItsBank() = runBlocking {
        val gate = Gate(2, 4)
        val graph = gate.graph
        val guard = assertNotNull(graph.tryLockingBy(4))
        val prefix = List(7) { assertNotNull(graph.tryLockingBy(0)) }
        val writer = onStripe { graph.tryLockingBy(2) }
        val owner = gate.whilePaused {
            prefix.forEach(Lock::release)
            guard.release()
            withTimeout(2_000) { graph.awaitLockBy(2) }.also {
                assertEquals(1, graph.banksAtRest().size)
            }
        }
        assertNull(writer.get(5, TimeUnit.SECONDS))
        assertTrue(graph.holdsOnly(owner))
        owner.release()
    }

    @Test
    fun waitersResumeAcrossRetiredBanks() = runBlocking {
        val graph = StripedVertexMutex<Int> { a, b -> a and b != 0 }
        val prefix = List(24) { assertNotNull(graph.tryLockingBy(0)) }
        val last = assertNotNull(graph.tryLockingBy(1))
        val first = async(start = UNDISPATCHED) { graph.awaitLockBy(1) }
        val second = async(start = UNDISPATCHED) { graph.awaitLockBy(1) }
        prefix.forEach(Lock::release)
        first.cancelAndJoin()
        assertFalse(second.isCompleted)
        last.release()
        val acquired = withTimeout(2_000) { second.await() }
        assertEquals(1, graph.banksAtRest().size)
        assertTrue(graph.holdsOnly(acquired))
        assertNull(graph.tryLockingBy(1))
        acquired.release()
    }
}
