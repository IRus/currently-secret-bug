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
    @Param("32") public String variant;
    @Param("32") public int peak;
    @Param("false") public boolean drained;
    private StrideWorkload workload;

    @Setup public void setup(BenchmarkParams params) {
        workload = new StrideWorkload(variant, peak, drained);
        if (!params.getBenchmark().endsWith(".acquire")) {
            if (peak != 32 || drained) throw new IllegalArgumentException("Need 32 live owners");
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

    @Benchmark public void rotating(Worker w) { workload.reject(w.cursor++ & 31); }

    @Benchmark public void mixed(Worker w) {
        int step = w.cursor++;
        if ((step & 1) == 0) workload.reject((step >>> 1) & 31);
        else workload.pair(w.key);
    }
}
