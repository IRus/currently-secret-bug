package bench;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.ThreadParams;
import java.util.concurrent.TimeUnit;

// All workers share 32 live owners. Run with -t 1, -t 4 and -t 8 separately.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
public class RegistrationBenchmark {
    @Param({"MY", "GRAPH", "LAZY", "VERTEX", "HYBRID", "STRIPED", "LINKED", "SEGMENT"})
    public Implementation implementation;
    @Param({"false"})
    public boolean tryOwners;
    private Workload workload;

    @Setup public void setup() { workload = new Workload(implementation, tryOwners); }

    @State(Scope.Thread)
    public static class Worker {
        int key, cursor;

        @Setup public void setup(ThreadParams thread) { cursor = thread.getThreadIndex(); key = 32 + cursor; }
    }

    @Benchmark public void independent(Worker worker) { workload.independent(worker.key); }

    @Benchmark public void rejected() { workload.rejected(); }

    @Benchmark public void rotating(Worker worker) { workload.rejectHeld(worker.cursor++ & 31); }

    @Benchmark public void compatible(Worker worker) { workload.compatibleAfterScan(worker.key); }

    @Benchmark public void conflict() { workload.conflictAfterScan(); }
}
