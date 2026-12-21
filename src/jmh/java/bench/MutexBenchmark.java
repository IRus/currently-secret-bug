package bench;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import java.util.concurrent.TimeUnit;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
public class MutexBenchmark {
    @State(Scope.Thread)
    public static class Subject {
        @Param({"MY", "GRAPH", "LAZY", "VERTEX", "HYBRID", "STRIPED", "LINKED", "SEGMENT"})
        public Implementation implementation;
        Workload workload;

        @Setup public void setup(BenchmarkParams params) {
            workload = new Workload(implementation);
            if (params.getBenchmark().endsWith(".afterPeak")) workload.drainPeak();
        }
    }

    private final Workload standard = new Workload(Implementation.MY);
    private static final int BATCH = Workload.WORKERS * Workload.REPEATS;

    @Benchmark public void uncontended(Subject s) { s.workload.uncontended(); }
    @Benchmark public void afterPeak(Subject s) { s.workload.uncontended(); }
    @Benchmark public void rejected(Subject s) { s.workload.rejected(); }
    // A compatible permanent owner takes this thread's preferred slot. Each retry sees a new blocker.
    @Benchmark public void displaced(Subject s) { s.workload.displacedCycle(); }
    @Benchmark public void occasional(Subject s) { s.workload.occasionalConflict(); }
    @Benchmark public void scan32(Subject s) { s.workload.scan32(); }
    @Benchmark public void standardUncontended() { standard.standardUncontended(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int shared(Subject s) { return s.workload.shared(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int distinct(Subject s) { return s.workload.distinct(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int masks(Subject s) { return s.workload.masks(); }

    @Benchmark @OperationsPerInvocation(Workload.QUEUED)
    public int backlog(Subject s) { return s.workload.backlog(); }

    @Benchmark @OperationsPerInvocation(Workload.QUEUED)
    public int fanOut(Subject s) { return s.workload.fanOut(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int standardShared() { return standard.standardShared(); }
}
