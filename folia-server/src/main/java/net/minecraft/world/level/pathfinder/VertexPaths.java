package net.minecraft.world.level.pathfinder;

import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.PathSearch;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Lets a module find the paths of walking mobs.
 *
 * <p>Sections a search touches get their blocks written down a second time, one byte each, which
 * later block changes keep up to date.
 *
 * <p>{@code -Dvertex.paths=false} turns this off. {@code -Dvertex.paths.check=true} has both
 * find every path, keeps the server's and reports where they differ. {@code -Dvertex.paths.time=true}
 * logs how long searches take.
 */
public final class VertexPaths {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean ENABLED = !"false".equals(System.getProperty("vertex.paths"));
    private static final boolean CHECK = Boolean.getBoolean("vertex.paths.check");
    private static final boolean TIME = Boolean.getBoolean("vertex.paths.time");
    private static final int REPORT_EVERY = Integer.getInteger("vertex.paths.report", 20_000);
    private static final int SECTION = 4096;
    private static final PathType[] TYPES = PathType.values();
    private static final float[] DEFAULT_MALUS = new float[TYPES.length];
    private static final int MAX_FAILURES = 10;

    static {
        for (final PathType type : TYPES) {
            DEFAULT_MALUS[type.ordinal()] = type.getMalus();
        }
    }

    private static volatile @Nullable PathSearch search;
    private static volatile @Nullable Table table;
    private static final ThreadLocal<@Nullable Finder> FINDERS = new ThreadLocal<>();
    private static final AtomicInteger FAILURES = new AtomicInteger();

    private static final LongAdder SEARCHED = new LongAdder();
    private static final LongAdder NANOS = new LongAdder();
    private static final LongAdder LEFT = new LongAdder();
    private static final LongAdder WRONG = new LongAdder();
    private static final LongAdder VANILLA_NANOS = new LongAdder();

    private VertexPaths() {
    }

    public static synchronized void register(final PathSearch module) {
        if (search != null) {
            throw new IllegalStateException("path search is already registered by another module");
        }
        if (ENABLED) {
            search = module;
        }
    }

    /** Paths the module found, how long that took in all, and how many it left to the server. */
    public static long[] counts() {
        return new long[] {SEARCHED.sum(), NANOS.sum(), LEFT.sum()};
    }

    static boolean active() {
        return search != null;
    }

    /** What a block is to a mob can depend on tags. */
    public static void tagsChanged() {
        if (search != null) {
            table = null;
        }
    }

    static @Nullable Path find(final WalkNodeEvaluator evaluator, final PathNavigationRegion level, final Mob mob,
                               final Set<BlockPos> targets, final float maxLength, final int reach, final int maxVisited, final Supplier<@Nullable Path> vanilla) {
        final long begun = System.nanoTime();
        boolean found = false;
        Path path = null;
        try {
            Finder own = FINDERS.get();
            if (own == null) {
                own = new Finder(search.worker());
                FINDERS.set(own);
            }
            found = own.find(evaluator, level, mob, targets, maxLength, reach, maxVisited);
            path = own.path;
            own.path = null;
        } catch (final Throwable e) {
            LOGGER.error("[VertexEngine] a module failed to find a path for {}; the server does it", mob, e);
            FINDERS.remove();
            if (FAILURES.incrementAndGet() >= MAX_FAILURES) {
                LOGGER.error("[VertexEngine] too many of these; the server finds all paths from now on");
                search = null;
            }
        }
        final long done = System.nanoTime();
        if (!found) {
            LEFT.increment();
            return vanilla.get();
        }
        NANOS.add(done - begun);
        SEARCHED.increment();
        if (CHECK) {
            final Path expected = vanilla.get();
            VANILLA_NANOS.add(System.nanoTime() - done);
            final String difference = difference(expected, path);
            if (difference != null) {
                WRONG.increment();
                if (WRONG.sum() <= 20) {
                    LOGGER.warn("[VertexEngine] {} at {} to {}: {}", mob.getType(), mob.position(), targets, difference);
                }
            }
            path = expected;
        }
        final long count = SEARCHED.sum();
        if ((TIME || CHECK) && count % REPORT_EVERY == 0) {
            LOGGER.info("[VertexEngine] {} paths, {} us each{}; {} left to the server", count, NANOS.sum() / count / 1000.0,
                CHECK ? " against " + VANILLA_NANOS.sum() / count / 1000.0 + " us for the server, " + WRONG.sum() + " different" : "", LEFT.sum());
        }
        return path;
    }

