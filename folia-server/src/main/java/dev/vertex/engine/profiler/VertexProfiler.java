package dev.vertex.engine.profiler;

import ca.spottedleaf.leafprofiler.LProfilerRegistry;
import ca.spottedleaf.profiler.ProfilerRegistry;
import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.Profiling;
import io.papermc.paper.threadedregions.TickRegions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

/**
 * An always-on profiler for every region tick and for the work around it.
 *
 * <p>Tick threads only ever fill arrays they own and offer a record to a bounded queue. Formatting
 * and disk access happen on one daemon thread; if it falls behind, records are dropped and the
 * number dropped is reported, because a profiler that can stall a tick measures itself.
 */
public final class VertexProfiler {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final int REPORTS_KEPT = 1500;
    /** Ticks between looking up where a region is. */
    private static final long CENTER_EVERY = 200L;

    private static volatile VertexProfiler instance;

    /** One finished tick. {@code breakdown} is null unless the tick was slow. */
    record Tick(long atMillis, long region, String world, int blockX, int blockZ, int players, int entities, int chunks,
                long wallNanos, long cpuNanos, long allocatedBytes, long gcMillis, long sinceLastNanos,
                TimerTree breakdown) {}

    /** Everything one region did since the last report. */
    static final class RegionWindow {
        final TimerTree tree = new TimerTree();
        ChunkPos center;
        Tick last;
        long ticks;
        long slow;
        long wallNanos;
        long cpuNanos;
        long allocatedBytes;
        long longestNanos;
        long sinceLastNanos;
    }

    private final Path directory;
    private final ProfilerConfig config;
    private final ProfilerLog log;
    private final FlightAnalysis flight;
    private final BlockingQueue<Tick> queue = new ArrayBlockingQueue<>(8192);
    private final AtomicLong dropped = new AtomicLong();
    private final CostTable costs = new CostTable();
    private volatile Map<Long, RegionWindow> regions = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastTickStart = new ConcurrentHashMap<>();
    private volatile String latest = "The first report is not ready yet.";
    private volatile boolean stopping;
    private final Thread writer = new Thread(this::write, "Vertex Profiler");

    private VertexProfiler(final Path directory, final ProfilerConfig config) throws IOException {
        this.directory = directory;
        this.config = config;
        this.log = new ProfilerLog(directory.resolve("logs"), config.maxLogBytes());
        FlightAnalysis analysis = null;
        if (config.flightRecorder()) {
            try {
                analysis = new FlightAnalysis(config.maxRecordingMegabytes(), directory.resolve("recording").toAbsolutePath());
                analysis.start();
            } catch (Exception | LinkageError e) {
                LOGGER.warn("[VertexProfiler] Flight Recorder is unavailable: no method, GC or lock data", e);
                analysis = null;
            }
        }
        this.flight = analysis;
    }

    /** Called once, before worlds load. A failure here must never stop the server from starting. */
    public static void boot(final Path vertexDirectory) {
        try {
            final Path directory = Files.createDirectories(vertexDirectory.resolve("profiler"));
            final ProfilerConfig config = ProfilerConfig.load(directory);
            if (!config.enabled()) {
                LOGGER.info("[VertexProfiler] off (enabled=false in {})", directory.resolve("profiler.properties"));
                return;
            }
            final VertexProfiler profiler = new VertexProfiler(directory, config);
            profiler.writer.setDaemon(true);
            profiler.writer.start();
            instance = profiler;
            // Modules time themselves with nanoTime only, so their rows have no CPU figure.
            Profiling.install((module, stage, nanos) -> profiler.costs.add("module " + module + ": " + stage, nanos, 0L));
            LOGGER.info("[VertexProfiler] recording every region tick to {}; Flight Recorder {}", directory,
                    profiler.flight == null ? "off" : profiler.flight.seesNativeCode()
                            ? "on, including native code" : "on, Java code only");
        } catch (Exception | LinkageError e) {
            LOGGER.error("[VertexProfiler] could not start; the server runs on without it", e);
        }
    }

    public static VertexProfiler get() {
        return instance;
    }

    public static boolean enabled() {
        return instance != null;
    }

