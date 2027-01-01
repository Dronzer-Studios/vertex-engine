package net.minecraft.world.level.redstone;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.DustSearch;
import io.papermc.paper.configuration.WorldConfiguration.Misc.RedstoneImplementation;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.CopperBulbBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** Has a module work out redstone dust, for one region. {@link DustSearch} says how. */
public final class VertexDust implements DustSearch.World {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final MemorySegment MEMORY = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
    /** As the server runs the blocks' own updates one inside the other here, it must end somewhere. */
    private static final int DEEPEST = 32;
    private static final int TELLS = 1, SHAPES = 2;
    /** What {@link Level#setBlock} passes on when dust changes. */
    private static final int SHAPE_LIMIT = Block.UPDATE_LIMIT - 1;
    private static final Map<Class<?>, Integer> REACTS = new ConcurrentHashMap<>();
    private static final Direction[] SHAPE_ORDER = {
        Direction.WEST, Direction.EAST, Direction.NORTH, Direction.SOUTH, Direction.DOWN, Direction.UP
    };
    private static final LongAdder STARTED = new LongAdder(), WRITTEN = new LongAdder(), TOLD = new LongAdder(), LEFT = new LongAdder();

    private static volatile @Nullable DustSearch search;

    private final ServerLevel level;
    private final RegionizedWorldData data;
    private DustSearch.@Nullable Worker worker;
    private long answer;
    private volatile boolean forget;
    private boolean writing;
    private int depth;
    /** Chunks with something the module may know about. */
    private final LongOpenHashSet chunks = new LongOpenHashSet();
    private final Arena arena = Arena.ofAuto();
    /** At most 8 links and 64 updates. */
    private final MemorySegment place = this.arena.allocate((3 + 8 + 2 * 64) * 8L, 8);
    private MemorySegment changed = this.arena.allocate(64 * 16, 8);
    private int changes;

    public VertexDust(final ServerLevel level, final RegionizedWorldData data) {
        this.level = level;
        this.data = data;
    }

    public static synchronized void register(final DustSearch registered) {
        if (search != null) {
            throw new IllegalStateException("another module already works out redstone dust");
        }
        search = Objects.requireNonNull(registered);
        // Sets up tables for seconds. Block events did that soon after the start, and now may not happen for long.
        Blocks.STONE.defaultBlockState().asBlockData();
    }

    public static boolean active() {
        return search != null;
    }

    /** Updates of dust taken over, dust written, blocks told, and updates left to the server. */
    public static long[] totals() {
        return new long[] {STARTED.sum(), WRITTEN.sum(), TOLD.sum(), LEFT.sum()};
    }

    /** The region has other land from now on. */
    public void forget() {
        this.forget = true;
    }

