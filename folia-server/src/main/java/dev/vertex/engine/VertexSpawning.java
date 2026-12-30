package dev.vertex.engine;

import com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent;
import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.bukkit.craftbukkit.util.CraftSpawnCategory;
import org.bukkit.entity.SpawnCategory;
import org.slf4j.Logger;

/**
 * Finds the places where mobs spawn in two steps. First every chunk is searched without changing
 * anything, on several threads if a module allows it. Nearly all searches end with no place. The
 * region's own thread then repeats the few others, with the same random numbers and against the mob
 * caps as they are by then, and only that spawns anything.
 *
 * <p>While the search runs the region's thread takes part in it and does nothing else, so nothing the
 * helpers look at changes. {@code -Dvertex.spawns=stock} leaves all of it to the server's own code,
 * {@code -Dvertex.spawns.check=true} repeats every search on the region's thread and compares.
 */
public final class VertexSpawning {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean STOCK = "stock".equals(System.getProperty("vertex.spawns"));
    private static final boolean CHECK = Boolean.getBoolean("vertex.spawns.check");
    /** Chunks a thread takes at a time: few, as the region waits for the slowest. */
    private static final int BATCH = 8;
    private static final int MOST_HELPERS = Math.max(0, Runtime.getRuntime().availableProcessors() - 1);
    private static final int CLOSED = 1 << 30;

    private static final LinkedBlockingQueue<Round> ROUNDS = new LinkedBlockingQueue<>();
    private static int helpers;

    static final LongAdder CHUNKS = new LongAdder();
    static final LongAdder FOUND = new LongAdder();
    static final LongAdder NANOS = new LongAdder();
    static final LongAdder BY_HELPERS = new LongAdder();
    static final LongAdder CHECKED = new LongAdder();
    static final LongAdder WRONG = new LongAdder();

    private VertexSpawning() {
    }

    /** Spawns in all chunks of the list, or returns {@code false} when the server's own code has to. */
    public static boolean spawn(final ServerLevel level, final List<LevelChunk> chunks, final List<MobCategory> categories,
                                final NaturalSpawner.SpawnState state, final RegionizedWorldData data) {
        // Listeners expect to be asked about every place on the region's thread.
        if (STOCK || !level.paperConfig().entities.spawning.perPlayerMobSpawns || PreCreatureSpawnEvent.getHandlerList().getRegisteredListeners().length != 0) {
            return false;
        }
        if (chunks.isEmpty() || categories.isEmpty()) {
            return true;
        }
        final long begun = System.nanoTime();
        final Round round = new Round(level, chunks, categories, data);
        final int wanted = Math.min(Math.min(data.vertexHelpers, MOST_HELPERS), chunks.size() / (4 * BATCH));
        if (wanted > 0) {
            startHelpers(wanted);
            for (int i = 0; i < wanted; i++) {
                ROUNDS.add(round);
            }
        }
        round.work(false);
        round.close();
        if (CHECK) {
            round.check();
        }
        int found = 0;
        for (int i = 0; i < round.chunks.length; i++) {
            int places = round.places[i];
            while (places != 0) {
                final int category = Integer.numberOfTrailingZeros(places);
                places &= places - 1;
                found++;
                NaturalSpawner.vertex$spawn(level, round.chunks[i], round.categories[category], round.limits[category], round.random(new SingleThreadedRandomSource(0L), i, category), state);
            }
        }
        CHUNKS.add(round.chunks.length);
        FOUND.add(found);
        NANOS.add(System.nanoTime() - begun);
        return true;
    }