    private static @Nullable String difference(final @Nullable Path expected, final @Nullable Path got) {
        if (expected == null || got == null) {
            return expected == got ? null : "expected " + expected + ", got " + got;
        }
        if (!expected.getTarget().equals(got.getTarget()) || expected.canReach() != got.canReach()) {
            return "expected " + expected.getTarget() + " " + expected.canReach() + ", got " + got.getTarget() + " " + got.canReach();
        }
        if (expected.getNodeCount() != got.getNodeCount()) {
            return "expected " + expected.nodes + ", got " + got.nodes;
        }
        for (int i = 0; i < expected.getNodeCount(); i++) {
            final Node a = expected.getNode(i);
            final Node b = got.getNode(i);
            if (a.x != b.x || a.y != b.y || a.z != b.z || a.type != b.type || a.costMalus != b.costMalus || a.g != b.g || a.h != b.h || a.f != b.f
                || a.walkedDistance != b.walkedDistance || a.closed != b.closed) {
                return "node " + i + ": expected " + a + " " + a.type + " g=" + a.g + " f=" + a.f + ", got " + b + " " + b.type + " g=" + b.g + " f=" + b.f;
            }
        }
        return null;
    }

    /** What the bytes stand for. A new one replaces it when tags change. */
    private static final class Table {

        final byte[] ofState = new byte[Block.BLOCK_STATE_REGISTRY.size()];
        final byte[] kinds;
        final byte[] flags;
        final double[] tops;

        Table() {
            record Entry(int kind, int flags, double top) {
            }
            final Map<Entry, Integer> known = new HashMap<>();
            final List<Entry> entries = new ArrayList<>();
            // What air is comes first: untouched memory is air.
            entries.add(new Entry(PathType.OPEN.ordinal(), 0, 0.0));
            known.put(entries.getFirst(), 0);
            for (final BlockState state : Block.BLOCK_STATE_REGISTRY) {
                final PathType type = WalkNodeEvaluator.getPathTypeFromState(new Everywhere(state), BlockPos.ZERO);
                final int nearby = switch (type) {
                    case DAMAGING, DAMAGE_CAUTIOUS, FIRE, LAVA, WATER -> PathSearch.NEARBY;
                    default -> 0;
                };
                final Entry entry = new Entry(type.ordinal(), flags(state) | nearby, top(state));
                final Integer id = known.computeIfAbsent(entry, e -> {
                    entries.add(e);
                    return entries.size() - 1;
                });
                if (id > 255) {
                    throw new IllegalStateException("too many kinds of blocks");
                }
                this.ofState[Block.BLOCK_STATE_REGISTRY.getId(state)] = id.byteValue();
            }
            this.kinds = new byte[entries.size()];
            this.flags = new byte[entries.size()];
            this.tops = new double[entries.size()];
            for (int i = 0; i < entries.size(); i++) {
                this.kinds[i] = (byte)entries.get(i).kind;
                this.flags[i] = (byte)entries.get(i).flags;
                this.tops[i] = entries.get(i).top;
            }
        }

        private static boolean moving(final BlockState state) {
            return state.is(net.minecraft.world.level.block.Blocks.MOVING_PISTON) || state.getBlock().hasDynamicShape();
        }

        private static double top(final BlockState state) {
            if (moving(state)) {
                return 0.0;
            }
            final VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
        }

        private static int flags(final BlockState state) {
            int flags = state.getFluidState().is(FluidTags.WATER) ? PathSearch.WATER : 0;
            if (state.is(net.minecraft.world.level.block.Blocks.MOVING_PISTON) || state.hasLargeCollisionShape()) {
                flags |= PathSearch.LARGE;
            }
            if (moving(state)) {
                return flags | PathSearch.MOVING | PathSearch.PARTIAL;
            }
            final Block block = state.getBlock();
            if (block instanceof LiquidBlock) {
                return flags; // Only for mobs that stand on it, and those are not asked for.
            }
            if (block instanceof ScaffoldingBlock || block instanceof PowderSnowBlock) {
                return flags | PathSearch.PARTIAL;
            }
            final VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            return shape.isEmpty() ? flags : flags | (shape == Shapes.block() ? PathSearch.FULL : PathSearch.PARTIAL);
        }

        int nearby(final byte id) {
            return this.flags[id & 0xFF] / PathSearch.NEARBY;
        }

