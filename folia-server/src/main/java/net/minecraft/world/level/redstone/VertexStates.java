package net.minecraft.world.level.redstone;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.CopperBulbBlock;
import net.minecraft.world.level.block.CrafterBlock;
import net.minecraft.world.level.block.DetectorRailBlock;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.RailBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.RedstoneWallTorchBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.SupportType;
import net.minecraft.world.level.block.TargetBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.TripWireHookBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ComparatorMode;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.PistonType;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/**
 * Describes every block state to a module that runs redstone. {@code native/src/table.rs} of Cuprite has the other side.
 *
 * <p>What a block does with power is found by asking it, in a world that gives no answers. If it asks that world, the
 * state is marked, and the module has to ask each time.
 */
final class VertexStates {

    private static final int AIR = 1, CONDUCTS = 1 << 1, CONDUCTS_ASK = 1 << 2, SOURCE = 1 << 3, SIGNAL_ASK = 1 << 4, ANALOG = 1 << 5, ANALOG_ASK = 1 << 6,
        BLOCK_ENTITY = 1 << 7, STURDY = 1 << 8, STURDY_ASK = 1 << 14, RIGID_UP = 1 << 15, CENTER_UP = 1 << 16, TELLS = 1 << 17, SHAPES = 1 << 18,
        PLACES = 1 << 19, REMOVES = 1 << 20, INDIRECT = 1 << 21, UNBREAKABLE = 1 << 22, FIXED = 1 << 23, CONNECTS = 1 << 24, CONNECTS_LEVEL = 1 << 28,
        WATERLOGGED = 1 << 29, WALL = 1 << 30;
    private static final Map<Property<?>, Integer> SWITCHES = Map.ofEntries(
        Map.entry(BlockStateProperties.POWERED, 3), Map.entry(BlockStateProperties.LIT, 4), Map.entry(BlockStateProperties.OPEN, 5),
        Map.entry(BlockStateProperties.EXTENDED, 6), Map.entry(BlockStateProperties.LOCKED, 7), Map.entry(BlockStateProperties.TRIGGERED, 8),
        Map.entry(BlockStateProperties.ENABLED, 9), Map.entry(BlockStateProperties.CRAFTING, 10), Map.entry(BlockStateProperties.ATTACHED, 11),
        Map.entry(BlockStateProperties.IN_WALL, 14), Map.entry(BlockStateProperties.WATERLOGGED, 15),
        Map.entry(BlockStateProperties.DISARMED, 27), Map.entry(BlockStateProperties.SHORT, 28)
    );
    private static final Map<Class<?>, Integer> METHODS = new HashMap<>();
    private static final BlockPos ZERO = BlockPos.ZERO;
    private static final BlockGetter NOWHERE = new BlockGetter() {
        @Override
        public @Nullable BlockEntity getBlockEntity(final BlockPos pos) {
            throw new Asks();
        }

        @Override
        public BlockState getBlockState(final BlockPos pos) {
            throw new Asks();
        }

        @Override
        public @Nullable BlockState getBlockStateIfLoaded(final BlockPos pos) {
            throw new Asks();
        }

        @Override
        public @Nullable FluidState getFluidIfLoaded(final BlockPos pos) {
            throw new Asks();
        }

        @Override
        public FluidState getFluidState(final BlockPos pos) {
            return Fluids.EMPTY.defaultFluidState();
        }

        @Override
        public int getHeight() {
            throw new Asks();
        }

        @Override
        public int getMinY() {
            throw new Asks();
        }
    };

    /** By number. */
    static BlockState[] states;
    static Block[] blocks;

    private static final class Asks extends RuntimeException {
        private Asks() {
            super(null, null, false, false);
        }
    }

    private VertexStates() {
    }