    private static synchronized void startHelpers(final int wanted) {
        while (helpers < wanted) {
            final Thread thread = TickRegionScheduler.vertex$helper(() -> {
                while (true) {
                    try {
                        final Round round = ROUNDS.take();
                        if (round.enter()) {
                            try {
                                TickRegionScheduler.vertex$lend(round.region, round.data);
                                round.work(true);
                            } finally {
                                TickRegionScheduler.vertex$lend(null, null);
                                round.leave();
                            }
                        }
                    } catch (final Throwable e) {
                        LOGGER.error("[VertexEngine] a spawn helper failed", e);
                    }
                }
            }, "Vertex spawn helper #" + helpers++);
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** One tick's search in one region. */
    public static final class Round {

        private final ServerLevel level;
        private final LevelChunk[] chunks;
        private final MobCategory[] categories;
        private final int[] limits;
        /** For each chunk, a bit for each category that found a place, or could not tell. */
        private final int[] places;
        private final long seed;
        private final RegionizedWorldData data;
        private final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<io.papermc.paper.threadedregions.TickRegions.TickRegionData, io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> region;
        /** x, y and z of every player who is not a spectator. */
        private final double[] players;

        private final AtomicInteger next = new AtomicInteger();
        private final AtomicInteger inside = new AtomicInteger();
        private volatile Thread waiting;

        private Round(final ServerLevel level, final List<LevelChunk> chunks, final List<MobCategory> categories, final RegionizedWorldData data) {
            this.level = level;
            this.chunks = chunks.toArray(new LevelChunk[0]);
            this.categories = categories.toArray(new MobCategory[0]);
            this.limits = new int[this.categories.length];
            for (int i = 0; i < this.limits.length; i++) {
                final SpawnCategory category = CraftSpawnCategory.toBukkit(this.categories[i]);
                this.limits[i] = CraftSpawnCategory.isValidForLimits(category) ? level.getWorld().getSpawnLimit(category) : this.categories[i].getMaxInstancesPerChunk();
            }
            this.places = new int[this.chunks.length];
            this.seed = level.getRandom().nextLong();
            this.data = data;
            this.region = TickRegionScheduler.getCurrentRegion();
            final List<ServerPlayer> all = data.getLocalPlayers();
            final double[] positions = new double[all.size() * 3];
            int n = 0;
            for (final ServerPlayer player : all) {
                if (!player.isSpectator()) {
                    positions[n++] = player.getX();
                    positions[n++] = player.getY();
                    positions[n++] = player.getZ();
                }
            }
            this.players = java.util.Arrays.copyOf(positions, n);
        }

        /** Squared distance to the nearest player, or -1 when there is none. */
        public double nearest(final double x, final double y, final double z) {
            double best = Double.MAX_VALUE;
            for (int i = 0; i < this.players.length; i += 3) {
                final double dx = this.players[i] - x;
                final double dy = this.players[i + 1] - y;
                final double dz = this.players[i + 2] - z;
                best = Math.min(best, dx * dx + dy * dy + dz * dz);
            }
            return this.players.length == 0 ? -1.0 : best;
        }

        private SingleThreadedRandomSource random(final SingleThreadedRandomSource random, final int chunk, final int category) {
            long mixed = this.seed ^ this.chunks[chunk].getPos().pack() * 0x9E3779B97F4A7C15L ^ (category + 1) * 0xC2B2AE3D27D4EB4FL;
            mixed = (mixed ^ mixed >>> 30) * 0xBF58476D1CE4E5B9L;
            mixed = (mixed ^ mixed >>> 27) * 0x94D049BB133111EBL;
            random.setSeed(mixed ^ mixed >>> 31);
            return random;
        }

        private void work(final boolean helper) {
            final SingleThreadedRandomSource random = new SingleThreadedRandomSource(0L);
            int done = 0;
            for (int from; (from = this.next.getAndAdd(BATCH)) < this.chunks.length; ) {
                final int to = Math.min(from + BATCH, this.chunks.length);
                for (int i = from; i < to; i++) {
                    this.places[i] = this.search(random, i);
                }
                done += to - from;
            }
            if (helper) {
                BY_HELPERS.add(done);
            }
        }

        private int search(final SingleThreadedRandomSource random, final int index) {
            final LevelChunk chunk = this.chunks[index];
            if (!this.level.getWorldBorder().isWithinBounds(chunk.getPos())) {
                return 0;
            }
            final int open = NaturalSpawner.vertex$open(this.level, chunk, this.categories, this.limits);
            int places = 0;
            for (int left = open; left != 0; left &= left - 1) {
                final int category = Integer.numberOfTrailingZeros(left);
                boolean place;
                try {
                    place = NaturalSpawner.vertex$search(this.level, chunk, this.categories[category], this.random(random, index, category), this);
                } catch (final RuntimeException e) {
                    place = true; // The region's thread sees for itself.
                }
                if (place) {
                    places |= 1 << category;
                }
            }
            return places;
        }

        private void check() {
            final SingleThreadedRandomSource random = new SingleThreadedRandomSource(0L);
            for (int i = 0; i < this.chunks.length; i++) {
                CHECKED.increment();
                final int again = this.search(random, i);
                if (again != this.places[i]) {
                    WRONG.increment();
                    LOGGER.error("[VertexEngine] spawn search differs in chunk {}: {} and {}", this.chunks[i].getPos(), this.places[i], again);
                }
            }
        }

        private boolean enter() {
            for (int now; ((now = this.inside.get()) & CLOSED) == 0; ) {
                if (this.inside.compareAndSet(now, now + 1)) {
                    return true;
                }
            }
            return false;
        }

        private void leave() {
            if (this.inside.decrementAndGet() == CLOSED) {
                LockSupport.unpark(this.waiting);
            }
        }

        /** Lets no more helpers in and returns once the others have left. */
        private void close() {
            this.waiting = Thread.currentThread();
            if (this.inside.getAndAdd(CLOSED) != 0) {
                for (int spins = 0; this.inside.get() != CLOSED; spins++) {
                    if (spins < 2000) {
                        Thread.onSpinWait();
                    } else {
                        LockSupport.parkNanos(this, 100_000L);
                    }
                }
            }
        }
    }
}
