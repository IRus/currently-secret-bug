import com.sun.management.ThreadMXBean;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicReferenceArray;

// Run in source-file mode on the same classpath as JMH, outside the throughput trials.
class BankBytes {
    private static final Object[] banks = new Object[4096];

    public static void main(String[] args) throws Throwable {
        Class<?> type = Class.forName("StripedVertexMutex$Bank");
        var factory = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                .findConstructor(type, MethodType.methodType(void.class, long.class))
                .asType(MethodType.methodType(Object.class, long.class));
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        bean.setThreadAllocatedMemoryEnabled(true);
        long[] samples = new long[5];
        // The preallocated sink makes all banks escape. invokeExact passes the index unboxed.
        for (int n = -5; n < samples.length; n++) {
            long start = bean.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < banks.length; i++) banks[i] = factory.invokeExact(8L * i);
            long bytes = bean.getCurrentThreadAllocatedBytes() - start;
            if (n >= 0) samples[n] = bytes;
        }
        var slots = type.getDeclaredField("slots");
        slots.setAccessible(true);
        int length = ((AtomicReferenceArray<?>) slots.get(banks[0])).length();
        for (long bytes : samples) System.out.printf("%d,%d,%d%n", length, banks.length, bytes);
    }
}