    /** Flushes what is queued. Called when the server stops. */
    public static void shutdown() {
        final VertexProfiler profiler = instance;
        if (profiler == null) {
            return;
        }
        instance = null;
        Profiling.install(null);
        profiler.stopping = true;
        profiler.writer.interrupt();
        try {
            profiler.writer.join(5000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (profiler.flight != null) {
            profiler.flight.close();
        }
    }

    // ---- tick threads

    public static void beginTick(final TickRecorder recorder) {
        if (instance != null) {
            recorder.beginTick();
        }
    }

    public static void endTick(final TickRecorder recorder, final TickRegions.TickRegionData region) {
        final long cpu = recorder.cpuNanos();
        final long allocated = recorder.allocatedBytes();
        final long wall = recorder.endTick();
        final VertexProfiler profiler = instance;
        if (wall < 0L || profiler == null) {
            return;
        }
        final long start = System.nanoTime() - wall;
        final long id = region.region.id;
        final Long previous = profiler.lastTickStart.put(id, start);
        final TickRegions.RegionStats stats = region.getRegionStats();
        final boolean slow = wall >= profiler.config.slowTickNanos();
        final RegionWindow window = profiler.regions.computeIfAbsent(id, ignored -> new RegionWindow());
        if (window.ticks % CENTER_EVERY == 0) {
            window.center = region.region.getCenterChunk(); // sorts every chunk in the region
        }
        final ChunkPos center = window.center;
        final Tick tick = new Tick(System.currentTimeMillis(), id, region.world.getWorld().getName(),
                center == null ? 0 : center.getMiddleBlockX(), center == null ? 0 : center.getMiddleBlockZ(),
                stats.getPlayerCount(), stats.getEntityCount(), stats.getChunkCount(),
                wall, cpu, allocated, recorder.gcMillis(), previous == null ? 0L : start - previous,
                slow ? recorder.tree.copy() : null);

        synchronized (window) { // contended only while a report is being written
            window.tree.merge(recorder.tree);
            window.last = tick;
            ++window.ticks;
            window.slow += slow ? 1L : 0L;
            window.wallNanos += wall;
            window.cpuNanos += cpu;
            window.allocatedBytes += allocated;
            window.longestNanos = Math.max(window.longestNanos, wall);
            window.sinceLastNanos += tick.sinceLastNanos();
        }
        if ((slow || profiler.config.everyTick()) && !profiler.queue.offer(tick)) {
            profiler.dropped.incrementAndGet();
        }
    }

    // ---- any thread

    /** Work in progress on the calling thread, or null while the profiler is off. */
    public record Span(long wallStart, long cpuStart) {}

    public static Span begin() {
        return instance == null ? null : new Span(System.nanoTime(), ThreadCost.cpuNanos());
    }

    /** The parts of the name are joined only once there is something to record. */
    public static void end(final Span span, final String kind, final String owner, final String what) {
        final VertexProfiler profiler = instance;
        if (span != null && profiler != null) {
            profiler.costs.add(kind + " " + owner + ": " + what, System.nanoTime() - span.wallStart(),
                    ThreadCost.cpuNanos() - span.cpuStart());
        }
    }

    /** A chunk stage may finish on another thread; its CPU time is then unknown and left out. */
    public static void endStage(final Span span, final CompletableFuture<?> work, final String stage) {
        if (span == null) {
            return;
        }
        if (work.isDone()) {
            end(span, "chunk", "stage", stage);
            return;
        }
        work.whenComplete((result, failure) -> {
            final VertexProfiler profiler = instance;
            if (profiler != null) {
                profiler.costs.add("chunk stage: " + stage + " (finished on another thread)", System.nanoTime() - span.wallStart(), 0L);
            }
        });
    }

    // ---- commands

    public String latestReport() {
        return this.latest;
    }

    public Path directory() {
        return this.directory;
    }

    /** Writes the last hour of raw recording; null when Flight Recorder is off. */
    public Path dumpRecording() throws IOException {
        if (this.flight == null) {
            return null;
        }
        final Path file = this.directory.resolve("recording-" + STAMP.format(LocalDateTime.now()) + ".jfr");
        this.flight.dump(file);
        return file;
    }

    // ---- writer thread

    private void write() {
        final long every = TimeUnit.SECONDS.toNanos(this.config.reportSeconds());
        long windowStart = System.nanoTime();
        while (true) {
            final boolean last = this.stopping;
            try {
                final Tick tick = last ? this.queue.poll() : this.queue.poll(1L, TimeUnit.SECONDS);
                if (tick != null) {
                    this.log.line(ProfilerReport.json(tick));
                }
                final long now = System.nanoTime();
                if (now - windowStart >= every || last && tick == null) {
                    this.report(now - windowStart);
                    windowStart = now;
                    this.log.flush();
                }
                if (last && tick == null) {
                    this.log.close();
                    return;
                }
            } catch (InterruptedException e) {
                // shutdown() wakes the thread; the loop sees `stopping` and drains the queue
            } catch (Exception e) {
                LOGGER.error("[VertexProfiler] could not write profiler data", e);
                if (last) {
                    return;
                }
                windowStart = System.nanoTime();
            }
        }
    }

    private void report(final long nanos) throws IOException {
        final Map<Long, RegionWindow> window = this.regions;
        this.regions = new ConcurrentHashMap<>();
        this.lastTickStart.keySet().retainAll(window.keySet());
        this.latest = ProfilerReport.text(nanos, window, this.costs.drain(),
                this.flight == null ? null : this.flight.drain(), this.dropped.getAndSet(0L));
        final Path reports = Files.createDirectories(this.directory.resolve("reports"));
        Files.writeString(reports.resolve("report-" + STAMP.format(LocalDateTime.now()) + ".txt"), this.latest);
        Files.writeString(this.directory.resolve("latest.txt"), this.latest);
        final List<Path> old;
        try (Stream<Path> files = Files.list(reports)) {
            old = files.sorted().toList();
        }
        for (final Path file : old.subList(0, Math.max(0, old.size() - REPORTS_KEPT))) {
            Files.delete(file);
        }
    }

    static String timerName(final int timer) {
        final ProfilerRegistry.ProfilerEntry entry = LProfilerRegistry.GLOBAL_REGISTRY.getById(timer);
        return entry == null ? "timer " + timer : entry.name()
                .replaceAll("ResourceKey\\[[^/\\]]*/ (?:minecraft:)?([^\\]]+)]", "$1")
                .replace("net.minecraft.network.protocol.", "");
    }
}
