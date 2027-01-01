package net.minecraft.world.level.redstone;

import ca.spottedleaf.leafprofiler.LProfilerRegistry;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.server.ChunkSystemMinecraftServer;
import com.mojang.logging.LogUtils;
import dev.vertex.engine.VertexRedstone;
import dev.vertex.engine.api.Circuits;
import io.papermc.paper.configuration.WorldConfiguration.Misc.RedstoneImplementation;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.CopperBulbBlock;
import net.minecraft.world.level.block.CrafterBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.SupportType;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.TripWireHookBlock;
import net.minecraft.world.level.block.entity.ComparatorBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** Has a module run the redstone of one region. {@link Circuits} says how. */
public final class VertexCircuits implements Circuits.World {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final MemorySegment MEMORY = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
    // Places on the desk, in bytes.
    private static final int TIME = 0, FLAGS = 8, STOPPED = 16, OPS = 24, OP_COUNT = 32, CHANGES = 40, CHANGE_ROOM = 48, CHANGE_COUNT = 56, BORDER = 64, ORDER = 80;
    public static final VarHandle COUNTER = LONG.varHandle();
    private static final SupportType[] SUPPORT = {SupportType.FULL, SupportType.CENTER, SupportType.RIGID};
    private static final int ALL_AROUND = 6;
    private static final LongAdder UPDATES = new LongAdder(), TICKS = new LongAdder(), WRITTEN = new LongAdder(), ASKED = new LongAdder();

    private static volatile @Nullable Circuits circuits;

    private final ServerLevel level;
    private final RegionizedWorldData data;
    private Circuits.@Nullable Region region;
    private long desk;
    /** Calls into the module that have not returned. */
    private int depth;
    private boolean writing;
    private @Nullable Throwable failure;
    /** The chunks the module may have addresses of. */
    private final Long2ObjectOpenHashMap<VertexMirror> mirrors = new Long2ObjectOpenHashMap<>();
    /** The chunks whose ticks the module has. */
    private final Long2ObjectOpenHashMap<LevelChunkTicks<Block>> lent = new Long2ObjectOpenHashMap<>();
    /** Chunks that went while the module was at work. */
    private final List<VertexMirror> dropped = new ArrayList<>();
    private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
    private final boolean ours;

    public VertexCircuits(final ServerLevel level, final RegionizedWorldData data) {
        this.level = level;
        this.data = data;
        this.ours = !level.isDebug() && !level.enabledFeatures().contains(FeatureFlags.REDSTONE_EXPERIMENTS);
    }

    public static synchronized void register(final Circuits registered) {
        if (circuits != null) {
            throw new IllegalStateException("another module already runs redstone");
        }
        Objects.requireNonNull(registered);
        // Sets up tables for seconds. Block events did that soon after the start, and now may not happen for long.
        Blocks.STONE.defaultBlockState().asBlockData();
        VertexStates.describe(registered);
        circuits = registered;
    }

    /** Calls for updates and for ticks, blocks written, and questions of the module. */
    public static long[] totals() {
        return new long[] {UPDATES.sum(), TICKS.sum(), WRITTEN.sum(), ASKED.sum()};
    }

    /** Whether the module runs redstone here. */
    public boolean active() {
        return circuits != null && this.ours && this.level.paperConfig().misc.redstoneImplementation == RedstoneImplementation.VANILLA;
    }

