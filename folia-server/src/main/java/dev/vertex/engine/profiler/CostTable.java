package dev.vertex.engine.profiler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/** Named work that any thread can record: chunk stages, plugin events, plugin tasks, commands. */
final class CostTable {

    static final class Cost {
        final LongAdder calls = new LongAdder();
        final LongAdder nanos = new LongAdder();
        final LongAdder cpuNanos = new LongAdder();
        final LongAccumulator longest = new LongAccumulator(Long::max, 0L);
    }

    private volatile Map<String, Cost> costs = new ConcurrentHashMap<>();

    void add(final String name, final long nanos, final long cpuNanos) {
        final Cost cost = this.costs.computeIfAbsent(name, ignored -> new Cost());
        cost.calls.increment();
        cost.nanos.add(nanos);
        cost.cpuNanos.add(cpuNanos);
        cost.longest.accumulate(nanos);
    }

    /** What was recorded since the last call. A writer racing the swap may land in either window. */
    Map<String, Cost> drain() {
        final Map<String, Cost> drained = this.costs;
        this.costs = new ConcurrentHashMap<>();
        return drained;
    }
}
