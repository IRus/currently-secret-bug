# Coroutine mutex with a symmetric conflict relation

`MyMutex` admits a request when it conflicts with no earlier unfinished request, including queued waiters.
The predicate must be symmetric, stable for the lifetime of a request and safe to call concurrently.
For example, with `{ a, b -> a and b != 0 }`, masks 1 and 2 can run together. Mask 3 needs both resources.

## Review of 59a10ef

The [reproduction commit](https://github.com/IRus/currently-secret-bug/tree/1d640bf) adds benchmarks and tests to the original implementation. Six of its 15 tests fail.

| Finding | Reproduction | Fix |
| --- | --- | --- |
| [A failed try can block a compatible request](https://github.com/lounres/currently-secret-bug/blob/59a10ef/src/main/kotlin/main.kt#L199-L218) | Hold 1. In parallel, try 3 and 2. Lincheck observed both return busy. No serial order permits that result if try-lock cannot fail spuriously. | Scan before publishing. CAS on the observed head commits the successful request. An unchanged suffix can only lose nodes. |
| [A throwing predicate can strand a request](https://github.com/lounres/currently-secret-bug/blob/59a10ef/src/main/kotlin/main.kt#L221-L251) | Throw while comparing two keys. Both try and await could leave a permanent owner. During handoff, the exception escaped from the previous owner's release and the waiter remained suspended. | Run try checks before publication. Unlink a failing waiter and resume it exceptionally, including during handoff. |
| [Cancellation can leave a retained waiter](https://github.com/lounres/currently-secret-bug/blob/59a10ef/src/main/kotlin/main.kt#L346-L364) | Cancel during comparison on initial registration or transfer. The code inserted a dependency, lost the CAS and left a reference to the cancelled coroutine on the live owner. | Publish a fresh link, then check both endpoints. Cancellation, handoff and rollback compete to claim that exact link once. |

A conflict check may scan all earlier requests. With `d` dependents and `n` older requests, one release can evaluate the predicate `d × n` times, excluding retries. A broad queued request can delay otherwise compatible requests. This preserves priority among conflicting requests after publication. There is no bound on retries before publication.

The two tail atomics were redundant. Both lists are traversed from their heads, and only a removed node needs to follow its predecessor. Neither end sentinel is ever removed.

Keep the predicate cheap and non-throwing. A chain of predicate failures during handoff can trigger nested releases on the same thread. Stack usage in that case remains unbounded.

## Reproduce

Run from the repository root with the Gradle wrapper. The project selects GraalVM 17.

```sh
sh gradlew test
sh gradlew jmh --args="-prof gc -foe true -rf json -rff build/results.json"
```

Run the same commands in a separate checkout of `1d640bf` for the baseline. Its test failures are intentional. The JMH task is independent of the test task.

- [Admission and release](src/test/kotlin/MutexLincheckTest.kt) use a sequential model of held masks.
- [Suspension and cancellation](src/test/kotlin/WaiterLincheckTest.kt) use a gate that opens once both initial owners release their resources.
- [Regression and stress tests](src/test/kotlin/MutexTest.kt) cover cancellation windows, predicate failures, FIFO order, independent handoffs, head changes and overlapping masks on real dispatcher threads.

All 16 tests passed at `1db5efe`. The original seven-coroutine loop reached 250,000 iterations on each version without hanging. The two Lincheck 4.0 models explore 32 scenarios with up to 100 invocations each under sequential consistency. Lincheck logged field-offset warnings for `arg$1` during the suspension test. The tests do not establish progress or correctness under every JVM memory ordering.

## Measurements

JMH 1.37 on macOS ARM64, GraalVM Community 17.0.9, Kotlin 2.5.0 and kotlinx.coroutines 1.11.0. Each benchmark used two JVM forks, a fixed 512 MiB heap, three one-second warmups and five one-second measurements per fork. Times are mean ns/op with JMH's 99.9% error interval. Allocation is normalized bytes/op from the GC profiler.

| Workload | Original ns/op | Revised ns/op | Original B/op | Revised B/op |
| --- | ---: | ---: | ---: | ---: |
| `rejected` | 81.4 ± 5.8 | 5.8 ± 1.1 | 352 | ≈0 |
| `uncontended` | 115.1 ± 29.4 | 85.1 ± 23.5 | 352 | 288 |
| `scan32` | 394.5 ± 61.5 | 519.2 ± 49.8 | 352 | 320 |
| `shared` | 539.4 ± 110.3 | 518.7 ± 36.9 | 1033 | 581 |
| `distinct` | 510.3 ± 34.7 | 465.5 ± 78.8 | 368 | 317 |
| `standardUncontended` | 18.8 ± 4.5 | 21.6 ± 2.1 | ≈0 | ≈0 |
| `standardShared` | 199.3 ± 17.2 | 195.6 ± 38.3 | 67 | 58 |

The single-thread cases measure one try and, on success, its release. `rejected` encounters a conflicting owner immediately. `scan32` passes 32 compatible owners. The coroutine cases use seven workers on `Dispatchers.Default`, each performing 512 protected increments per batch. These include scheduling and amortized startup cost. The reported time is elapsed batch time divided by total operations. The `standard` cases use kotlinx.coroutines Mutex as a reference for one resource.

A separate three-fork run of `distinct` measured 527 ± 13 ns/op on the original code, 621 ± 59 with full rescans after failed CAS, and 500 ± 70 after skipping the previously checked suffix. The final and original intervals overlap.

For `scan32`, three additional pairs of alternating JVMs reversed the apparent slowdown. Original fork means were 574, 434 and 392 ns/op. Revised means were 459, 403 and 326 ns/op. The direction is inconclusive on this host. The clearest improvement is immediate rejection, which avoids publishing a node and allocating its links. Shared-key allocation fell by about 44% with overlapping timing intervals.
