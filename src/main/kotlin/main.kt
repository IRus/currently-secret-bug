@file:OptIn(ExperimentalContracts::class, ExperimentalAtomicApi::class)

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.coroutines.CoroutineContext
import kotlin.math.tanh

// API

fun interface Lock {
    fun release()
}

interface Mutex<in Element> {
    fun tryLockingBy(element: Element): Lock?
    suspend fun awaitLockBy(element: Element): Lock
}

suspend fun <Element> Mutex<Element>.tryOrAwaitLockBy(element: Element): Lock {
    currentCoroutineContext().ensureActive()
    return tryLockingBy(element) ?: awaitLockBy(element)
}

suspend inline fun <Element, Result> Mutex<Element>.withLockFor(element: Element, action: () -> Result): Result {
    contract {
        callsInPlace(action, InvocationKind.EXACTLY_ONCE)
        returnsResultOf(action)
    }
    
    val lock = tryOrAwaitLockBy(element)
    return try {
        action()
    } finally {
        lock.release()
    }
}

// Implementation

class MyMutex<Element>(
    private val symmetricRelation: (Element, Element) -> Boolean,
) : Mutex<Element> {
    internal val head = AtomicReference(ForwardLink(GeneralNode.of(this)))
    internal val tail = AtomicReference(BackwardLink(GeneralNode.of(this)))
    
    companion object {
        private fun CancellableContinuation<Lock>.justResume(
            lock: Lock,
            onCancellation: ((Throwable, Lock, CoroutineContext) -> Unit)? = null
        ) {
            resume(lock, onCancellation)
        }
        
        private fun Node<*>.resumeContinuation() {
            continuation.also { continuation = null }?.justResume(this)
        }
        
        @IgnorableReturnValue
        private inline fun <Element> GeneralNode<Element>.checkEqualityAndSetNext(
            expectedNode: GeneralNode<Element>,
            expectedIsAlive: Boolean,
            newValue: ForwardLink<Element>,
            afterword: (Boolean) -> Unit = {},
        ): Boolean {
            contract {
                callsInPlace(afterword, InvocationKind.EXACTLY_ONCE)
            }
            while (true) {
                val link = loadNext()
                if (link.node neq expectedNode || link.isAlive != expectedIsAlive) {
                    afterword(false)
                    return false
                }
                if (compareAndSetNext(link, newValue)) {
                    afterword(true)
                    return true
                }
            }
        }
        
        private fun <Element> Pathfinder<Element>.run() {
            while (true) {
                val targetBackwardLink = targetNode.loadPrev()
                val primaryForwardLink = primaryNode.loadNext()
                if (!targetNode.isAlive()) return
                if (!primaryForwardLink.isAlive) {
                    if (secondaryNode != null) {
                        secondaryNode!!.checkEqualityAndSetNext(
                            primaryNode,
                            true,
                            ForwardLink(primaryForwardLink.node, true)
                        ) {
                            primaryNode = secondaryNode!!
                            secondaryNode = null
                        }
                        continue
                    }
                    primaryNode = primaryNode.loadPrev().node
                    continue
                }
                if (primaryForwardLink.node neq targetNode) {
                    secondaryNode = primaryNode
                    primaryNode = primaryForwardLink.node
                    continue
                }
                if (
                    targetBackwardLink.node eq primaryNode
                    || targetNode.compareAndSetPrev(targetBackwardLink, BackwardLink(primaryNode))
                ) {
                    if (primaryNode.loadNext().let { !it.isAlive || it.node neq targetNode }) continue
                    else return
                }
            }
        }
        
        @IgnorableReturnValue
        private inline fun <Element> DependenceGeneralNode<Element>.checkEqualityAndSetNext(
            expectedNode: DependenceGeneralNode<Element>,
            expectedIsAlive: Boolean,
            newValue: DependenceForwardLink<Element>,
            afterword: (Boolean) -> Unit = {},
        ): Boolean {
            contract {
                callsInPlace(afterword, InvocationKind.EXACTLY_ONCE)
            }
            while (true) {
                val link = loadNext()
                if (link.node neq expectedNode || link.isAlive != expectedIsAlive) {
                    afterword(false)
                    return false
                }
                if (compareAndSetNext(link, newValue)) {
                    afterword(true)
                    return true
                }
            }
        }
        
        private fun <Element> DependencePathfinder<Element>.run() {
            while (true) {
                val targetBackwardLink = targetNode.loadPrev()
                val primaryForwardLink = primaryNode.loadNext()
                if (!targetNode.isAlive()) return
                if (!primaryForwardLink.isAlive) {
                    if (secondaryNode != null) {
                        secondaryNode!!.checkEqualityAndSetNext(
                            primaryNode,
                            true,
                            DependenceForwardLink(primaryForwardLink.node, true)
                        ) {
                            primaryNode = secondaryNode!!
                            secondaryNode = null
                        }
                        continue
                    }
                    primaryNode = primaryNode.loadPrev().node
                    continue
                }
                if (primaryForwardLink.node neq targetNode) {
                    secondaryNode = primaryNode
                    primaryNode = primaryForwardLink.node
                    continue
                }
                if (
                    targetBackwardLink.node eq primaryNode
                    || targetNode.compareAndSetPrev(targetBackwardLink, DependenceBackwardLink(primaryNode))
                ) {
                    if (primaryNode.loadNext().let { !it.isAlive || it.node neq targetNode }) continue
                    else return
                }
            }
        }
    }
    
    private fun add(node: Node<Element>) {
        node.storePrev(BackwardLink(GeneralNode.of(this)))
        val nextLinkToNewNode = ForwardLink(GeneralNode.of(node), true)
        var headLink: ForwardLink<Element>
        while (true) {
            headLink = head.load()
            node.storeNext(headLink)
            if (head.compareAndSet(headLink, nextLinkToNewNode)) break
        }
        node.continuation?.invokeOnCancellation { node.release() }
        Pathfinder(headLink.node, GeneralNode.of(node)).run()
    }
    
    override fun tryLockingBy(element: Element): Lock? {
        val newNode = Node(continuation = null, element = element, symmetricRelation = symmetricRelation)
        
        add(newNode)
        
        run {
            var currentNode = newNode.loadNext().node.nodeOrNull()
            while (currentNode != null) {
                run {
                    if (currentNode.finished.load()) return@run
                    if (symmetricRelation(element, currentNode.element)) {
                        newNode.release()
                        return null
                    }
                }
                currentNode = currentNode.loadNext().node.nodeOrNull()
            }
        }
        
        return newNode
    }
    
    override suspend fun awaitLockBy(element: Element): Lock = suspendCancellableCoroutine { continuation ->
        val newNode = Node(continuation = continuation, element = element, symmetricRelation = symmetricRelation)
        val newNodeDefaultDependenceWrapper = DependenceWrapper<Element>(null)
        newNode.dependency.store(newNodeDefaultDependenceWrapper)
        
        add(newNode)
        
        run attachOrResume@{
            var currentNode = newNode.loadNext().node.nodeOrNull()
            while (currentNode != null) {
                if (newNode.finished.load()) return@attachOrResume
                run tryAttach@{
                    if (currentNode.finished.load()) return@tryAttach
                    if (!symmetricRelation(element, currentNode.element)) return@tryAttach
                    val dependenceNode = DependenceNode<Element>()
                    dependenceNode.actualDependent = newNode
                    currentNode.add(dependenceNode)
                    val dependenceWrapper = DependenceWrapper(dependenceNode)
                    if (!newNode.dependency.compareAndSet(newNodeDefaultDependenceWrapper, dependenceWrapper)) return@attachOrResume
                    if (
                        (newNode.finished.load() || currentNode.finished.load())
                        && newNode.dependency.compareAndSet(dependenceWrapper, newNodeDefaultDependenceWrapper)
                    ) {
                        dependenceNode.remove()
                        dependenceNode.dispose()
                    } else return@attachOrResume
                }
                currentNode = currentNode.loadNext().node.nodeOrNull()
            }
            
            newNode.resumeContinuation()
        }
    }
    
    internal class Node<Element>(
        var continuation: CancellableContinuation<Lock>?,
        val element: Element,
        val symmetricRelation: (Element, Element) -> Boolean,
    ) : Lock {
        //        internal val state = AtomicReference(State.Created)
        internal val finished = AtomicBoolean(false)
        internal val dependentHead = AtomicReference(DependenceForwardLink(DependenceGeneralNode.of(this)))
        internal val dependentTail = AtomicReference(DependenceBackwardLink(DependenceGeneralNode.of(this)))
        internal val dependency = AtomicReference<DependenceWrapper<Element>?>(null)
        
        private val prev = AtomicReference<BackwardLink<Element>?>(null)
        internal fun loadPrev(): BackwardLink<Element> = prev.load()!!
        internal fun storePrev(newValue: BackwardLink<Element>) {
            prev.store(newValue)
        }
        internal fun compareAndSetPrev(
            expectedValue: BackwardLink<Element>,
            newValue: BackwardLink<Element>
        ): Boolean = prev.compareAndSet(expectedValue, newValue)
        private val next = AtomicReference<ForwardLink<Element>?>(null)
        internal fun loadNext(): ForwardLink<Element> = next.load()!!
        internal fun storeNext(newValue: ForwardLink<Element>) {
            next.store(newValue)
        }
        internal fun compareAndSetNext(
            expectedValue: ForwardLink<Element>,
            newValue: ForwardLink<Element>
        ): Boolean = next.compareAndSet(expectedValue, newValue)
        
        internal fun add(dependenceNode: DependenceNode<Element>) {
            dependenceNode.storePrev(DependenceBackwardLink(DependenceGeneralNode.of(this)))
            val nextLinkToNewNode = DependenceForwardLink(DependenceGeneralNode.of(dependenceNode), true)
            var headLink: DependenceForwardLink<Element>
            while (true) {
                headLink = dependentHead.load()
                dependenceNode.storeNext(headLink)
                if (dependentHead.compareAndSet(headLink, nextLinkToNewNode)) break
            }
            DependencePathfinder(headLink.node, DependenceGeneralNode.of(dependenceNode)).run()
        }
        
        internal fun remove() {
            var next: ForwardLink<Element>
            while (true) {
                next = this.loadNext()
                if (!next.isAlive) return
                if (this.compareAndSetNext(next, ForwardLink(next.node, false))) break
            }
            Pathfinder(next.node, this.loadPrev().node).run()
        }
        
        override fun release() {
            if (finished.exchange(true)) return
            remove()
            run {
                val dependenceNode = dependency.exchange(null)?.node
                if (dependenceNode !== null) {
                    dependenceNode.remove()
                    dependenceNode.dispose()
                }
            }
            
            var startDependenceNode = dependentHead.load().node.nodeOrNull()
            
            run {
                var currentDependenceNode = startDependenceNode
                while (currentDependenceNode !== null) {
                    while (true) {
                        val dependentNode = currentDependenceNode.actualDependent ?: break
                        val currentDependenceNodeWrapper = dependentNode.dependency.load() ?: break
                        if (currentDependenceNodeWrapper.node !== currentDependenceNode) break
                        val newDependenceNodeWrapper = DependenceWrapper(currentDependenceNode, this)
                        if (dependentNode.dependency.compareAndSet(currentDependenceNodeWrapper, newDependenceNodeWrapper)) {
                            currentDependenceNode.acquiredWrapper = newDependenceNodeWrapper
                            break
                        }
                    }
                    currentDependenceNode = currentDependenceNode.loadNext().node.nodeOrNull()
                }
            }
            
            var currentNode = loadNext().node.nodeOrNull()
            while (currentNode !== null) {
                while (startDependenceNode !== null && !startDependenceNode.loadNext().isAlive) {
                    startDependenceNode = startDependenceNode.loadNext().node.nodeOrNull()
                }
                if (startDependenceNode === null) break
                run currentNode@{
                    var currentDependenceNode = startDependenceNode
                    while (currentDependenceNode !== null) {
                        if (currentNode.finished.load()) return@currentNode
                        run currentDependenceNode@{
                            val dependentOnThisNode = currentDependenceNode.actualDependent ?: return@currentDependenceNode
                            if (dependentOnThisNode.finished.load()) return@currentDependenceNode
                            val currentDependenceNodeWrapper = currentDependenceNode.acquiredWrapper ?: return@currentDependenceNode
                            if (!symmetricRelation(dependentOnThisNode.element, currentNode.element)) return@currentDependenceNode
                            val newDependenceNode = DependenceNode<Element>()
                            currentDependenceNode.actualDependent = dependentOnThisNode
                            currentNode.add(newDependenceNode)
                            val newDependenceNodeWrapper = DependenceWrapper(newDependenceNode, this)
                            if (!dependentOnThisNode.dependency.compareAndSet(currentDependenceNodeWrapper, newDependenceNodeWrapper)) return@currentDependenceNode
                            if (
                                (dependentOnThisNode.finished.load() || currentNode.finished.load())
                                && dependentOnThisNode.dependency.compareAndSet(newDependenceNodeWrapper, currentDependenceNodeWrapper)
                            ) {
                                newDependenceNode.remove()
                                newDependenceNode.dispose()
                            } else {
                                currentDependenceNode.remove()
                                currentDependenceNode.dispose()
                            }
                        }
                        currentDependenceNode = currentDependenceNode.loadNext().node.nodeOrNull()
                    }
                }
                currentNode = currentNode.loadNext().node.nodeOrNull()
            }
            
            var currentDependenceNode = startDependenceNode
            while (currentDependenceNode !== null) {
                run {
                    val dependentOnThisNode = currentDependenceNode.actualDependent ?: return@run
                    if (dependentOnThisNode.finished.load()) return@run
                    val currentDependenceNodeWrapper = currentDependenceNode.acquiredWrapper ?: return@run
                    if (dependentOnThisNode.dependency.compareAndSet(currentDependenceNodeWrapper, null)) dependentOnThisNode.resumeContinuation()
                }
//                currentDependenceNode.remove()
//                currentDependenceNode.dispose()
                currentDependenceNode = currentDependenceNode.loadNext().node.nodeOrNull()
            }
        }
    }
    
    @Suppress("UNCHECKED_CAST")
    @JvmInline
    internal value class GeneralNode<Element> private constructor(private val value: Any) {
        companion object {
            fun <Element> of(value: Node<Element>) = GeneralNode<Element>(value)
            fun <Element> of(value: MyMutex<Element>) = GeneralNode<Element>(value)
        }
        
        fun nodeOrNull(): Node<Element>? = value as? Node<Element>
        
        fun loadPrev(): BackwardLink<Element> = when (val value = value) {
            is Node<*> -> {
                value as Node<Element>
                value.loadPrev()
            }
            is MyMutex<*> -> {
                value as MyMutex<Element>
                value.tail.load()
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun compareAndSetPrev(
            expectedValue: BackwardLink<Element>,
            newValue: BackwardLink<Element>,
        ) = when (val value = value) {
            is Node<*> -> {
                value as Node<Element>
                value.compareAndSetPrev(expectedValue, newValue)
            }
            is MyMutex<*> -> {
                value as MyMutex<Element>
                value.tail.compareAndSet(expectedValue, newValue)
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun loadNext(): ForwardLink<Element> = when (val value = value) {
            is Node<*> -> {
                value as Node<Element>
                value.loadNext()
            }
            is MyMutex<*> -> {
                value as MyMutex<Element>
                value.head.load()
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun compareAndSetNext(
            expectedValue: ForwardLink<Element>,
            newValue: ForwardLink<Element>,
        ) = when (val value = value) {
            is Node<*> -> {
                value as Node<Element>
                value.compareAndSetNext(expectedValue, newValue)
            }
            is MyMutex<*> -> {
                value as MyMutex<Element>
                value.head.compareAndSet(expectedValue, newValue)
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun isAlive(): Boolean = nodeOrNull()?.loadNext()?.isAlive ?: true
        
        infix fun eq(other: GeneralNode<Element>) = this.value === other.value
        infix fun neq(other: GeneralNode<Element>) = this.value !== other.value
    }
    
    internal data class ForwardLink<Element>(
        val node: GeneralNode<Element>,
        val isAlive: Boolean = true,
    )
    
    internal data class BackwardLink<Element>(
        val node: GeneralNode<Element>,
    )
    
    internal data class Pathfinder<Element>(
        val targetNode: GeneralNode<Element>,
        var primaryNode: GeneralNode<Element>,
        var secondaryNode: GeneralNode<Element>? = null,
    )
    
    internal class DependenceNode<Element> {
        internal var actualDependent: Node<Element>? = null
        internal var acquiredWrapper: DependenceWrapper<Element>? = null
        
        private val prev = AtomicReference<DependenceBackwardLink<Element>?>(null)
        internal fun loadPrev(): DependenceBackwardLink<Element> = prev.load()!!
        internal fun storePrev(newValue: DependenceBackwardLink<Element>) {
            prev.store(newValue)
        }
        internal fun compareAndSetPrev(
            expectedValue: DependenceBackwardLink<Element>,
            newValue: DependenceBackwardLink<Element>
        ): Boolean = prev.compareAndSet(expectedValue, newValue)
        private val next = AtomicReference<DependenceForwardLink<Element>?>(null)
        internal fun loadNext(): DependenceForwardLink<Element> = next.load()!!
        internal fun storeNext(newValue: DependenceForwardLink<Element>) {
            next.store(newValue)
        }
        internal fun compareAndSetNext(
            expectedValue: DependenceForwardLink<Element>,
            newValue: DependenceForwardLink<Element>
        ): Boolean = next.compareAndSet(expectedValue, newValue)
        
        internal fun dispose() {
//            actualDependent = null
//            acquiredWrapper = null
        }
        
        internal fun remove() {
            var next: DependenceForwardLink<Element>
            while (true) {
                next = this.loadNext()
                if (!next.isAlive) return
                if (this.compareAndSetNext(next, DependenceForwardLink(next.node, false))) break
            }
            DependencePathfinder(next.node, this.loadPrev().node).run()
        }
    }
    
    @Suppress("UNCHECKED_CAST")
    @JvmInline
    internal value class DependenceGeneralNode<Element> private constructor(private val value: Any) {
        companion object {
            fun <Element> of(value: DependenceNode<Element>) = DependenceGeneralNode<Element>(value)
            fun <Element> of(value: Node<Element>) = DependenceGeneralNode<Element>(value)
        }
        
        fun nodeOrNull(): DependenceNode<Element>? = value as? DependenceNode<Element>
        
        fun loadPrev(): DependenceBackwardLink<Element> = when (val value = value) {
            is DependenceNode<*> -> {
                value as DependenceNode<Element>
                value.loadPrev()
            }
            is Node<*> -> {
                value as Node<Element>
                value.dependentTail.load()
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun compareAndSetPrev(
            expectedValue: DependenceBackwardLink<Element>,
            newValue: DependenceBackwardLink<Element>,
        ) = when (val value = value) {
            is DependenceNode<*> -> {
                value as DependenceNode<Element>
                value.compareAndSetPrev(expectedValue, newValue)
            }
            is Node<*> -> {
                value as Node<Element>
                value.dependentTail.compareAndSet(expectedValue, newValue)
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun loadNext(): DependenceForwardLink<Element> = when (val value = value) {
            is DependenceNode<*> -> {
                value as DependenceNode<Element>
                value.loadNext()
            }
            is Node<*> -> {
                value as Node<Element>
                value.dependentHead.load()
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun compareAndSetNext(
            expectedValue: DependenceForwardLink<Element>,
            newValue: DependenceForwardLink<Element>,
        ) = when (val value = value) {
            is DependenceNode<*> -> {
                value as DependenceNode<Element>
                value.compareAndSetNext(expectedValue, newValue)
            }
            is Node<*> -> {
                value as Node<Element>
                value.dependentHead.compareAndSet(expectedValue, newValue)
            }
            else -> error("Unexpected general node: $value")
        }
        
        fun isAlive(): Boolean = nodeOrNull()?.loadNext()?.isAlive ?: true
        
        infix fun eq(other: DependenceGeneralNode<Element>) = this.value === other.value
        infix fun neq(other: DependenceGeneralNode<Element>) = this.value !== other.value
    }
    
    internal data class DependenceForwardLink<Element>(
        val node: DependenceGeneralNode<Element>,
        val isAlive: Boolean = true,
    )
    
    internal data class DependenceBackwardLink<Element>(
        val node: DependenceGeneralNode<Element>,
    )
    
    internal data class DependencePathfinder<Element>(
        val targetNode: DependenceGeneralNode<Element>,
        var primaryNode: DependenceGeneralNode<Element>,
        var secondaryNode: DependenceGeneralNode<Element>? = null,
    )
    
    internal data class DependenceWrapper<Element>(
        val node: DependenceNode<Element>?,
        val owner: Node<Element>? = null,
    )
}


// Test

private const val numberOfShots = 7

private var value: Double = 0.0

fun main() {
    // This loop does not iterate infinitely
    // because its body hangs at some iteration...
    // It's about from 50,000-th to 200.000-th iteration
    // that hangs on my laptop.
    var counter = 0
    while (true) {
        counter++
        val mutex = MyMutex<Nothing?> { _, _ -> true }
        runBlocking(Dispatchers.Default) {
            repeat(numberOfShots) {
                launch {
                    mutex.withLockFor(null) {
                        value = tanh(57.179)
                    }
                }
            }
        }
        if (counter % 100 == 0)println("Iteration $counter finished!")
    }
}