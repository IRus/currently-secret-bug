package bench;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.ThreadParams;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
public class PrimitiveBenchmark {
    @Param({"My", "Hybrid", "Striped", "Linked", "Segment"}) public String implementation;
    private PrimitiveWorkload workload;

    @Setup public void setup(BenchmarkParams params) {
        String name = params.getBenchmark();
        workload = new PrimitiveWorkload(implementation, name.substring(name.lastIndexOf('.') + 1));
    }

    @State(Scope.Thread)
    public static class Worker {
        int key, cursor;
        @Setup public void setup(ThreadParams t) {
            cursor = t.getThreadIndex();
            key = -1 - cursor;
        }
    }

    @Benchmark public void acquire(Worker w) { workload.acquire(w.key); }
    @Benchmark public void live32(Worker w) { workload.acquire(w.key); }
    @Benchmark public void afterPeak(Worker w) { workload.acquire(w.key); }
    @Benchmark public void rejected() { workload.reject(0); }
    @Benchmark public void rotating(Worker w) { workload.reject(w.cursor++ & 31); }
    @Benchmark @OperationsPerInvocation(128) public void chain() { workload.queue(false); }
    @Benchmark @OperationsPerInvocation(128) public void fanOut() { workload.queue(true); }
    @Benchmark @OperationsPerInvocation(7*512) public void masks() { workload.parallelMasks(); }
}
