package dev.vertex.engine.profiler;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToLongFunction;

/** Turns recorded data into JSON lines and into the text report. */
final class ProfilerReport {

    private static final int ROWS = 25;

    private ProfilerReport() {
    }

    static String json(final VertexProfiler.Tick tick) {
        final StringBuilder out = new StringBuilder(256);
        out.append("{\"at\":").append(tick.atMillis()).append(",\"region\":").append(tick.region())
                .append(",\"world\":").append(quote(tick.world()))
                .append(",\"x\":").append(tick.blockX()).append(",\"z\":").append(tick.blockZ())
                .append(",\"players\":").append(tick.players()).append(",\"entities\":").append(tick.entities())
                .append(",\"chunks\":").append(tick.chunks())
                .append(",\"ms\":").append(ms(tick.wallNanos())).append(",\"cpuMs\":").append(ms(tick.cpuNanos()))
                .append(",\"gcMs\":").append(tick.gcMillis()).append(",\"allocKb\":").append(tick.allocatedBytes() >> 10)
                .append(",\"sinceLastMs\":").append(ms(tick.sinceLastNanos()));
        if (tick.breakdown() != null) {
            out.append(",\"slow\":[");
            final TimerTree tree = tick.breakdown();
            final long[] self = tree.self();
            boolean first = true;
            for (int node = 0; node < tree.size; ++node) {
                if (tree.nanos[node] < 50_000L) {
                    continue; // under 0.05ms explains nothing about a slow tick
                }
                out.append(first ? "" : ",").append("{\"path\":").append(quote(path(tree, node)))
                        .append(",\"ms\":").append(ms(tree.nanos[node])).append(",\"selfMs\":").append(ms(self[node]))
                        .append(",\"calls\":").append(tree.calls[node])
                        .append(",\"longestMs\":").append(ms(tree.longest[node])).append('}');
                first = false;
            }
            out.append(']');
        }
        return out.append('}').toString();
    }

    static String text(final long nanos, final Map<Long, VertexProfiler.RegionWindow> regions,
                       final Map<String, CostTable.Cost> costs, final FlightAnalysis.Window flight, final long dropped) {
        final StringBuilder out = new StringBuilder(1 << 14);
        line(out, "Vertex profiler, %s, covering %.0f seconds", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS), nanos / 1e9);
        if (dropped > 0L) {
            line(out, "WARNING: %d tick records were dropped because the disk could not keep up", dropped);
        }
        if (flight != null && flight.cpuReadings > 0L) {
            line(out, "CPU: whole machine %.0f%%, this server %.0f%% (100%% is every core)",
                    100 * flight.machineCpu / flight.cpuReadings, 100 * flight.serverCpu / flight.cpuReadings);
        }

        line(out, "%n== Regions, busiest first ==");
        line(out, "off-CPU is tick time spent not running: waiting for a lock, for disk, for GC or for a free core.");
        final List<VertexProfiler.RegionWindow> busiest = new ArrayList<>(regions.values());
        busiest.sort(Comparator.comparingLong((VertexProfiler.RegionWindow window) -> window.wallNanos).reversed());
        for (final VertexProfiler.RegionWindow window : busiest) {
            synchronized (window) {
                region(out, window);
            }
        }

        line(out, "%n== Chunk stages, module stages, plugin events and tasks, by total time on all threads ==");
        line(out, "%10s %10s %10s %10s %10s  %s", "total ms", "cpu ms", "calls", "avg ms", "longest", "what");
        top(costs, cost -> cost.nanos.sum(), 60).forEach(entry -> {
            final CostTable.Cost cost = entry.getValue();
            line(out, "%10.1f %10.1f %10d %10.3f %10.1f  %s", cost.nanos.sum() / 1e6, cost.cpuNanos.sum() / 1e6,
                    cost.calls.sum(), cost.nanos.sum() / 1e6 / Math.max(1L, cost.calls.sum()), cost.longest.get() / 1e6, entry.getKey());
        });

