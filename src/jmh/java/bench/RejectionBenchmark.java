package bench;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.ThreadParams;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
public class RejectionBenchmark {
    @Param({"MY", "STRIPED"})
    public Implementation implementation;
    @Param({"-1"})
    public int ownerSlot;
    private Workload workload;
    private Workload rotated;

    @Setup public void setup() throws Exception {
        // Use the opposite stripe for one worker. In shared runs the owner slot must be
        // independent of which worker wins setup. It changes the length of the scan.
        var task = new FutureTask<>(() -> new Workload[]{
                new Workload(implementation, true), new Workload(implementation, true)
        });
        long slot = ownerSlot < 0 ? (Thread.currentThread().getId() + 4) & 7 : ownerSlot;
        for (int i = 0; i < 64; i++) {
            Thread owner = new Thread(task);
            if ((owner.getId() & 7) == slot) {
                owner.start();
                Workload[] workloads = task.get();
                workload = workloads[0];
                rotated = workloads[1];
                // Only touches the mutex holding keys 0..31, used by rotating, mixed and afterMiss.
                workload.rejectHeld(0);
                rotated.rejectHeld(0);
                rotated.rejectHeld(1);
                return;
            }
        }
        throw new IllegalStateException("Could not select an independent stripe");
    }

    @State(Scope.Thread)
    public static class Cursor {
        int key, worker;
        @Setup public void setup(ThreadParams thread) { key = worker = thread.getThreadIndex(); }
    }

    @Benchmark public void foreign() { workload.rejected(); }

    // A cached hit on one fixed key cannot cover all 32 owners.
    @Benchmark public void rotating(Cursor cursor) {
        workload.rejectHeld(cursor.key++ & 31);
    }

    @Benchmark public void mixed(Cursor cursor) {
        int request = cursor.key++;
        if ((request & 1) == 0) workload.rejectHeld((request >>> 1) & 31);
        else workload.compatibleAfterScan(32 + cursor.worker);
    }

    @Benchmark public void compatible(Cursor cursor) { workload.independent(cursor.worker); }

    @Benchmark public void afterMiss(Cursor cursor) { workload.compatibleAfterScan(32 + cursor.worker); }

    @Benchmark public void afterRotation(Cursor cursor) { rotated.compatibleAfterScan(32 + cursor.worker); }

    @Benchmark public void cycle(Cursor cursor) { workload.acquireRejectRelease(cursor.worker); }
}
