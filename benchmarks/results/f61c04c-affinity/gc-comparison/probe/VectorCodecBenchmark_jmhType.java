package io.github.sherman.bitpacking.jmh_generated;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class VectorCodecBenchmark_jmhType extends VectorCodecBenchmark_jmhType_B3 {
    private static void pinWorker() {
        var linker = Linker.nativeLinker();
        var setter = linker.downcallHandle(linker.defaultLookup().find("sched_setaffinity").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        try (var arena = Arena.ofConfined()) {
            var mask = arena.allocate(128, 8);
            mask.set(ValueLayout.JAVA_LONG, 0, 1L << 2);
            if ((int) setter.invokeExact(0, mask.byteSize(), mask) != 0) {
                throw new IllegalStateException("Could not pin benchmark worker");
            }
        } catch (Throwable cause) {
            throw new IllegalStateException(cause);
        }
    }

    private static String field(List<String> status, String key) {
        return status.stream().filter(s -> s.startsWith(key)).findFirst().orElseThrow().substring(key.length()).trim();
    }

    @Override public void setup() {
        pinWorker();
        super.setup();
        try (var tasks = Files.list(Path.of("/proc/self/task"))) {
            String worker = Files.readSymbolicLink(Path.of("/proc/thread-self")).getFileName().toString();
            var rows = new ArrayList<String>();
            for (Path task : tasks.toList()) {
                List<String> status;
                try {
                    status = Files.readAllLines(task.resolve("status"));
                } catch (NoSuchFileException vanished) {
                    continue;
                }
                String tid = task.getFileName().toString();
                rows.add(String.join("\t", tid, field(status, "Name:"), field(status, "Cpus_allowed_list:"),
                        Boolean.toString(tid.equals(worker))));
            }
            Files.write(Path.of(System.getProperty("probe.masks")), rows);
        } catch (IOException cause) {
            throw new IllegalStateException(cause);
        }
    }
}