    /** A block changed. Called for every one. */
    public void changed(final BlockPos pos, final BlockState before, final BlockState after) {
        if (this.writing || this.chunks.isEmpty() || !this.chunks.contains(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4))) {
            return;
        }
        if (this.changes * 16L == this.changed.byteSize()) {
            final MemorySegment more = this.arena.allocate(this.changed.byteSize() * 2, 8);
            more.copyFrom(this.changed);
            this.changed = more;
        }
        this.changed.set(LONG, this.changes * 16L, pos.asLong());
        this.changed.set(LONG, this.changes * 16L + 8, onlySignal(before, after) ? 1 : 0);
        this.changes++;
    }

    private static boolean onlySignal(final BlockState before, final BlockState after) {
        final Block block = after.getBlock();
        if (before.getBlock() != block || !(block instanceof ComparatorBlock || block instanceof RepeaterBlock || block instanceof RedstoneTorchBlock
                || block instanceof RedstoneLampBlock || block instanceof LeverBlock || block instanceof ButtonBlock || block instanceof ObserverBlock
                || block instanceof CopperBulbBlock)) {
            return false;
        }
        return same(before, after, BlockStateProperties.POWERED) || same(before, after, BlockStateProperties.LIT);
    }

    private static boolean same(final BlockState before, final BlockState after, final BooleanProperty but) {
        return after.hasProperty(but) && before.setValue(but, after.getValue(but)) == after;
    }

    /** An update came for dust. Does all that follows from it, or nothing and returns false. */
    public boolean update(final BlockPos pos, final BlockState state) {
        if (search == null) {
            return false;
        }
        if (!this.canUpdate(pos, state)) {
            LEFT.increment();
            return false;
        }
        final CollectingNeighborUpdater updater = this.data.neighborUpdater;
        final int waiting = updater.vertex$depth();
        if (this.worker == null) {
            this.worker = search.worker(this);
            this.answer = this.worker.answer();
        } else if (this.forget && this.depth == 0) {
            this.worker.forget();
            this.chunks.clear();
            this.changes = 0;
        }
        if (this.depth == 0) {
            this.forget = false;
        }
        final DustSearch.Worker worker = this.worker;
        final int before = worker.depth();
        this.depth++;
        try {
            int step = worker.start(pos.asLong(), this.data.getRedstoneGameTime(), this.changed.address(), this.taken());
            if (step == DustSearch.NOT_OURS) {
                LEFT.increment();
                return false;
            }
            STARTED.increment();
            while (true) {
                this.write();
                if (step == DustSearch.DONE) {
                    return true;
                }
                this.tell(step);
                updater.vertex$finish(waiting);
                step = worker.goOn(before, this.changed.address(), this.taken());
            }
        } catch (final Throwable t) {
            worker.cut(before);
            this.forget = true;
            throw t;
        } finally {
            this.depth--;
        }
    }

    private boolean canUpdate(final BlockPos pos, final BlockState state) {
        return this.depth < DEEPEST
            && !this.data.captureBlockStates && !this.data.captureTreeGeneration
            && this.data.shouldSignal
            && this.data.neighborUpdater.vertex$within()
            && org.bukkit.event.block.BlockRedstoneEvent.getHandlerList().getRegisteredListeners().length == 0
            && org.bukkit.event.block.BlockPhysicsEvent.getHandlerList().getRegisteredListeners().length == 0
            && this.level.paperConfig().misc.redstoneImplementation == RedstoneImplementation.VANILLA
            && !this.level.isDebug()
            && this.level.getBlockState(pos) == state;
    }

    private int taken() {
        final int count = this.changes;
        this.changes = 0;
        return count;
    }

    private void write() {
        final int count = (int) MEMORY.get(LONG, this.answer + 32);
        if (count == 0) {
            return;
        }
        final long from = MEMORY.get(LONG, this.answer + 24);
        this.writing = true;
        try {
            final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int i = 0; i < count; i++) {
                pos.set(MEMORY.get(LONG, from + i * 16L));
                final int power = (int) MEMORY.get(LONG, from + i * 16L + 8);
                final net.minecraft.world.level.chunk.LevelChunk chunk = this.level.getChunkAt(pos);
                final BlockState before = chunk.getBlockState(pos);
                if (!before.is(Blocks.REDSTONE_WIRE)) {
                    this.writing = false;
                    throw new IllegalStateException("no dust at " + pos + " but " + before);
                }
                final BlockState after = before.setValue(RedStoneWireBlock.POWER, power);
                if (before == after) {
                    continue;
                }
                chunk.setBlockState(pos, after, Block.UPDATE_CLIENTS);
                this.level.chunkPacketBlockController.onBlockChange(this.level, pos, after, before, Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT);
                this.level.getChunkSource().blockChanged(pos);
            }
            WRITTEN.add(count);
        } finally {
            this.writing = false;
        }
    }

    private void tell(final int step) {
        TOLD.increment();
        final BlockPos at = BlockPos.of(MEMORY.get(LONG, this.answer));
        final BlockPos from = BlockPos.of(MEMORY.get(LONG, this.answer + 8));
        if (step == DustSearch.TELL) {
            NeighborUpdater.executeUpdate(this.level, this.level.getBlockState(at), at, Blocks.REDSTONE_WIRE, null, false);
            return;
        }
        final Direction direction = Direction.from3DDataValue(MEMORY.get(INT, this.answer + 16));
        final BlockPos neighbor = at.relative(direction);
        BlockState state = this.level.getBlockState(neighbor);
        if (neighbor.equals(from) && state.is(Blocks.REDSTONE_WIRE)) {
            state = state.setValue(RedStoneWireBlock.POWER, MEMORY.get(INT, this.answer + 20));
        }
        NeighborUpdater.executeShapeUpdate(this.level, direction, at, neighbor, state, Block.UPDATE_CLIENTS, SHAPE_LIMIT);
    }

    // What the module asks.

    @Override
    public boolean ticks(final int x, final int z) {
        // The server leaves out updates for blocks with land of others less than 25 blocks away.
        if (!TickThread.isTickThreadFor(this.level, x, z, 3)) {
            return false;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (this.level.getChunkIfLoaded(x + dx, z + dz) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    public int signal(final long pos) {
        return ((RedStoneWireBlock) Blocks.REDSTONE_WIRE).getBlockSignal(this.level, BlockPos.of(pos));
    }

    @Override
    public long place(final long packed) {
        final BlockPos pos = BlockPos.of(packed);
        final int x = pos.getX(), z = pos.getZ();
        for (int dx = -2; dx <= 2; dx += 4) {
            for (int dz = -2; dz <= 2; dz += 4) {
                this.chunks.add(ChunkPos.pack(x + dx >> 4, z + dz >> 4));
            }
        }
        final BlockState state = this.block(pos);
        int links = 0;
        long flags = 0;
        if (state.is(Blocks.REDSTONE_WIRE)) {
            flags = DustSearch.WIRE | (long) state.getValue(RedStoneWireBlock.POWER) << 8;
            if (!this.near(pos) || !this.settled(state, pos)) {
                flags |= DustSearch.ODD;
            } else {
                flags |= (long) this.signal(packed) << 16 | (this.unsteady(pos) ? DustSearch.UNSTEADY : 0);
            }
            links = this.links(pos);
        }
        final int targets = this.targets(pos, state, 3 + links);
        this.place.setAtIndex(LONG, 0, flags);
        this.place.setAtIndex(LONG, 1, links);
        this.place.setAtIndex(LONG, 2, targets);
        return this.place.address();
    }

    private boolean near(final BlockPos pos) {
        return this.ticks(pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** Air where nothing is loaded: updates do not get there either. */
    private BlockState block(final BlockPos pos) {
        final BlockState state = TickThread.isTickThreadFor(this.level, pos) ? this.level.getBlockStateIfLoaded(pos) : null;
        return state == null ? Blocks.AIR.defaultBlockState() : state;
    }

    /** Whether an update of the shape leaves dust as it is. */
    private boolean settled(final BlockState state, final BlockPos pos) {
        for (final Direction direction : SHAPE_ORDER) {
            final BlockPos neighbor = pos.relative(direction);
            if (state.updateShape(this.level, this.level, pos, direction, neighbor, this.level.getBlockState(neighbor), this.level.getRandom()) != state) {
                return false;
            }
        }
        return true;
    }

    private boolean unsteady(final BlockPos pos) {
        for (final Direction direction : SHAPE_ORDER) {
            final BlockPos neighbor = pos.relative(direction);
            if (unsteady(this.block(neighbor))) {
                return true;
            }
            for (final Direction second : SHAPE_ORDER) {
                if (unsteady(this.block(neighbor.relative(second)))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean unsteady(final BlockState state) {
        return state.hasBlockEntity() && state.isSignalSource();
    }

    /** As {@link RedstoneWireEvaluator#getIncomingWireSignal}. */
    private int links(final BlockPos pos) {
        int links = 0;
        final BlockPos above = pos.above();
        final boolean covered = this.block(above).isRedstoneConductor(this.level, above);
        for (final Direction direction : Direction.Plane.HORIZONTAL) {
            final BlockPos beside = pos.relative(direction);
            final BlockState state = this.block(beside);
            if (state.is(Blocks.REDSTONE_WIRE)) {
                this.place.setAtIndex(LONG, 3 + links++, beside.asLong());
            }
            final boolean conducts = state.isRedstoneConductor(this.level, beside);
            if (conducts && covered) {
                continue;
            }
            final BlockPos diagonal = conducts ? beside.above() : beside.below();
            if (this.block(diagonal).is(Blocks.REDSTONE_WIRE)) {
                this.place.setAtIndex(LONG, 3 + links++, diagonal.asLong());
            }
        }
        return links;
    }

    /** All updates the server sends when the power here changes, without those that do nothing. */
    private int targets(final BlockPos pos, final BlockState state, final int start) {
        int at = start, order = 0;
        if (state.is(Blocks.REDSTONE_WIRE)) {
            at = this.diagonals(pos, state, at, 0);
            order = 8;
            for (final Direction direction : SHAPE_ORDER) {
                final BlockPos neighbor = pos.relative(direction);
                final BlockState there = this.block(neighbor);
                if (there.is(Blocks.REDSTONE_WIRE)) {
                    at = this.target(at, neighbor, order, DustSearch.SHAPE_WIRE, direction.getOpposite());
                } else if ((reacts(there) & SHAPES) != 0 && !this.keepsShape(there, neighbor, direction.getOpposite(), pos, state)) {
                    at = this.target(at, neighbor, order, DustSearch.SHAPE_BLOCK, direction.getOpposite());
                }
                order++;
            }
            at = this.diagonals(pos, state, at, order);
        }
        order = 22;
        // The server goes through such a set, so its order is the one to have.
        final Set<BlockPos> centers = new HashSet<>();
        centers.add(pos);
        for (final Direction direction : Direction.values()) {
            centers.add(pos.relative(direction));
        }
        for (final BlockPos center : centers) {
            for (final Direction direction : NeighborUpdater.UPDATE_ORDER) {
                final BlockPos neighbor = center.relative(direction);
                final BlockState there = this.block(neighbor);
                if (there.is(Blocks.REDSTONE_WIRE)) {
                    at = this.target(at, neighbor, order, DustSearch.TELL_WIRE, direction);
                } else if ((reacts(there) & TELLS) != 0) {
                    at = this.target(at, neighbor, order, DustSearch.TELL_BLOCK, direction);
                }
                order++;
            }
        }
        return (at - start) / 2;
    }

    /** As {@code updateIndirectNeighbourShapes} of dust. */
    private int diagonals(final BlockPos pos, final BlockState state, int at, int order) {
        for (final Direction direction : Direction.Plane.HORIZONTAL) {
            final BlockPos beside = pos.relative(direction);
            if (state.getValue(RedStoneWireBlock.PROPERTY_BY_DIRECTION.get(direction)) != RedstoneSide.NONE
                    && !this.block(beside).is(Blocks.REDSTONE_WIRE)) {
                if (this.block(beside.below()).is(Blocks.REDSTONE_WIRE)) {
                    at = this.target(at, beside.below(), order, DustSearch.SHAPE_WIRE, direction.getOpposite());
                }
                if (this.block(beside.above()).is(Blocks.REDSTONE_WIRE)) {
                    at = this.target(at, beside.above(), order + 1, DustSearch.SHAPE_WIRE, direction.getOpposite());
                }
            }
            order += 2;
        }
        return at;
    }

    private int target(final int at, final BlockPos pos, final int order, final int kind, final Direction direction) {
        this.place.setAtIndex(LONG, at, pos.asLong());
        this.place.setAtIndex(LONG, at + 1, order | kind << 8 | direction.get3DDataValue() << 16);
        return at + 2;
    }

    /** For blocks that only look whether they can stay, or at their own kind. */
    private boolean keepsShape(final BlockState there, final BlockPos pos, final Direction direction, final BlockPos dust, final BlockState state) {
        final Block block = there.getBlock();
        return (block instanceof RepeaterBlock || block instanceof ComparatorBlock || block instanceof RedstoneTorchBlock
                || block instanceof LeverBlock || block instanceof ButtonBlock)
            && there.updateShape(this.level, this.level, pos, direction, dust, state, this.level.getRandom()) == there;
    }

    /** Whether the block does something of its own when told, by whether its class has a method for it. */
    private static int reacts(final BlockState state) {
        final Class<?> type = state.getBlock().getClass();
        final Integer known = REACTS.get(type);
        return known != null ? known : REACTS.computeIfAbsent(type, t -> (overrides(t, "neighborChanged") ? TELLS : 0) | (overrides(t, "updateShape") ? SHAPES : 0));
    }

    private static boolean overrides(final Class<?> type, final String name) {
        for (Class<?> t = type; t != null && t != BlockBehaviour.class; t = t.getSuperclass()) {
            for (final Method method : t.getDeclaredMethods()) {
                if (method.getName().equals(name)) {
                    return true;
                }
            }
        }
        return false;
    }
}
