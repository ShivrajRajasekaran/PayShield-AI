package com.payshield.common.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.stereotype.Component;

/**
 * {@code container.memory.used} / {@code container.memory.limit} (bytes) from the Linux cgroup: what the platform actually
 * enforces (heap + metaspace + code cache + thread stacks + native), unlike the JVM heap gauges. Registers nothing outside a
 * cgroup (e.g. on a Windows or macOS developer machine).
 */
@Component
class ContainerMemoryMetrics implements MeterBinder {
    private record Source(Path used, Path limit) {}
    private static final Source V2 = new Source(Path.of("/sys/fs/cgroup/memory.current"), Path.of("/sys/fs/cgroup/memory.max"));
    private static final Source V1 = new Source(Path.of("/sys/fs/cgroup/memory/memory.usage_in_bytes"),
                                                Path.of("/sys/fs/cgroup/memory/memory.limit_in_bytes"));

    @Override
    public void bindTo(MeterRegistry registry) {
        Source s = Files.isReadable(V2.used()) ? V2 : Files.isReadable(V1.used()) ? V1 : null;
        if (s == null) return;
        Gauge.builder("container.memory.used", s, src -> read(src.used())).baseUnit("bytes")
            .description("Memory charged to this container's cgroup").register(registry);
        Gauge.builder("container.memory.limit", s, src -> read(src.limit())).baseUnit("bytes")
            .description("Container memory limit (NaN when unlimited)").register(registry);
    }

    static double read(Path p) {
        try {
            String v = Files.readString(p).trim();
            return v.equals("max") ? Double.NaN : Double.parseDouble(v);
        } catch (IOException | NumberFormatException e) {
            return Double.NaN;
        }
    }
}
