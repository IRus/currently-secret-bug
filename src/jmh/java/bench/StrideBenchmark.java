package bench;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.ThreadParams;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
public class StrideBenchmark {
    @Param("TRIM") public String variant;
    @Param("32") public int peak;
    @Param("LIVE") public Population population;
    private StrideWorkload workload;

    @Setup public void setup(BenchmarkParams params) {
        String method = params.getBenchmark();
        int batch = method.endsWith(".burst32") ? 32 : method.endsWith(".burst1024") ? 1024 : 0;
        if (batch > 0 && params.getThreads() != 1) throw new IllegalArgumentException("Single-thread burst");
        workload = new StrideWorkload(variant, batch == 0 ? peak : 0, population, batch);
        if (method.endsWith(".rotating") || method.endsWith(".mixed")) {
            if (peak != 32 || population != Population.LIVE) throw new IllegalArgumentException("Need 32 live owners");
            workload.reject(0);
            workload.reject(1);
        }
    }

    @State(Scope.Thread)
    public static class Worker {
        int key, cursor;

        @Setup public void setup(ThreadParams thread) {
            cursor = thread.getThreadIndex();
            key = -1 - cursor; // Each worker owns a distinct cached Integer outside the occupied range.
        }
    }

    @Benchmark public void acquire(Worker w) { workload.pair(w.key); }

    @TearDown public void checkAfterBurst() { workload.checkAfterBurst(); }

    @Benchmark @OperationsPerInvocation(32)
    public void burst32() { workload.burst(); }

    @Benchmark @OperationsPerInvocation(1024)
    public void burst1024() { workload.burst(); }

    @Benchmark public void rotating(Worker w) { workload.reject(w.cursor++ & 31); }

    @Benchmark public void mixed(Worker w) {
        int step = w.cursor++;
        if ((step & 1) == 0) workload.reject((step >>> 1) & 31);
        else workload.pair(w.key);
    }
}