        byte of(final BlockState state) {
            return this.ofState[Block.BLOCK_STATE_REGISTRY.getId(state)];
        }
    }

    /** One block in every place. */
    private record Everywhere(BlockState state) implements BlockGetter {

        @Override
        public @Nullable BlockEntity getBlockEntity(final BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(final BlockPos pos) {
            return this.state;
        }

        @Override
        public BlockState getBlockStateIfLoaded(final BlockPos pos) {
            return this.state;
        }

        @Override
        public FluidState getFluidIfLoaded(final BlockPos pos) {
            return this.state.getFluidState();
        }

        @Override
        public FluidState getFluidState(final BlockPos pos) {
            return this.state.getFluidState();
        }

        @Override
        public int getHeight() {
            return 16;
        }

        @Override
        public int getMinY() {
            return 0;
        }
    }

    /** A section's blocks for searches. Only its region's thread touches it, as with the section itself. */
    public static final class Blocks {

        private final Table table;
        private final MemorySegment bytes = Arena.ofAuto().allocate(SECTION + 4, 4);
        private int nearby;

        private Blocks(final Table table, final LevelChunkSection section) {
            this.table = table;
            final byte[] ids = new byte[SECTION];
            int index = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final byte id = table.of(section.getBlockState(x, y, z));
                        ids[index++] = id;
                        this.nearby += table.nearby(id);
                    }
                }
            }
            MemorySegment.copy(ids, 0, this.bytes, ValueLayout.JAVA_BYTE, 0L, SECTION);
            this.bytes.set(ValueLayout.JAVA_INT, SECTION, this.nearby);
        }

        public void set(final int x, final int y, final int z, final BlockState state) {
            final int index = y << 8 | z << 4 | x;
            final byte id = this.table.of(state);
            this.nearby += this.table.nearby(id) - this.table.nearby(this.bytes.get(ValueLayout.JAVA_BYTE, index));
            this.bytes.set(ValueLayout.JAVA_BYTE, index, id);
            this.bytes.set(ValueLayout.JAVA_INT, SECTION, this.nearby);
        }
    }

    /** What a thread searches with. */
    private static final class Finder implements PathSearch.World {

        private static final MemorySegment AIR = Arena.global().allocate(SECTION + 4, 4);

        private final PathSearch.Worker worker;
        private final PathSearch.Query query = new PathSearch.Query();
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private @Nullable Table table;
        private @Nullable PathNavigationRegion level;
        private @Nullable Mob mob;
        private @Nullable Throwable thrown;
        private @Nullable Path path;

        Finder(final PathSearch.Worker worker) {
            this.worker = worker;
            this.query.malus = new float[TYPES.length];
            this.query.defaultMalus = DEFAULT_MALUS;
            this.query.targets = new int[3 * 8];
        }

        boolean find(final WalkNodeEvaluator evaluator, final PathNavigationRegion level, final Mob mob, final Set<BlockPos> targets,
                     final float maxLength, final int reach, final int maxVisited) {
            if (mob.level().getWorldBorder().getDistanceToBorder(mob) < maxLength + 32.0
                || mob.canStandOnFluid(Fluids.WATER.defaultFluidState()) || mob.canStandOnFluid(Fluids.LAVA.defaultFluidState())) {
                return false;
            }
            Table table = VertexPaths.table;
            if (table == null) {
                synchronized (VertexPaths.class) {
                    table = VertexPaths.table;
                    if (table == null) {
                        VertexPaths.table = table = new Table();
                        LOGGER.info("[VertexEngine] {} kinds of blocks for path search", table.kinds.length);
                    }
                }
            }
            if (table != this.table) {
                this.worker.blocks(table.kinds, table.flags, table.tops);
                this.table = table;
            }
            final PathSearch.Query q = this.query;
            evaluator.prepare(level, mob);
            try {
                final Node start = evaluator.getStart();
                q.startX = start.x;
                q.startY = start.y;
                q.startZ = start.z;
                q.startKind = start.type.ordinal();
                q.startMalus = start.costMalus;
                for (int i = 0; i < TYPES.length; i++) {
                    q.malus[i] = mob.getPathfindingMalus(TYPES[i]);
                }
                final ChunkAccess[][] chunks = level.vertex$chunks();
                q.chunkX = level.vertex$chunkX();
                q.chunkZ = level.vertex$chunkZ();
                q.chunksX = chunks.length;
                q.chunksZ = chunks[0].length;
                q.minY = mob.level().getMinY();
                q.sections = mob.level().getSectionsCount();
                q.x = mob.getX();
                q.y = mob.getY();
                q.z = mob.getZ();
                final AABB box = mob.getBoundingBox();
                q.minBoxX = box.minX;
                q.minBoxY = box.minY;
                q.minBoxZ = box.minZ;
                q.maxBoxX = box.maxX;
                q.maxBoxY = box.maxY;
                q.maxBoxZ = box.maxZ;
                q.blockX = mob.blockPosition().getX();
                q.blockY = mob.blockPosition().getY();
                q.blockZ = mob.blockPosition().getZ();
                q.sizeX = evaluator.entityWidth;
                q.sizeY = evaluator.entityHeight;
                q.sizeZ = evaluator.entityDepth;
                q.width = mob.getBbWidth();
                q.height = mob.getBbHeight();
                q.upStep = mob.maxUpStep();
                q.maxFall = mob.getMaxFallDistance();
                q.passesDoors = evaluator.canPassDoors();
                q.opensDoors = evaluator.canOpenDoors();
                q.floats = evaluator.canFloat();
                q.walksOverFences = evaluator.canWalkOverFences();
                if (q.targets.length < 3 * targets.size()) {
                    q.targets = new int[3 * targets.size()];
                }
                int count = 0;
                for (final BlockPos target : targets) {
                    q.targets[3 * count] = target.getX();
                    q.targets[3 * count + 1] = target.getY();
                    q.targets[3 * count++ + 2] = target.getZ();
                }
                q.targetCount = count;
                q.maxLength = maxLength;
                q.reach = reach;
                q.maxVisited = maxVisited;
                q.nodes = 0;
                this.level = level;
                this.mob = mob;
                this.thrown = null;
                final boolean told = this.worker.search(q, this);
                Reference.reachabilityFence(level);
                if (this.thrown != null) {
                    throw new IllegalStateException("could not look at the world", this.thrown);
                }
                if (!told) {
                    return false;
                }
                this.path = q.nodes == 0 ? null : read(q);
                return true;
            } finally {
                this.level = null;
                this.mob = null;
                evaluator.done();
            }
        }

        private static Path read(final PathSearch.Query q) {
            final List<Node> nodes = new ArrayList<>(q.nodes);
            Node before = null;
            for (int i = 0; i < q.nodes; i++) {
                final int at = 5 * i;
                final Node node = new Node(q.nodeInts[at], q.nodeInts[at + 1], q.nodeInts[at + 2]);
                node.type = TYPES[q.nodeInts[at + 3]];
                node.closed = q.nodeInts[at + 4] != 0;
                node.g = q.nodeFloats[at];
                node.h = q.nodeFloats[at + 1];
                node.f = q.nodeFloats[at + 2];
                node.walkedDistance = q.nodeFloats[at + 3];
                node.costMalus = q.nodeFloats[at + 4];
                node.cameFrom = before;
                nodes.add(node);
                before = node;
            }
            final int t = 3 * q.target;
            return new Path(nodes, new BlockPos(q.targets[t], q.targets[t + 1], q.targets[t + 2]), q.reached);
        }

        // Exceptions must not reach the module's native code, so they wait in `thrown`.

        @Override
        public long section(final int chunkX, final int index, final int chunkZ) {
            try {
                final ChunkAccess chunk = this.level.vertex$chunks()[chunkX - this.query.chunkX][chunkZ - this.query.chunkZ];
                if (chunk == null) {
                    return 0L;
                }
                final LevelChunkSection section = chunk.getSection(index);
                if (section.hasOnlyAir()) {
                    return AIR.address();
                }
                Blocks blocks = section.vertexPathBlocks;
                if (blocks == null || blocks.table != this.table) {
                    section.vertexPathBlocks = blocks = new Blocks(this.table, section);
                }
                return blocks.bytes.address();
            } catch (final Throwable e) {
                this.thrown = e;
                return 0L;
            }
        }

        @Override
        public boolean collides(final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
            try {
                return !this.level.noCollision(this.mob, new AABB(minX, minY, minZ, maxX, maxY, maxZ));
            } catch (final Throwable e) {
                this.thrown = e;
                return true;
            }
        }

        @Override
        public double top(final int x, final int y, final int z) {
            try {
                final VoxelShape shape = this.level.getBlockState(this.pos.set(x, y, z)).getCollisionShape(this.level, this.pos);
                return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
            } catch (final Throwable e) {
                this.thrown = e;
                return 0.0;
            }
        }
    }
}
