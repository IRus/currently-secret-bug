package bench;

import org.openjdk.jmh.annotations.*;
import java.util.concurrent.TimeUnit;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
public class MutexBenchmark {
    private final Workload workload = new Workload();
    private static final int BATCH = Workload.WORKERS * Workload.REPEATS;

    @Benchmark public void uncontended() { workload.uncontended(); }
    @Benchmark public void rejected() { workload.rejected(); }
    @Benchmark public void scan32() { workload.scan32(); }
    @Benchmark public void standardUncontended() { workload.standardUncontended(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int shared() { return workload.shared(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int distinct() { return workload.distinct(); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public int standardShared() { return workload.standardShared(); }
}