    static void describe(final dev.vertex.engine.api.Circuits circuits) {
        final int count = Block.BLOCK_STATE_REGISTRY.size();
        states = new BlockState[count];
        blocks = new Block[BuiltInRegistries.BLOCK.size()];
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment rows = arena.allocate(count * 32L, 8);
            final MemorySegment defaults = arena.allocate(blocks.length * 8L, 8);
            final Map<Block, Map<List<Object>, Integer>> rest = new HashMap<>();
            for (int i = 0; i < count; i++) {
                final BlockState state = Block.BLOCK_STATE_REGISTRY.byId(i);
                states[i] = state;
                state.vertex$id = i;
                describe(state, rest.computeIfAbsent(state.getBlock(), _ -> new HashMap<>()), rows.asSlice(i * 32L, 32));
            }
            for (int i = 0; i < blocks.length; i++) {
                blocks[i] = BuiltInRegistries.BLOCK.byId(i);
                defaults.setAtIndex(ValueLayout.JAVA_INT, i * 2L, i);
                defaults.setAtIndex(ValueLayout.JAVA_INT, i * 2L + 1, blocks[i].defaultBlockState().vertex$id);
            }
            circuits.start(rows.address(), count, defaults.address(), blocks.length, Blocks.VOID_AIR.defaultBlockState().vertex$id);
        }
    }

    private static void describe(final BlockState state, final Map<List<Object>, Integer> rests, final MemorySegment row) {
        final Block block = state.getBlock();
        final int kind = kind(block);
        long signal = 0, direct = 0;
        int flags = methods(block.getClass());
        flags |= state.isAir() ? AIR : 0;
        flags |= state.isSignalSource() ? SOURCE : 0;
        flags |= state.hasBlockEntity() ? BLOCK_ENTITY : 0;
        flags |= state.getDestroySpeed(NOWHERE, ZERO) == -1.0F ? UNBREAKABLE : 0;
        // Those PistonBaseBlock.isPushable names.
        flags |= block == Blocks.OBSIDIAN || block == Blocks.CRYING_OBSIDIAN || block == Blocks.RESPAWN_ANCHOR || block == Blocks.REINFORCED_DEEPSLATE ? FIXED : 0;
        flags |= state.is(BlockTags.WALLS) ? WALL : 0;
        flags |= state.getValueOrElse(BlockStateProperties.WATERLOGGED, false) ? WATERLOGGED : 0;
        try {
            flags |= state.isRedstoneConductor(NOWHERE, ZERO) ? CONDUCTS : 0;
        } catch (final RuntimeException asks) {
            flags |= CONDUCTS_ASK;
        }
        try {
            for (final Direction direction : Direction.values()) {
                flags |= state.isFaceSturdy(NOWHERE, ZERO, direction) ? STURDY << direction.get3DDataValue() : 0;
            }
            flags |= state.isFaceSturdy(NOWHERE, ZERO, Direction.UP, SupportType.RIGID) ? RIGID_UP : 0;
            flags |= state.isFaceSturdy(NOWHERE, ZERO, Direction.UP, SupportType.CENTER) ? CENTER_UP : 0;
        } catch (final RuntimeException asks) {
            flags |= STURDY_ASK;
        }
        if (block instanceof RedStoneWireBlock) {
            flags |= SIGNAL_ASK;
        } else {
            try {
                for (final Direction direction : Direction.values()) {
                    signal |= (long) state.getSignal(NOWHERE, ZERO, direction) << direction.get3DDataValue() * 4;
                    direct |= (long) state.getDirectSignal(NOWHERE, ZERO, direction) << direction.get3DDataValue() * 4;
                }
            } catch (final RuntimeException asks) {
                flags |= SIGNAL_ASK;
                signal = direct = 0;
            }
        }
        int analog = 0;
        if (state.hasAnalogOutputSignal()) {
            flags |= ANALOG;
            analog = block instanceof CopperBulbBlock ? state.getValue(CopperBulbBlock.LIT) ? 15 : 0 : analog(state);
            if (analog < 0) {
                flags |= ANALOG_ASK;
                analog = 0;
            }
        }
        for (final Direction direction : Direction.Plane.HORIZONTAL) {
            flags |= RedStoneWireBlock.shouldConnectTo(state, direction) ? CONNECTS << direction.get3DDataValue() - 2 : 0;
        }
        flags |= RedStoneWireBlock.shouldConnectTo(state, null) ? CONNECTS_LEVEL : 0;

        int sides = 0, props = block == Blocks.STICKY_PISTON ? 1 << 26 : 0, away = 0;
        if (block instanceof RedStoneWireBlock) {
            int shift = 0;
            for (final Direction direction : new Direction[] {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST}) {
                final RedstoneSide side = state.getValue(RedStoneWireBlock.PROPERTY_BY_DIRECTION.get(direction));
                sides |= (side == RedstoneSide.NONE ? 0 : side == RedstoneSide.SIDE ? 1 : 2) << shift;
                shift += 2;
            }
        }
        final List<Object> others = new java.util.ArrayList<>();
        for (final Property<?> property : state.getProperties()) {
            final int packed = property(state, property);
            if (packed < 0) {
                others.add(state.getValue(property));
            } else {
                props |= packed;
            }
        }
        final int rest = rests.computeIfAbsent(others, _ -> rests.size());
        if (block instanceof RedstoneWallTorchBlock) {
            away = state.getValue(RedstoneWallTorchBlock.FACING).get3DDataValue();
        } else if (block instanceof LeverBlock || block instanceof ButtonBlock) {
            final AttachFace face = state.getValue(BlockStateProperties.ATTACH_FACE);
            final Direction direction = face == AttachFace.CEILING ? Direction.DOWN : face == AttachFace.FLOOR ? Direction.UP : state.getValue(LeverBlock.FACING);
            away = direction.get3DDataValue();
        } else {
            away = Direction.UP.get3DDataValue();
        }
        long notes = state.instrument().ordinal() | (state.instrument().worksAboveNoteBlock() ? 1 << 8 : 0) | (long) away << 24;
        if (block instanceof NoteBlock) {
            final var own = state.getValue(NoteBlock.INSTRUMENT);
            notes |= (own.worksAboveNoteBlock() ? 1 << 9 : 0) | (long) own.ordinal() << 16;
        }
        row.setAtIndex(ValueLayout.JAVA_LONG, 0,
            BuiltInRegistries.BLOCK.getId(block) | (long) kind << 16 | (long) state.getPistonPushReaction().ordinal() << 24 | (long) flags << 32);
        row.setAtIndex(ValueLayout.JAVA_LONG, 1, signal | direct << 24 | (long) analog << 48 | (long) sides << 52);
        row.setAtIndex(ValueLayout.JAVA_LONG, 2, props & 0xFFFFFFFFL | (long) rest << 32);
        row.setAtIndex(ValueLayout.JAVA_LONG, 3, notes);
    }

    private static int analog(final BlockState state) {
        try {
            final int first = state.getAnalogOutputSignal(null, ZERO, Direction.DOWN);
            for (final Direction direction : Direction.values()) {
                if (state.getAnalogOutputSignal(null, ZERO, direction) != first) {
                    return -1;
                }
            }
            return first;
        } catch (final RuntimeException asks) {
            return -1;
        }
    }

    /** The bits for one property, or -1 if the module does not know it. */
    private static int property(final BlockState state, final Property<?> property) {
        final Integer bit = SWITCHES.get(property);
        final Object value = state.getValue(property);
        if (bit != null) {
            return (Boolean) value ? 1 << bit : 0;
        } else if (property == BlockStateProperties.FACING || property == BlockStateProperties.HORIZONTAL_FACING || property == BlockStateProperties.FACING_HOPPER) {
            return ((Direction) value).get3DDataValue();
        } else if (property == BlockStateProperties.MODE_COMPARATOR) {
            return value == ComparatorMode.SUBTRACT ? 1 << 12 : 0;
        } else if (property == BlockStateProperties.DOUBLE_BLOCK_HALF) {
            return value == DoubleBlockHalf.UPPER ? 1 << 13 : 0;
        } else if (property == BlockStateProperties.DELAY) {
            return (Integer) value - 1 << 16;
        } else if (property == BlockStateProperties.POWER) {
            return (Integer) value << 18;
        } else if (property == BlockStateProperties.RAIL_SHAPE || property == BlockStateProperties.RAIL_SHAPE_STRAIGHT) {
            return ((Enum<?>) value).ordinal() << 22;
        } else if (property == BlockStateProperties.PISTON_TYPE) {
            return value == PistonType.STICKY ? 1 << 26 : 0;
        }
        return -1;
    }

    /** The numbers are those of {@code Kind} in Rust. */
    private static int kind(final Block block) {
        return switch (block) {
            case RedStoneWireBlock _ -> 1;
            case RedstoneLampBlock _ -> 2;
            case CopperBulbBlock _ -> 3;
            case RedstoneWallTorchBlock _ -> 5;
            case RedstoneTorchBlock _ -> 4;
            case RepeaterBlock _ -> 6;
            case ComparatorBlock _ -> 7;
            case ObserverBlock _ -> 8;
            case LeverBlock _ -> 9;
            case ButtonBlock _ -> 9;
            case TargetBlock _ -> 10;
            case DoorBlock _ -> 11;
            case TrapDoorBlock _ -> 12;
            case FenceGateBlock _ -> 13;
            case NoteBlock _ -> 14;
            case PoweredRailBlock _ -> 15;
            case DetectorRailBlock _ -> 16;
            case RailBlock _ -> 17;
            case TntBlock _ -> 18;
            case BellBlock _ -> 19;
            case PistonBaseBlock _ -> 20;
            case PistonHeadBlock _ -> 21;
            case MovingPistonBlock _ -> 22;
            case HopperBlock _ -> 23;
            case DispenserBlock _ -> 24;
            case CrafterBlock _ -> 25;
            case TripWireHookBlock _ -> 26;
            case TripWireBlock _ -> 27;
            default -> block == Blocks.SLIME_BLOCK ? 28 : block == Blocks.HONEY_BLOCK ? 29 : block == Blocks.REDSTONE_BLOCK ? 30 : 0;
        };
    }

    private static int methods(final Class<?> type) {
        return METHODS.computeIfAbsent(type, t -> (overrides(t, "neighborChanged") ? TELLS : 0) | (overrides(t, "updateShape") ? SHAPES : 0)
            | (overrides(t, "onPlace") ? PLACES : 0) | (overrides(t, "affectNeighborsAfterRemoval") ? REMOVES : 0)
            | (overrides(t, "updateIndirectNeighbourShapes") ? INDIRECT : 0));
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
