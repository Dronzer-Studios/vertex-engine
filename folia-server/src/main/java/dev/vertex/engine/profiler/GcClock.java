package dev.vertex.engine.profiler;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;

/** Milliseconds the JVM has spent stopped for garbage collection since it started. */
final class GcClock {

    private static final List<GarbageCollectorMXBean> PAUSING = pausing();

    private GcClock() {
    }

    /** Leaves out the collectors that report concurrent work, during which the server still runs. */
    private static List<GarbageCollectorMXBean> pausing() {
        final List<GarbageCollectorMXBean> all = ManagementFactory.getGarbageCollectorMXBeans();
        final List<GarbageCollectorMXBean> named = all.stream().filter(bean -> bean.getName().contains("Pauses")).toList();
        return !named.isEmpty() ? named : all.stream()
                .filter(bean -> !bean.getName().contains("Concurrent") && !bean.getName().contains("Cycles")).toList();
    }

    static long pausedMillis() {
        long total = 0L;
        for (final GarbageCollectorMXBean bean : PAUSING) {
            total += Math.max(0L, bean.getCollectionTime());
        }
        return total;
    }
}
