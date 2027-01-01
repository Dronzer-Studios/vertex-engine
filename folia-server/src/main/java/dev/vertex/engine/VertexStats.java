package dev.vertex.engine;

import ca.spottedleaf.common.time.TickData;
import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.VertexModule;
import io.papermc.paper.threadedregions.TickRegions;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.pathfinder.VertexPaths;
import org.slf4j.Logger;

/**
 * Writes {@code vertex/stats.json} once a second: what the server and its modules are doing, for
 * dashboards. Counts and times are totals since the start; whoever reads them makes rates of two
 * readings. {@code -Dvertex.stats=false} turns it off.
 */
public final class VertexStats {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MOST_REGIONS = 60;

    private static final Map<String, Supplier<? extends Map<String, ? extends Number>>> SOURCES = new ConcurrentHashMap<>();

    static final LongAdder MOB_TICKS_SAVED = new LongAdder();
    static final LongAdder READS = new LongAdder();
    static final LongAdder READ_NANOS = new LongAdder();
    static final LongAdder READ_BYTES = new LongAdder();
    static final LongAdder WRITES = new LongAdder();
    static final LongAdder WRITE_NANOS = new LongAdder();
    static final LongAdder WRITE_BYTES = new LongAdder();
    static final LongAdder STORE_ERRORS = new LongAdder();

    private VertexStats() {
    }

    static void register(final String module, final Supplier<? extends Map<String, ? extends Number>> source) {
        SOURCES.put(module, source);
    }