        if (flight != null) {
            flight(out, flight);
        }
        return out.toString();
    }

    private static void region(final StringBuilder out, final VertexProfiler.RegionWindow window) {
        final VertexProfiler.Tick last = window.last;
        if (last == null) {
            return;
        }
        final double ticks = window.ticks;
        line(out, "%nRegion %d in %s around x %d z %d: %d players, %d entities, %d chunks", last.region(), last.world(),
                last.blockX(), last.blockZ(), last.players(), last.entities(), last.chunks());
        line(out, "  %d ticks, %.1f TPS, %.2f ms average, %.1f ms worst, %d slow, %.0f%% off-CPU, %.0f KB allocated per tick",
                window.ticks, window.sinceLastNanos == 0L ? 0.0 : Math.min(20.0, ticks * 1e9 / window.sinceLastNanos),
                window.wallNanos / 1e6 / ticks, window.longestNanos / 1e6, window.slow,
                100.0 * Math.max(0L, window.wallNanos - window.cpuNanos) / Math.max(1L, window.wallNanos),
                window.allocatedBytes / 1024.0 / ticks);
        line(out, "  %8s %8s %8s %10s %9s  %s", "tick %", "self %", "ms/tick", "calls/tick", "worst ms", "where");
        rows(out, window.tree, window.tree.self(), 0, 0, ticks);
    }

    private static void rows(final StringBuilder out, final TimerTree tree, final long[] self, final int node,
                             final int depth, final double ticks) {
        final double share = 100.0 * tree.nanos[node] / Math.max(1L, tree.nanos[0]);
        if (share < 0.1) {
            return;
        }
        line(out, "  %8.2f %8.2f %8.3f %10.2f %9.2f  %s%s", share, 100.0 * self[node] / Math.max(1L, tree.nanos[0]),
                tree.nanos[node] / 1e6 / ticks, tree.calls[node] / ticks, tree.longest[node] / 1e6,
                "  ".repeat(depth), VertexProfiler.timerName(tree.timer[node]));
        final List<Integer> children = new ArrayList<>();
        for (int child = node + 1; child < tree.size; ++child) {
            if (tree.parent[child] == node) {
                children.add(child);
            }
        }
        children.sort(Comparator.comparingLong((Integer child) -> tree.nanos[child]).reversed());
        for (final int child : children) {
            rows(out, tree, self, child, depth + 1, ticks);
        }
    }

    private static void flight(final StringBuilder out, final FlightAnalysis.Window flight) {
        final long all = Math.max(1L, flight.threads.values().stream().mapToLong(thread -> thread.samples).sum());
        line(out, "%n== Methods using the CPU, by kind of thread (%d samples) ==", all);
        top(flight.threads, thread -> thread.samples, 10).forEach(entry -> {
            final FlightAnalysis.ThreadSamples thread = entry.getValue();
            line(out, "%n%s: %.1f%% of sampled CPU", entry.getKey(), 100.0 * thread.samples / all);
            line(out, "  %% in the method itself:");
            shares(out, thread.self, thread.samples, 15);
            line(out, "  %% in the method and everything it calls:");
            shares(out, thread.total, thread.samples, ROWS);
            line(out, "  most common stacks:");
            shares(out, thread.stacks, thread.samples, 5);
        });
        waits(out, "Garbage collection pauses, everything stopped", flight.pauses);
        waits(out, "Waiting for a lock for 5 ms or more", flight.locks);
        waits(out, "Disk access of 5 ms or more", flight.files);
        line(out, "%n== What allocates the most memory (estimated MB) ==");
        top(flight.allocatedBytes, Long::longValue, ROWS).forEach(entry -> line(out, "%10.1f  %s", entry.getValue() / 1048576.0, entry.getKey()));
    }

    private static void shares(final StringBuilder out, final Map<String, Long> samples, final long of, final int rows) {
        top(samples, Long::longValue, rows).forEach(entry -> line(out, "  %6.1f%%  %s", 100.0 * entry.getValue() / of, entry.getKey()));
    }

    private static void waits(final StringBuilder out, final String title, final Map<String, long[]> waits) {
        line(out, "%n== %s ==", title);
        if (waits.isEmpty()) {
            line(out, "none");
            return;
        }
        line(out, "%8s %10s %10s  %s", "times", "total ms", "longest", "what");
        top(waits, sum -> sum[1], ROWS).forEach(entry -> line(out, "%8d %10.1f %10.1f  %s",
                entry.getValue()[0], entry.getValue()[1] / 1e6, entry.getValue()[2] / 1e6, entry.getKey()));
    }

    private static <V> List<Map.Entry<String, V>> top(final Map<String, V> from, final ToLongFunction<V> by, final int rows) {
        return from.entrySet().stream().sorted(Comparator.comparingLong(
                (Map.Entry<String, V> entry) -> by.applyAsLong(entry.getValue())).reversed()).limit(rows).toList();
    }

    private static String path(final TimerTree tree, final int node) {
        final String name = VertexProfiler.timerName(tree.timer[node]);
        return tree.parent[node] < 0 ? name : path(tree, tree.parent[node]) + " > " + name;
    }

    private static String ms(final long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1e6);
    }

    private static String quote(final String text) {
        return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static void line(final StringBuilder out, final String format, final Object... values) {
        out.append(String.format(Locale.ROOT, format, values)).append('\n');
    }
}
