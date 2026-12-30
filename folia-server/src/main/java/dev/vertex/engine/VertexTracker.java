package dev.vertex.engine;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.patches.entity_tracker.EntityTrackerEntity;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;

/**
 * Works out on several threads what players have to be told about the entities they see.
 *
 * <p>Each thread writes the packets of its entities down once, with a bit for each player who gets
 * them. Afterwards every connection is handed all of these lists at once. Entities somebody starts or
 * stops seeing, and all but mobs, items and experience, are left to the region's thread, which is the
 * only one to call events.
 *
 * <p>Used only where a module lends threads. {@code -Dvertex.tracker=stock} turns it off.
 */
public final class VertexTracker {

    private static final boolean STOCK = "stock".equals(System.getProperty("vertex.tracker"));
    private static final int BATCH = 16;

    static final LongAdder ENTITIES = new LongAdder();
    static final LongAdder BY_HELPERS = new LongAdder();
    static final LongAdder LEFT = new LongAdder();
    static final LongAdder PACKETS = new LongAdder();
    static final LongAdder NANOS = new LongAdder();

    private final NearbyPlayers nearby;
    private final Entity[] entities;
    private final int size;
    private final int words;
    private final AtomicInteger next = new AtomicInteger();
    private final List<Log> logs = new ArrayList<>();
    private final IntArrayList left = new IntArrayList();

    private VertexTracker(final NearbyPlayers nearby, final Entity[] entities, final int size, final int players) {
        this.nearby = nearby;
        this.entities = entities;
        this.size = size;
        this.words = (players + 63) / 64;
    }

    /** Does the tracker's work for the first {@code size} entities, or returns {@code false} when the server's own code has to. */
    public static boolean tick(final NearbyPlayers nearby, final RegionizedWorldData data, final Entity[] entities, final int size) {
        final List<ServerPlayer> players = data.getLocalPlayers();
        if (STOCK || data.vertexHelpers <= 0 || size < 4 * BATCH || players.isEmpty()) {
            return false;
        }
        final long begun = System.nanoTime();
        final VertexTracker round = new VertexTracker(nearby, entities, size, players.size());
        final ServerGamePacketListenerImpl[] connections = new ServerGamePacketListenerImpl[players.size()];
        for (int i = 0; i < connections.length; i++) {
            connections[i] = players.get(i).connection;
            connections[i].vertex$slot = i;
            connections[i].vertex$round = round;
        }
        VertexShare.run(data, Math.min(data.vertexHelpers, size / (4 * BATCH)), round::work);
        final Log[] logs = round.logs.toArray(new Log[0]);
        for (int i = 0; i < connections.length; i++) {
            connections[i].vertex$round = null;
            if (logs.length != 0) {
                connections[i].connection.vertex$send(logs, i);
            }
        }
        round.left.sort(null);
        for (int i = 0; i < round.left.size(); i++) {
            ChunkMap.vertex$track(nearby, entities[round.left.getInt(i)]);
        }
        ENTITIES.add(size);
        LEFT.add(round.left.size());
        NANOS.add(System.nanoTime() - begun);
        return true;
    }

    private void work(final boolean helper) {
        final Log log = new Log(this, this.words);
        final IntArrayList left = new IntArrayList();
        int done = 0;
        for (int from; (from = this.next.getAndAdd(BATCH)) < this.size; ) {
            final int to = Math.min(from + BATCH, this.size);
            for (int i = from; i < to; i++) {
                final Entity entity = this.entities[i];
                final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity)entity).moonrise$getTrackedEntity();
                if (tracker == null) {
                    continue;
                }
                if (!(entity instanceof Mob || entity instanceof ItemEntity || entity instanceof ExperienceOrb)
                    || !tracker.vertex$settled(this.nearby.getChunk(entity.chunkPosition())) || !log.of(tracker.seenBy)) {
                    left.add(i);
                    continue;
                }
                tracker.vertex$send(log);
            }
            done += to - from;
        }
        synchronized (this) {
            if (log.size != 0) {
                this.logs.add(log);
            }
            this.left.addAll(left);
        }
        PACKETS.add(log.size);
        if (helper) {
            BY_HELPERS.add(done);
        }
    }

    /** What one thread has to tell, and whom. Not changed any more once connections have it. */
    public static final class Log {

        private final VertexTracker round;
        private final int words;
        private Packet<?>[] packets = new Packet<?>[256];
        private long[] players;
        private int size;
        /** Who sees the entity at hand. */
        private final long[] seenBy;
        private int count;

        private Log(final VertexTracker round, final int words) {
            this.round = round;
            this.words = words;
            this.players = new long[this.packets.length * words];
            this.seenBy = new long[words];
        }

        /** Returns false if someone among them is not in the region's list. */
        private boolean of(final Set<ServerPlayerConnection> seenBy) {
            Arrays.fill(this.seenBy, 0L);
            this.count = 0;
            for (final ServerPlayerConnection connection : seenBy) {
                if (!(connection instanceof ServerGamePacketListenerImpl game) || game.vertex$round != this.round) {
                    return false;
                }
                this.seenBy[game.vertex$slot >> 6] |= 1L << game.vertex$slot;
                this.count++;
            }
            return true;
        }

        public void add(final Packet<?> packet) {
            if (this.count == 0) {
                return;
            }
            final int at = this.room();
            System.arraycopy(this.seenBy, 0, this.players, at * this.words, this.words);
            this.put(packet, this.count);
        }

        public void add(final Packet<?> packet, final Set<ServerPlayerConnection> seenBy, final Predicate<ServerPlayer> filter) {
            final int at = this.room();
            int count = 0;
            for (final ServerPlayerConnection connection : seenBy) {
                if (filter.test(connection.getPlayer())) {
                    final int slot = ((ServerGamePacketListenerImpl)connection).vertex$slot;
                    this.players[at * this.words + (slot >> 6)] |= 1L << slot;
                    count++;
                }
            }
            if (count != 0) {
                this.put(packet, count);
            }
        }

        private int room() {
            if (this.size == this.packets.length) {
                this.packets = Arrays.copyOf(this.packets, this.size * 2);
                this.players = Arrays.copyOf(this.players, this.players.length * 2);
            }
            return this.size;
        }

        private void put(final Packet<?> packet, final int count) {
            if (count > 1 && packet instanceof SharedPacket shared) {
                shared.vertex$shared = true;
            }
            this.packets[this.size++] = packet;
        }

        public int size() {
            return this.size;
        }

        /** The packet at this place, or null if it is not for this player. */
        public @org.jspecify.annotations.Nullable Packet<?> get(final int at, final int slot) {
            return (this.players[at * this.words + (slot >> 6)] & 1L << slot) == 0L ? null : this.packets[at];
        }
    }
}