    static void start(final Path folder, final List<VertexModule> modules) {
        if ("false".equals(System.getProperty("vertex.stats"))) {
            return;
        }
        final Path file = folder.resolve("stats.json");
        final Path half = folder.resolve("stats.json.tmp");
        final long started = System.currentTimeMillis();
        Thread.ofPlatform().name("Vertex stats").daemon().start(() -> {
            boolean failed = false;
            while (true) {
                try {
                    TimeUnit.SECONDS.sleep(1);
                    Files.createDirectories(folder);
                    Files.writeString(half, json(started, modules));
                    Files.move(half, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    failed = false;
                } catch (final InterruptedException e) {
                    return;
                } catch (final IOException | RuntimeException e) {
                    if (!failed) {
                        LOGGER.warn("[VertexEngine] could not write " + file, e);
                    }
                    failed = true;
                }
            }
        });
    }

    private record Region(String world, int x, int z, double tps, double millis, double load, int players, int entities, int chunks, int level) {
    }

    private static String json(final long started, final List<VertexModule> modules) {
        final StringBuilder out = new StringBuilder(4096);
        final Runtime runtime = Runtime.getRuntime();
        final double cpu = ManagementFactory.getOperatingSystemMXBean() instanceof final com.sun.management.OperatingSystemMXBean os
            ? os.getProcessCpuLoad() : -1.0;
        long collections = 0;
        long collecting = 0;
        for (final GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            collections += Math.max(0, bean.getCollectionCount());
            collecting += Math.max(0, bean.getCollectionTime());
        }
        out.append("{\"now\":").append(System.currentTimeMillis()).append(",\"started\":").append(started)
            .append(",\"cores\":").append(runtime.availableProcessors()).append(",\"cpu\":").append(number(cpu))
            .append(",\"heap\":[").append(runtime.totalMemory() - runtime.freeMemory()).append(',').append(runtime.maxMemory())
            .append("],\"gc\":[").append(collections).append(',').append(collecting).append("],\"modules\":{");
        String between = "";
        for (final VertexModule module : modules) {
            out.append(between).append(quote(module.id())).append(":{\"version\":").append(quote(module.version()));
            final Supplier<? extends Map<String, ? extends Number>> source = SOURCES.get(module.id());
            if (source != null) {
                try {
                    source.get().forEach((name, value) -> out.append(',').append(quote(name)).append(':').append(number(value.doubleValue())));
                } catch (final Throwable e) {
                    LOGGER.error("[VertexEngine] " + module.id() + " failed to give its numbers; it is not asked again", e);
                    SOURCES.remove(module.id());
                }
            }
            out.append('}');
            between = ",";
        }
        final long[] paths = VertexPaths.counts();
        final long[] circuits = net.minecraft.world.level.redstone.VertexCircuits.totals();
        out.append("},\"circuits\":{\"updates\":").append(circuits[0]).append(",\"ticks\":").append(circuits[1]).append(",\"written\":").append(circuits[2])
            .append(",\"asked\":").append(circuits[3]);
        out.append("},\"paths\":{\"found\":").append(paths[0]).append(",\"nanos\":").append(paths[1]).append(",\"left\":").append(paths[2])
            .append("},\"store\":{\"reads\":").append(READS.sum()).append(",\"readNanos\":").append(READ_NANOS.sum())
            .append(",\"readBytes\":").append(READ_BYTES.sum()).append(",\"writes\":").append(WRITES.sum())
            .append(",\"writeNanos\":").append(WRITE_NANOS.sum()).append(",\"writeBytes\":").append(WRITE_BYTES.sum())
            .append(",\"errors\":").append(STORE_ERRORS.sum())
            .append("},\"spawns\":{\"chunks\":").append(VertexSpawning.CHUNKS.sum()).append(",\"byHelpers\":").append(VertexSpawning.BY_HELPERS.sum())
            .append(",\"found\":").append(VertexSpawning.FOUND.sum()).append(",\"nanos\":").append(VertexSpawning.NANOS.sum())
            .append(",\"checked\":").append(VertexSpawning.CHECKED.sum()).append(",\"wrong\":").append(VertexSpawning.WRONG.sum())
            .append("},\"tracker\":{\"entities\":").append(VertexTracker.ENTITIES.sum()).append(",\"byHelpers\":").append(VertexTracker.BY_HELPERS.sum())
            .append(",\"left\":").append(VertexTracker.LEFT.sum()).append(",\"packets\":").append(VertexTracker.PACKETS.sum())
            .append(",\"nanos\":").append(VertexTracker.NANOS.sum())
            .append("},\"mobTicksSaved\":").append(MOB_TICKS_SAVED.sum());
        final MinecraftServer server = MinecraftServer.getServer();
        if (server != null && server.getPlayerList() != null) {
            regions(out, server);
        }
        return out.append('}').toString();
    }

    private static void regions(final StringBuilder out, final MinecraftServer server) {
        final long now = System.nanoTime();
        final List<Region> regions = new ArrayList<>();
        int entities = 0;
        int chunks = 0;
        for (final ServerLevel level : server.getAllLevels()) {
            final String world = level.dimension().identifier().toString();
            level.regioniser.computeForAllRegionsUnsynchronised(region -> {
                final TickData.TickReportData report = region.getData().getRegionSchedulingHandle().getTickReport5s(now);
                final ChunkPos center = region.getCenterChunk();
                if (report == null || center == null) {
                    return; // Gone, or has not ticked yet.
                }
                final TickRegions.RegionStats stats = region.getData().getRegionStats();
                regions.add(new Region(world, center.getMiddleBlockX(), center.getMiddleBlockZ(), report.tpsData().segmentAll().average(),
                    report.timePerTickData().segmentAll().average() / 1.0E6, report.utilisation(), stats.getPlayerCount(), stats.getEntityCount(),
                    stats.getChunkCount(), VertexEntities.savingOf(region.id)));
            });
        }
        double load = 0.0;
        double lowest = 20.0;
        int saving = 0;
        for (final Region region : regions) {
            entities += region.entities;
            chunks += region.chunks;
            load += region.load;
            lowest = Math.min(lowest, region.tps);
            saving += region.level > 1 ? 1 : 0;
        }
        regions.sort((a, b) -> Double.compare(b.millis, a.millis));
        out.append(",\"players\":").append(server.getPlayerCount()).append(",\"maxPlayers\":").append(server.getMaxPlayers())
            .append(",\"threads\":").append(TickRegions.getScheduler().getTotalThreadCount())
            .append(",\"tickLoad\":").append(number(load)).append(",\"lowestTps\":").append(number(lowest))
            .append(",\"entities\":").append(entities).append(",\"chunks\":").append(chunks)
            .append(",\"regionCount\":").append(regions.size()).append(",\"regionsSaving\":").append(saving).append(",\"regions\":[");
        for (int i = 0; i < Math.min(MOST_REGIONS, regions.size()); i++) {
            final Region r = regions.get(i);
            out.append(i == 0 ? "" : ",").append('[').append(quote(r.world)).append(',').append(r.x).append(',').append(r.z).append(',')
                .append(number(r.tps)).append(',').append(number(r.millis)).append(',').append(number(r.load)).append(',').append(r.players)
                .append(',').append(r.entities).append(',').append(r.chunks).append(',').append(r.level).append(']');
        }
        out.append(']');
    }

    private static String number(final double value) {
        if (!Double.isFinite(value)) {
            return "0";
        }
        return value == Math.rint(value) && Math.abs(value) < 1.0E15 ? Long.toString((long)value) : Double.toString(Math.round(value * 1000.0) / 1000.0);
    }

    private static String quote(final String text) {
        final StringBuilder out = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < ' ') {
                out.append(String.format("\\u%04x", (int)c));
            } else {
                out.append(c);
            }
        }
        return out.append('"').toString();
    }
}