    /** The region gets other land. Nothing of it runs now. */
    public void forget() {
        if (this.region == null) {
            return;
        }
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment toggle = arena.allocate(16, 8);
            while (this.region.takeToggle(toggle.address())) {
                if (this.data.redstoneUpdateInfos == null) {
                    this.data.redstoneUpdateInfos = new ArrayDeque<>();
                }
                this.data.redstoneUpdateInfos.add(new RedstoneTorchBlock.Toggle(BlockPos.of(toggle.get(LONG, 0)), toggle.get(LONG, 8)));
            }
        }
        this.takeBackTicks();
        this.region.forget();
        this.mirrors.values().forEach(mirror -> mirror.owner = null);
        this.mirrors.clear();
    }

    void drop(final VertexMirror mirror) {
        if (this.depth > 0) {
            this.dropped.add(mirror);
            return;
        }
        final ChunkPos pos = mirror.chunk.getPos();
        mirror.owner = null;
        this.region.dropChunk(pos.x(), pos.z());
        this.mirrors.remove(pos.pack(), mirror);
    }

    void changed(final BlockPos pos, final BlockState before, final BlockState after) {
        this.changed(pos, before.vertex$id | (long) after.vertex$id << 16);
    }

    void output(final BlockPos pos, final BlockState state, final int output) {
        this.changed(pos, state.vertex$id | (long) state.vertex$id << 16 | 1L << 32 | (long) output << 33);
    }

    private void changed(final BlockPos pos, final long states) {
        if (this.writing) {
            return;
        }
        final long count = MEMORY.get(LONG, this.desk + CHANGE_COUNT);
        if (count == MEMORY.get(LONG, this.desk + CHANGE_ROOM)) {
            this.region.grow();
        }
        final long entry = MEMORY.get(LONG, this.desk + CHANGES) + count * 16;
        MEMORY.set(LONG, entry, pos.asLong());
        MEMORY.set(LONG, entry + 8, states);
        MEMORY.set(LONG, this.desk + CHANGE_COUNT, count + 1);
    }

    // What the server calls.

    private Circuits.Region open() {
        Circuits.Region region = this.region;
        if (region == null) {
            this.region = region = circuits.region(this, this.level.getMinY(), this.level.getHeight(), this.level.neighbourUpdateMax);
            this.desk = region.desk();
            MEMORY.set(LONG, this.desk + ORDER, this.level.vertex$subTickCount.address());
        }
        if (this.depth++ == 0) {
            MEMORY.set(LONG, this.desk + TIME, this.data.getRedstoneGameTime());
            final WorldBorder border = this.level.getWorldBorder();
            MEMORY.set(INT, this.desk + BORDER, Mth.ceil(border.getMinX()));
            MEMORY.set(INT, this.desk + BORDER + 4, Mth.ceil(border.getMaxX()));
            MEMORY.set(INT, this.desk + BORDER + 8, Mth.ceil(border.getMinZ()));
            MEMORY.set(INT, this.desk + BORDER + 12, Mth.ceil(border.getMaxZ()));
            if (this.data.redstoneUpdateInfos != null && !this.data.redstoneUpdateInfos.isEmpty()) {
                for (final RedstoneTorchBlock.Toggle toggle : this.data.redstoneUpdateInfos) {
                    region.addToggle(toggle.pos.asLong(), toggle.when());
                }
                this.data.redstoneUpdateInfos.clear();
            }
        }
        this.flags();
        return region;
    }

    private void close() {
        try {
            this.write();
        } finally {
            if (--this.depth == 0) {
                this.dropGone();
            }
            final Throwable failure = this.failure;
            if (failure != null) {
                this.failure = null;
                MEMORY.set(LONG, this.desk + STOPPED, 0);
                throw sneak(failure);
            }
        }
    }

    private void dropGone() {
        if (!this.dropped.isEmpty()) {
            final List<VertexMirror> gone = List.copyOf(this.dropped);
            this.dropped.clear();
            gone.forEach(this::drop);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneak(final Throwable failure) throws T {
        throw (T) failure;
    }

    private void flags() {
        int flags = 0;
        if (org.bukkit.event.block.BlockRedstoneEvent.getHandlerList().getRegisteredListeners().length > 0) {
            flags |= Circuits.REDSTONE_EVENT;
        }
        if (org.bukkit.event.block.BlockPhysicsEvent.getHandlerList().getRegisteredListeners().length > 0) {
            flags |= Circuits.PHYSICS_EVENT;
        }
        if (this.data.captureBlockStates || this.data.captureTreeGeneration) {
            flags |= Circuits.SERVER_ONLY;
        }
        if (io.papermc.paper.configuration.GlobalConfiguration.get().blockUpdates.disableNoteblockUpdates) {
            flags |= Circuits.NO_NOTE_BLOCKS;
        }
        if (BlockPistonExtendEvent.getHandlerList().getRegisteredListeners().length > 0 || BlockPistonRetractEvent.getHandlerList().getRegisteredListeners().length > 0) {
            flags |= Circuits.PISTON_EVENT;
        }
        if (VertexRedstone.pistonDuplication()) {
            flags |= Circuits.DUPLICATE;
        }
        if (VertexRedstone.blockBreaking()) {
            flags |= Circuits.BREAK_BLOCKS;
        }
        if (io.papermc.paper.configuration.GlobalConfiguration.get().blockUpdates.disableTripwireUpdates) {
            flags |= Circuits.NO_TRIPWIRE;
        }
        if (VertexRedstone.hooksWithoutBlock()) {
            flags |= Circuits.HOOKS_ANYWHERE;
        }
        MEMORY.set(INT, this.desk + FLAGS, flags);
    }

    public void tell(final BlockPos pos, final Block source) {
        UPDATES.increment();
        final Circuits.Region region = this.open();
        try {
            region.tell(pos.asLong(), id(source));
        } finally {
            this.close();
        }
    }

    public void tellAs(final BlockPos pos, final BlockState state, final Block source, final boolean moved) {
        UPDATES.increment();
        final Circuits.Region region = this.open();
        try {
            region.tellAs(pos.asLong(), state.vertex$id, id(source), moved);
        } finally {
            this.close();
        }
    }

    public void tellAround(final BlockPos pos, final Block source, final @Nullable Direction skip) {
        UPDATES.increment();
        final Circuits.Region region = this.open();
        try {
            region.tellAround(pos.asLong(), id(source), skip == null ? ALL_AROUND : skip.get3DDataValue());
        } finally {
            this.close();
        }
    }

    public void tellShape(final Direction direction, final BlockPos pos, final BlockPos from, final BlockState fromState, final int flags, final int limit) {
        UPDATES.increment();
        final Circuits.Region region = this.open();
        try {
            region.tellShape(direction.get3DDataValue(), pos.asLong(), from.asLong(), fromState.vertex$id, flags, limit);
        } finally {
            this.close();
        }
    }

    public boolean tick(final BlockPos pos, final BlockState state) {
        TICKS.increment();
        final Circuits.Region region = this.open();
        try {
            return region.tick(pos.asLong(), state.vertex$id);
        } finally {
            this.close();
        }
    }

    /** Whether the module also decides which ticks run when. */
    public boolean runsTicks() {
        return this.active() && circuits.runsTicks();
    }

    /** Runs the ticks that are due, or returns false if the server has to. */
    public boolean runTicks(final long time, final int most) {
        if (!this.runsTicks()) {
            this.takeBackTicks();
            return false;
        }
        final LevelTicks<Block> ticks = this.data.getBlockLevelTicks();
        final Circuits.Region region = this.open();
        try {
            ticks.vertex$due(time, key -> this.lend(ticks, key));
            if (!this.lent.isEmpty()) {
                final int count = region.runTicks(time, most);
                TICKS.add(count);
                TickRegionScheduler.getProfiler().addCounter(LProfilerRegistry.BLOCK_OR_FLUID_TICK_COUNT, count);
            }
        } finally {
            this.close();
        }
        return true;
    }

    private boolean lend(final LevelTicks<Block> ticks, final long key) {
        final LevelChunkTicks<Block> container = ticks.vertex$container(key);
        if (container == null) {
            return false;
        }
        this.region.openTicks(ChunkPos.getX(key), ChunkPos.getZ(key));
        if (!container.vertex$lend(this, key)) {
            this.giveBack(key, tick -> {});
            return false;
        }
        this.lent.put(key, container);
        ticks.vertex$next(key, null);
        return true;
    }

    private void takeBackTicks() {
        if (!this.lent.isEmpty()) {
            List.copyOf(this.lent.values()).forEach(LevelChunkTicks::vertex$takeBack);
        }
    }

    /** Called by the ticks of a chunk, which are not lent any more. */
    public void giveBack(final long key, final Consumer<ScheduledTick<Block>> output) {
        ScheduledTick<Block> first = null;
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment tick = arena.allocate(40, 8);
            while (this.region.giveTick(ChunkPos.getX(key), ChunkPos.getZ(key), tick.address())) {
                final ScheduledTick<Block> next = new ScheduledTick<>(
                    VertexStates.blocks[(int) tick.get(LONG, 8)], BlockPos.of(tick.get(LONG, 0)), tick.get(LONG, 16),
                    TickPriority.byValue((int) tick.get(LONG, 24)), tick.get(LONG, 32)
                );
                output.accept(next);
                if (first == null) {
                    first = next;
                }
            }
        }
        if (this.lent.remove(key) != null) {
            this.data.getBlockLevelTicks().vertex$next(key, first);
        }
    }

    public void addTick(final ScheduledTick<Block> tick) {
        this.region.addTick(tick.pos().asLong(), id(tick.type()), tick.triggerTick(), tick.priority().getValue(), tick.subTickOrder());
    }

    public boolean hasTick(final BlockPos pos, final Block block) {
        return this.region.hasTick(pos.asLong(), id(block), false);
    }

    public boolean willTick(final BlockPos pos, final Block block) {
        return this.region != null && this.region.hasTick(pos.asLong(), id(block), true);
    }

    /** Works out a tripwire hook, or returns false if the server has to. */
    public boolean hook(final BlockPos pos, final BlockState state, final boolean gone, final boolean tells, final int source, final @Nullable BlockState sourceState) {
        final Circuits.Region region = this.open();
        try {
            return region.hook(pos.asLong(), state.vertex$id, gone, tells, source, sourceState == null ? 0 : sourceState.vertex$id);
        } finally {
            this.close();
        }
    }

    /** Runs a block event. Answers with whether players are to be told, or {@link Circuits.Region#LEFT}. */
    public int blockEvent(final BlockPos pos, final BlockState state, final int a, final int b) {
        final Circuits.Region region = this.open();
        try {
            return region.blockEvent(pos.asLong(), state.vertex$id, a, b);
        } finally {
            this.close();
        }
    }

    /** A moving block arrived, and its block entity is gone. False if the rest is still to be done. */
    public boolean arrive(final BlockPos pos, final BlockState moved, final boolean cut, final boolean source) {
        final Circuits.Region region = this.open();
        try {
            return region.arrive(pos.asLong(), moved.vertex$id, cut, source);
        } finally {
            this.close();
        }
    }

    private static int id(final Block block) {
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(block);
    }

    // The list.

    private void write() {
        final int count = (int) MEMORY.get(LONG, this.desk + OP_COUNT);
        if (count == 0 || this.writing) {
            return;
        }
        final long from = MEMORY.get(LONG, this.desk + OPS);
        this.writing = true;
        try {
            for (int i = 0; i < count; i++) {
                final long entry = from + i * 24L;
                this.write(MEMORY.get(LONG, entry), this.at.set(MEMORY.get(LONG, entry + 8)), MEMORY.get(LONG, entry + 16));
            }
        } finally {
            this.writing = false;
            MEMORY.set(LONG, this.desk + OP_COUNT, 0);
        }
    }

    private void write(final long what, final BlockPos.MutableBlockPos pos, final long more) {
        final BlockState state = VertexStates.states[(int) (what >> 24) & 0xFFFF];
        final int number = (int) (what >> 40);
        switch ((int) what & 0xFF) {
            case Circuits.SET -> this.set(pos, state, (int) (what >> 8) & 0xFFFF);
            case Circuits.COMPARATOR -> {
                if (this.level.getBlockEntity(pos) instanceof final ComparatorBlockEntity comparator) {
                    comparator.setOutputSignal(number);
                }
            }
            case Circuits.SOUND -> this.sound(pos.immutable(), state, number, more != 0);
            case Circuits.GAME_EVENT -> this.gameEvent(pos.immutable(), state, number);
            case Circuits.LEVEL_EVENT -> this.level.levelEvent(number, pos.immutable(), (int) more);
            case Circuits.WATER_TICK -> this.level.scheduleTick(pos.immutable(), Fluids.WATER, Fluids.WATER.getTickDelay(this.level));
            case Circuits.MOVING -> {
                final BlockPos at = pos.immutable();
                this.level.setBlockEntity(MovingPistonBlock.newMovingBlockEntity(
                    at, this.blockState(at), state, Direction.from3DDataValue((int) more & 7), (more & 8) != 0, (more & 16) != 0
                ));
            }
            case Circuits.HOOK -> TripWireHookBlock.vertex$emit(this.level, pos.immutable(), number);
            case Circuits.RESEND -> this.level.getChunkSource().blockChanged(pos);
            case Circuits.TOO_MANY ->
                LOGGER.error("Too many chained neighbor updates. Skipping the rest. First skipped position: {}", pos.toShortString());
            default -> throw new IllegalStateException("the module asks for " + what);
        }
    }

    private void set(final BlockPos.MutableBlockPos pos, final BlockState state, final int flags) {
        WRITTEN.increment();
        final LevelChunk chunk = this.level.getChunkAt(pos);
        // What follows from it, the module does.
        final BlockState before = chunk.setBlockState(pos, state, flags & ~(Block.UPDATE_NEIGHBORS | Block.UPDATE_MOVE_BY_PISTON) | Block.UPDATE_SKIP_ON_PLACE);
        if (before == null) {
            return;
        }
        if (state.getBlock() instanceof CrafterBlock && this.level.getBlockEntity(pos) instanceof final CrafterBlockEntity crafter) {
            crafter.setTriggered(state.getValue(CrafterBlock.TRIGGERED));
        }
        this.level.chunkPacketBlockController.onBlockChange(this.level, pos, state, before, flags, Block.UPDATE_LIMIT);
        if (before.getBlock() == state.getBlock() && !(state.getBlock() instanceof DoorBlock || state.getBlock() instanceof TrapDoorBlock
                || state.getBlock() instanceof FenceGateBlock || state.getBlock() instanceof PistonBaseBlock)) {
            // The same shape for those who walk, so this is all there is to sending it.
            this.level.getChunkSource().blockChanged(pos);
        } else {
            this.level.notifyAndUpdatePhysics(pos.immutable(), chunk, before, state, state, flags & ~Block.UPDATE_NEIGHBORS | Block.UPDATE_KNOWN_SHAPE, 0);
        }
    }

    private void gameEvent(final BlockPos pos, final BlockState state, final int number) {
        switch (number) {
            case Circuits.EVENT_OPEN -> this.level.gameEvent(null, GameEvent.BLOCK_OPEN, pos);
            case Circuits.EVENT_CLOSE -> this.level.gameEvent(null, GameEvent.BLOCK_CLOSE, pos);
            case Circuits.EVENT_NOTE -> this.level.gameEvent(null, GameEvent.NOTE_BLOCK_PLAY, pos);
            case Circuits.EVENT_ACTIVATE -> this.level.gameEvent(GameEvent.BLOCK_ACTIVATE, pos, GameEvent.Context.of(state));
            case Circuits.EVENT_DEACTIVATE -> this.level.gameEvent(GameEvent.BLOCK_DEACTIVATE, pos, GameEvent.Context.of(state));
            case Circuits.EVENT_DESTROY -> this.level.gameEvent(GameEvent.BLOCK_DESTROY, pos, GameEvent.Context.of(state));
            default -> throw new IllegalStateException("no event " + number);
        }
    }

    private void sound(final BlockPos pos, final BlockState state, final int number, final boolean open) {
        if (number == Circuits.SOUND_BULB) {
            this.level.playSound(null, pos, state.getValue(CopperBulbBlock.LIT) ? SoundEvents.COPPER_BULB_TURN_ON : SoundEvents.COPPER_BULB_TURN_OFF, SoundSource.BLOCKS);
            return;
        }
        if (number == Circuits.SOUND_PISTON_OUT || number == Circuits.SOUND_PISTON_IN) {
            final boolean out = number == Circuits.SOUND_PISTON_OUT;
            this.level.playSound(null, pos, out ? SoundEvents.PISTON_EXTEND : SoundEvents.PISTON_CONTRACT, SoundSource.BLOCKS, 0.5F,
                this.level.getRandom().nextFloat() * (out ? 0.25F : 0.15F) + 0.6F);
            return;
        }
        final SoundEvent sound = switch (state.getBlock()) {
            case final DoorBlock door -> open ? door.type().doorOpen() : door.type().doorClose();
            case final TrapDoorBlock door -> open ? door.type.trapdoorOpen() : door.type.trapdoorClose();
            case final FenceGateBlock gate -> open ? gate.type.fenceGateOpen() : gate.type.fenceGateClose();
            default -> throw new IllegalStateException("no sound for " + state);
        };
        this.level.playSound(null, pos, sound, SoundSource.BLOCKS, 1.0F, this.level.getRandom().nextFloat() * 0.1F + 0.9F);
    }

    // What the module asks.

    private void stop(final Throwable failure) {
        if (this.failure == null) {
            this.failure = failure;
        } else if (this.failure != failure) {
            this.failure.addSuppressed(failure);
        }
        MEMORY.set(LONG, this.desk + STOPPED, 1);
    }

    @Override
    public long section(final int x, final int y, final int z) {
        VertexMirror mirror = this.mirrors.get(ChunkPos.pack(x, z));
        if (mirror == null) {
            final LevelChunk chunk = TickThread.isTickThreadFor(this.level, x, z) ? this.level.getChunkIfLoaded(x, z) : null;
            if (chunk == null) {
                return 0;
            }
            mirror = chunk.vertex$mirror;
            if (mirror == null) {
                chunk.vertex$mirror = mirror = new VertexMirror(chunk);
            }
            mirror.owner = this;
            this.mirrors.put(ChunkPos.pack(x, z), mirror);
        }
        return mirror.section(y - this.level.getMinSectionY());
    }

    @Override
    public boolean reaches(final long pos) {
        final BlockPos at = BlockPos.of(pos);
        return TickThread.isTickThreadFor(this.level, at, 25) && this.level.getChunkIfLoaded(at) != null;
    }

    @Override
    public boolean inland(final int x, final int z) {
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

    private interface Question {
        int ask();
    }

    /** Answers 0 if it fails; the module does not look at that. */
    private int ask(final Question question) {
        ASKED.increment();
        try {
            this.write();
            return question.ask();
        } catch (final Throwable t) {
            this.stop(t);
            return 0;
        } finally {
            this.flags();
        }
    }

    private BlockState blockState(final BlockPos pos) {
        return this.level.getBlockState(pos);
    }

    @Override
    public int state(final long pos) {
        return this.ask(() -> this.blockState(BlockPos.of(pos)).vertex$id);
    }

    @Override
    public void neighborChanged(final long pos, final int state, final int source, final boolean moved, final long eventFrom) {
        this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            if (eventFrom == Circuits.NO_EVENT) {
                VertexStates.states[state].handleNeighborChanged(this.level, at, VertexStates.blocks[source], null, moved);
            } else {
                NeighborUpdater.executeUpdate(this.level, VertexStates.states[state], at, VertexStates.blocks[source], null, moved, BlockPos.of(eventFrom));
            }
            return 0;
        });
    }

    @Override
    public void shapeChanged(final int direction, final long pos, final long from, final int fromState, final int flags, final int limit) {
        this.ask(() -> {
            NeighborUpdater.executeShapeUpdate(this.level, Direction.from3DDataValue(direction), BlockPos.of(pos), BlockPos.of(from), VertexStates.states[fromState], flags, limit);
            return 0;
        });
    }

    @Override
    public boolean setBlock(final long pos, final int state, final int flags, final int limit) {
        return this.ask(() -> this.level.setBlock(BlockPos.of(pos), VertexStates.states[state], flags, limit) ? 1 : 0) != 0;
    }

    @Override
    public void destroyBlock(final long pos, final boolean drop, final int limit) {
        this.ask(() -> this.level.destroyBlock(BlockPos.of(pos), drop, null, limit) ? 1 : 0);
    }

    @Override
    public int signal(final long pos, final int direction, final boolean direct) {
        return this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            final BlockState state = this.blockState(at);
            final Direction from = Direction.from3DDataValue(direction);
            return direct ? state.getDirectSignal(this.level, at, from) : state.getSignal(this.level, at, from);
        });
    }

    @Override
    public boolean conducts(final long pos) {
        return this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            return this.blockState(at).isRedstoneConductor(this.level, at) ? 1 : 0;
        }) != 0;
    }

    @Override
    public boolean sturdy(final long pos, final int direction, final int support) {
        return this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            return this.blockState(at).isFaceSturdy(this.level, at, Direction.from3DDataValue(direction), SUPPORT[support]) ? 1 : 0;
        }) != 0;
    }

    @Override
    public int analog(final long pos, final int direction) {
        return this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            return this.blockState(at).getAnalogOutputSignal(this.level, at, Direction.from3DDataValue(direction));
        });
    }

    @Override
    public int frame(final long pos, final int direction) {
        return this.ask(() -> {
            final ItemFrame frame = ((ComparatorBlock) Blocks.COMPARATOR).getItemFrame(this.level, Direction.from3DDataValue(direction), BlockPos.of(pos));
            return frame == null ? -1 : frame.getAnalogOutput();
        });
    }

    @Override
    public int comparator(final long pos) {
        return this.ask(() -> this.level.getBlockEntity(BlockPos.of(pos)) instanceof final ComparatorBlockEntity comparator ? comparator.getOutputSignal() : 0);
    }

    @Override
    public int redstoneEvent(final long pos, final int old, final int current) {
        return this.ask(() -> org.bukkit.craftbukkit.event.CraftEventFactory.callRedstoneChange(this.level, BlockPos.of(pos), old, current).getNewCurrent());
    }

    @Override
    public boolean physicsEvent(final long pos, final int state, final long from) {
        return this.ask(() -> new org.bukkit.event.block.BlockPhysicsEvent(
            org.bukkit.craftbukkit.block.CraftBlock.at(this.level, BlockPos.of(pos)), VertexStates.states[state].asBlockData(),
            org.bukkit.craftbukkit.block.CraftBlock.at(this.level, BlockPos.of(from))
        ).callEvent() ? 1 : 0) != 0;
    }

    @Override
    public void schedule(final long pos, final int block, final int delay, final int priority) {
        this.level.scheduleTick(BlockPos.of(pos), VertexStates.blocks[block], delay, TickPriority.byValue(priority));
    }

    @Override
    public boolean hasTick(final long pos, final int block, final boolean thisTick) {
        final BlockPos at = BlockPos.of(pos);
        final Block type = VertexStates.blocks[block];
        return thisTick ? this.level.getBlockTicks().willTickThisTick(at, type) : this.level.getBlockTicks().hasScheduledTick(at, type);
    }

    @Override
    public boolean lendTicks(final int x, final int z) {
        return this.ask(() -> this.lend(this.data.getBlockLevelTicks(), ChunkPos.pack(x, z)) ? 1 : 0) != 0;
    }

    @Override
    public boolean ticksAt(final int x, final int z) {
        return this.ask(() -> this.level.isPositionTickingWithEntitiesLoaded(ChunkPos.pack(x, z)) ? 1 : 0) != 0;
    }

    @Override
    public void tickBlock(final long pos, final int block) {
        this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            final BlockState state = this.blockState(at);
            if (state.is(VertexStates.blocks[block])) {
                state.tick(this.level, at, this.level.getRandom());
            }
            return 0;
        });
    }

    @Override
    public void betweenTicks() {
        this.ask(() -> {
            ((ChunkSystemMinecraftServer) this.level.getServer()).moonrise$executeMidTickTasks();
            // The module has no addresses in use now.
            if (this.depth == 1) {
                this.depth = 0;
                try {
                    this.dropGone();
                } finally {
                    this.depth = 1;
                }
            }
            return 0;
        });
    }

    @Override
    public void pushEvent(final long pos, final int block, final int a, final int b) {
        this.level.blockEvent(BlockPos.of(pos), VertexStates.blocks[block], a, b);
    }

    @Override
    public int shapeOf(final long pos, final int state, final int direction) {
        return this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            final Direction to = Direction.from3DDataValue(direction);
            final BlockPos beside = at.relative(to);
            return VertexStates.states[state].updateShape(this.level, this.level, at, to, beside, this.blockState(beside), this.level.getRandom()).vertex$id;
        });
    }

    @Override
    public void removeBlock(final long pos) {
        this.ask(() -> this.level.removeBlock(BlockPos.of(pos), false) ? 1 : 0);
    }

    @Override
    public void removed(final long pos, final int state) {
        this.ask(() -> {
            VertexStates.states[state].affectNeighborsAfterRemoval(this.level, BlockPos.of(pos), false);
            return 0;
        });
    }

    @Override
    public void dropResources(final long pos, final int state, final long piston) {
        this.ask(() -> {
            final BlockPos at = BlockPos.of(pos);
            final BlockState broken = VertexStates.states[state];
            Block.dropResources(broken, this.level, at, broken.hasBlockEntity() ? this.level.getBlockEntity(at) : null, BlockPos.of(piston));
            return 0;
        });
    }

    @Override
    public boolean justPushed(final long pos) {
        return this.ask(() -> this.level.getBlockEntity(BlockPos.of(pos)) instanceof final PistonMovingBlockEntity moving && moving.isExtending()
            && (moving.getProgress(0.0F) < 0.5F || this.data.getRedstoneGameTime() == moving.getLastTicked() || this.level.isHandlingTick()) ? 1 : 0) != 0;
    }

    @Override
    public boolean finishMoving(final long pos, final int only) {
        return this.ask(() -> {
            if (this.level.getBlockEntity(BlockPos.of(pos)) instanceof final PistonMovingBlockEntity moving
                && (only < 0 || moving.isExtending() && moving.getDirection().get3DDataValue() == only)) {
                moving.finalTick();
                return 1;
            }
            return 0;
        }) != 0;
    }

    @Override
    public boolean pistonEvent(final long pos, final int direction, final boolean extend, final long positions, final int count, final int moved) {
        return this.ask(() -> {
            final List<BlockPos> blocks = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                blocks.add(BlockPos.of(MEMORY.get(LONG, positions + i * 8L)));
            }
            final List<org.bukkit.block.Block> shown = blocks.stream().<org.bukkit.block.Block>map(at -> CraftBlock.at(this.level, at)).toList();
            final Direction to = Direction.from3DDataValue(direction);
            final org.bukkit.block.Block piston = CraftBlock.at(this.level, BlockPos.of(pos));
            final BlockPistonEvent event = extend ? new BlockPistonExtendEvent(piston, shown, CraftBlock.notchToBlockFace(to))
                : new BlockPistonRetractEvent(piston, shown, CraftBlock.notchToBlockFace(to));
            if (event.callEvent()) {
                return 1;
            }
            // Players saw it move already.
            final BlockState air = Blocks.AIR.defaultBlockState();
            for (final BlockPos at : blocks.subList(moved, count)) {
                this.level.sendBlockUpdated(at, air, this.blockState(at), Block.UPDATE_ALL);
            }
            for (final BlockPos at : blocks.subList(0, moved)) {
                this.level.sendBlockUpdated(at, air, this.blockState(at), Block.UPDATE_ALL);
                this.level.sendBlockUpdated(at.relative(to), air, this.blockState(at.relative(to)), Block.UPDATE_ALL);
            }
            return 0;
        }) != 0;
    }
}
