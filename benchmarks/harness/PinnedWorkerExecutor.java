package io.github.sherman.benchmarks.harness;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Pins each JMH platform worker before it can execute its first benchmark task. */
public final class PinnedWorkerExecutor extends ThreadPoolExecutor {
    private static final Linker LIBC = Linker.nativeLinker();
    private static final MethodHandle SET_AFFINITY = LIBC.downcallHandle(
            LIBC.defaultLookup().find("sched_setaffinity").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
    private final ThreadLocal<Boolean> pinned = new ThreadLocal<>();
    private final int cpu = Integer.parseInt(System.getProperty("harness.workerCpu"));
    private final String collector = System.getProperty("harness.collector");
    private final Path evidence = Path.of(System.getProperty("harness.affinityFile"));

    public PinnedWorkerExecutor(int threads, String benchmark) {
        super(threads, threads, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon(true).name(benchmark + "-jmh-worker-", 1).factory());
        var vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        if (!Boolean.parseBoolean(vm.getVMOption(collector).getValue())) {
            throw new IllegalStateException("Fork did not enable -XX:+" + collector);
        }
    }

    @Override public void execute(Runnable task) {
        var ready = new CompletableFuture<Void>();
        super.execute(() -> {
            try {
                if (pinned.get() == null) {
                    pinCurrentWorker();
                    pinned.set(true);
                }
            } catch (Throwable failure) {
                ready.completeExceptionally(failure);
                return;
            }
            ready.complete(null);
            task.run();
        });
        // Propagate setup errors to the controller before it waits on JMH's iteration barriers.
        ready.join();
    }

    private void pinCurrentWorker() throws Throwable {
        Path self = Path.of("/proc/thread-self");
        Path status = self.resolve("status");
        String inherited = allowedCpus(status);
        try (Arena arena = Arena.ofConfined()) {
            // A Linux cpu_set_t has 1024 bits. Grow it for larger CPU numbers.
            var mask = arena.allocate(Math.max(128L, (cpu / 64L + 1) * Long.BYTES), Long.BYTES);
            mask.setAtIndex(ValueLayout.JAVA_LONG, cpu / 64, 1L << (cpu % 64));
            if ((int) SET_AFFINITY.invokeExact(0, mask.byteSize(), mask) != 0) {
                throw new IllegalStateException("sched_setaffinity failed for worker CPU " + cpu);
            }
        }
        String actual = allowedCpus(status);
        if (!actual.equals(Integer.toString(cpu))) {
            throw new IllegalStateException("Expected worker CPU " + cpu + ", got " + actual);
        }
        String tid = Files.readSymbolicLink(self).getFileName().toString();
        String record = String.join("\t", tid, inherited, actual, allowedCpus(Path.of("/proc/self/status")), collector);
        Files.writeString(evidence, record + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String allowedCpus(Path status) throws IOException {
        for (String line : Files.readAllLines(status)) {
            if (line.startsWith("Cpus_allowed_list:")) {
                return line.substring(line.indexOf(':') + 1).trim();
            }
        }
        throw new IOException("Missing Cpus_allowed_list in " + status);
    }
}
