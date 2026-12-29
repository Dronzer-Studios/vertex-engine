package dev.vertex.engine;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.ChunkLighter;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.slf4j.Logger;

/**
 * Lets a module light new chunks in place of the server's light engine.
 *
 * <p>The light engine still decides which sections hold light and still lights every later block
 * change; only the first fill of a new chunk, by far the largest job, is handed over. It calls in
 * once its caches are set up, and does the work itself whenever this says no.
 *
 * <p>{@code -Dvertex.light=false} turns this off. {@code -Dvertex.light.check=true} has both
 * engines light every chunk, keeps the server's result and reports where they differ.
 * {@code -Dvertex.light.time=true} logs the time a chunk takes.
 */
public final class VertexLight {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean ENABLED = !"false".equals(System.getProperty("vertex.light"));
    private static final boolean CHECK = Boolean.getBoolean("vertex.light.check");
    private static final boolean TIME = Boolean.getBoolean("vertex.light.time");
    private static final int NIBBLES = SWMRNibbleArray.ARRAY_SIZE;
    private static final int STATE_BYTES = 16;
    /** Largest palette a section keeps before its cells name states directly. */
    private static final int MAX_PALETTE = 256;
    /** Words of a section at 16 bits a cell, the most the format holds. */
    private static final int MAX_WORDS = 1024;

    private static volatile ChunkLighter lighter;
    private static final AtomicInteger FAILURES = new AtomicInteger();
    private static final LongAdder NANOS = new LongAdder();
    private static final LongAdder FILLS = new LongAdder();
    private static final LongAdder WRONG = new LongAdder();
    private static final LongAdder CHECKED = new LongAdder();
    private static final LongAdder DECLINED = new LongAdder();

    private VertexLight() {
    }

    static synchronized void register(final ChunkLighter module) {
        if (pending != null || lighter != null) {
            throw new IllegalStateException("a chunk lighter is already registered by another module");
        }
        pending = module;
    }

    /** Registered, but not yet given the block states: modules load before the registries fill. */
    private static volatile ChunkLighter pending;

    private static final class Buffers {
        final int sections;
        final MemorySegment blocks;
        final MemorySegment states;
        final MemorySegment words;
        final MemorySegment light;
        final MemorySegment nibbles;
        /** The middle chunk's sections, while the block buffers describe its neighbourhood. */
        Object blocksOf;
        long statesLength;
        long wordsLength;

        Buffers(final int sections) {
            this.sections = sections;
            Arena arena = Arena.ofAuto();
            this.blocks = arena.allocate(9L * sections * ChunkLighter.BLOCK_INTS * Integer.BYTES, Long.BYTES);
            this.states = arena.allocate(9L * sections * MAX_PALETTE * Short.BYTES, Long.BYTES);
            this.words = arena.allocate(9L * sections * MAX_WORDS * Long.BYTES, Long.BYTES);
            this.light = arena.allocate(9L * (sections + 2) * Integer.BYTES, Long.BYTES);
            this.nibbles = arena.allocate(9L * (sections + 2) * NIBBLES, Long.BYTES);
        }
    }

    private static final ThreadLocal<Buffers> BUFFERS = new ThreadLocal<>();

    /** Whether to call {@link #light} at all. */
    public static boolean active() {
        return ENABLED && (lighter != null || pending != null) && ready();
    }

    public static boolean checking() {
        return CHECK;
    }

    /** Forgets the blocks read for the last chunk. Call when done with both kinds of light. */
    public static void done() {
        Buffers buffers = BUFFERS.get();
        if (buffers != null) {
            buffers.blocksOf = null;
        }
    }

    public static long begin() {
        return TIME ? System.nanoTime() : 0L;
    }

    public static void end(final long begun) {
        if (!TIME) {
            return;
        }
        NANOS.add(System.nanoTime() - begun);
        FILLS.increment();
        long n = FILLS.sum();
        if (n % 10000 == 0) {
            LOGGER.info("[VertexEngine] light: {} us per chunk and kind over {}, {} left to the server's engine",
                    NANOS.sum() / 1000 / Math.max(1, n), n, DECLINED.sum());
        }
    }

    /**
     * Lights the middle chunk of a 3x3 and raises its lit neighbours.
     *
     * @param sections each chunk's block sections, {@code null} for one that is not lit
     * @param nibbles  each chunk's light sections, {@code null} for one that is not lit
     * @return {@code false} if nothing was written and the server has to do it
     */
    public static boolean light(final boolean sky, final LevelChunkSection[][] sections, final SWMRNibbleArray[][] nibbles) {
        Buffers buffers = run(sky, sections, nibbles);
        if (buffers == null) {
            DECLINED.increment();
            return false;
        }
        int layers = sections[4].length + 2;
        for (int c = 0; c < 9; c++) {
            for (int s = 0; nibbles[c] != null && s < layers; s++) {
                int at = c * layers + s;
                switch (buffers.light.getAtIndex(ValueLayout.JAVA_INT, at)) {
                    case ChunkLighter.CHANGED -> nibbles[c][s].vertex$write(buffers.nibbles, (long) at * NIBBLES);
                    case ChunkLighter.FULL -> nibbles[c][s].setFull();
                    default -> { }
                }
            }
        }
        return true;
    }

    /** What {@link #light} would write, for {@link #compare}; {@code null} if it would decline. */
    public static byte[][] expect(final boolean sky, final LevelChunkSection[][] sections, final SWMRNibbleArray[][] nibbles) {
        Buffers buffers = run(sky, sections, nibbles);
        if (buffers == null) {
            DECLINED.increment();
            return null;
        }
        int layers = sections[4].length + 2;
        byte[][] out = new byte[9 * layers][];
        for (int at = 0; at < out.length; at++) {
            int code = buffers.light.getAtIndex(ValueLayout.JAVA_INT, at);
            if (code == ChunkLighter.FULL) {
                java.util.Arrays.fill(out[at] = new byte[NIBBLES], (byte) 0xFF);
            } else if (code == ChunkLighter.CHANGED || code == ChunkLighter.DATA) {
                out[at] = buffers.nibbles.asSlice((long) at * NIBBLES, NIBBLES).toArray(ValueLayout.JAVA_BYTE);
            } else if (code == ChunkLighter.DARK) {
                out[at] = new byte[NIBBLES];
            }
        }
        return out;
    }

    public static void compare(final boolean sky, final byte[][] expected, final SWMRNibbleArray[][] nibbles, final int chunkX, final int chunkZ) {
        CHECKED.increment();
        int layers = expected.length / 9;
        int wrong = 0;
        String first = null;
        for (int at = 0; at < expected.length; at++) {
            SWMRNibbleArray[] chunk = nibbles[at / layers];
            if (chunk == null || expected[at] == null) {
                continue;
            }
            for (int i = 0; i < 4096; i++) {
                int ours = expected[at][i >> 1] >> ((i & 1) << 2) & 15;
                int theirs = chunk[at % layers].getUpdating(i);
                if (ours != theirs) {
                    wrong++;
                    if (first == null) {
                        first = "chunk " + at / layers + " light section " + at % layers + " cell " + i + ": module " + ours + ", server " + theirs;
                    }
                }
            }
        }
        if (wrong > 0) {
            WRONG.increment();
            if (WRONG.sum() <= 40) {
                LOGGER.warn("[VertexEngine] {} light differs at {} cells around chunk {}, {}; first: {}", sky ? "sky" : "block", wrong, chunkX, chunkZ, first);
            }
        }
        if (CHECKED.sum() % 2000 == 0) {
            LOGGER.info("[VertexEngine] light check: {} fills, {} differ, {} declined", CHECKED.sum(), WRONG.sum(), DECLINED.sum());
        }
    }

    private static Buffers run(final boolean sky, final LevelChunkSection[][] sections, final SWMRNibbleArray[][] nibbles) {
        ChunkLighter module = lighter;
        int count = sections[4].length;
        Buffers buffers = BUFFERS.get();
        if (buffers == null || buffers.sections != count) {
            buffers = new Buffers(count);
            BUFFERS.set(buffers);
        }
        try {
            if (!readLight(buffers, sky, sections, nibbles)) {
                return null;
            }
            if (buffers.blocksOf != sections[4]) {
                buffers.blocksOf = null;
                readBlocks(buffers, sections);
                buffers.blocksOf = sections[4];
            }
            return module.light(sky ? ChunkLighter.KIND_SKY : ChunkLighter.KIND_BLOCK, count,
                    Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState()), buffers.blocks, buffers.states,
                    buffers.statesLength, buffers.words, buffers.wordsLength, buffers.light, buffers.nibbles) ? buffers : null;
        } catch (Throwable t) {
            if (FAILURES.getAndIncrement() % 1000 == 0) {
                LOGGER.error("[VertexEngine] a module failed to light a chunk; the server lights it instead", t);
            }
            return null;
        }
    }

    private static boolean readLight(final Buffers buffers, final boolean sky, final LevelChunkSection[][] sections, final SWMRNibbleArray[][] nibbles) {
        int layers = buffers.sections + 2;
        for (int c = 0; c < 9; c++) {
            int highest = layers - 1;
            if (sky && nibbles[c] != null) {
                // Above the highest block no light stored means daylight. Below it, it means
                // whatever the section above has, which the module does not work out.
                while (highest > 0 && (highest == layers - 1 || sections[c][highest - 1] == null || sections[c][highest - 1].hasOnlyAir())) {
                    highest--;
                }
            }
            for (int s = 0; s < layers; s++) {
                int at = c * layers + s;
                int code;
                if (nibbles[c] == null) {
                    code = ChunkLighter.UNLIT;
                } else {
                    SWMRNibbleArray nibble = nibbles[c][s];
                    if (nibble == null || nibble.isNullNibbleUpdating()) {
                        if (sky && s <= highest) {
                            return false;
                        }
                        code = ChunkLighter.ABSENT;
                    } else if (c == 4 || nibble.isUninitialisedUpdating()) {
                        code = ChunkLighter.DARK;
                    } else {
                        nibble.vertex$read(buffers.nibbles, (long) at * NIBBLES);
                        code = ChunkLighter.DATA;
                    }
                }
                buffers.light.setAtIndex(ValueLayout.JAVA_INT, at, code);
            }
        }
        return true;
    }

    private static void readBlocks(final Buffers buffers, final LevelChunkSection[][] sections) {
        int air = Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState());
        long states = 0;
        long words = 0;
        for (int c = 0; c < 9; c++) {
            for (int s = 0; s < buffers.sections; s++) {
                long at = (long) (c * buffers.sections + s) * ChunkLighter.BLOCK_INTS;
                LevelChunkSection section = sections[c] == null ? null : sections[c][s];
                int first = air;
                int length = 0;
                long from = 0;
                int bits = sections[c] == null ? -1 : 0;
                if (section != null && !section.hasOnlyAir()) {
                    PalettedContainer.Data<BlockState> data = section.getStates().data;
                    Palette<BlockState> palette = data.palette();
                    bits = data.storage().getBits();
                    if (bits == 0) {
                        first = Block.BLOCK_STATE_REGISTRY.getId(palette.valueFor(0));
                    } else {
                        if (!(palette instanceof net.minecraft.world.level.chunk.GlobalPalette)) {
                            length = palette.getSize();
                            for (int i = 0; i < length; i++) {
                                buffers.states.setAtIndex(ValueLayout.JAVA_SHORT, states + i, (short) Block.BLOCK_STATE_REGISTRY.getId(palette.valueFor(i)));
                            }
                        }
                        first = (int) states;
                        states += length;
                        long[] raw = data.storage().getRaw();
                        MemorySegment.copy(raw, 0, buffers.words, ValueLayout.JAVA_LONG, words * Long.BYTES, raw.length);
                        from = words;
                        words += raw.length;
                    }
                }
                buffers.blocks.setAtIndex(ValueLayout.JAVA_INT, at, first);
                buffers.blocks.setAtIndex(ValueLayout.JAVA_INT, at + 1, length);
                buffers.blocks.setAtIndex(ValueLayout.JAVA_INT, at + 2, (int) from);
                buffers.blocks.setAtIndex(ValueLayout.JAVA_INT, at + 3, bits);
            }
        }
        buffers.statesLength = states;
        buffers.wordsLength = words;
    }

    private static boolean ready() {
        if (lighter != null) {
            return true;
        }
        synchronized (VertexLight.class) {
            ChunkLighter module = pending;
            if (module == null) {
                return lighter != null;
            }
            pending = null;
            try (Arena arena = Arena.ofConfined()) {
                if (describeStates(module, arena)) {
                    lighter = module;
                    LOGGER.info("[VertexEngine] new chunks are lit by a module");
                    return true;
                }
                LOGGER.warn("[VertexEngine] the module's chunk lighter turned the block states down; the server lights chunks");
            } catch (Throwable t) {
                LOGGER.error("[VertexEngine] a module's chunk lighter failed to start; the server lights chunks", t);
            }
            return false;
        }
    }

    private static boolean describeStates(final ChunkLighter module, final Arena arena) {
        int count = Block.BLOCK_STATE_REGISTRY.size();
        MemorySegment states = arena.allocate((long) count * STATE_BYTES, Long.BYTES);
        Map<List<Long>, Integer> ids = new HashMap<>();
        List<List<Long>> masks = new ArrayList<>();
        for (long fill : new long[] {0L, -1L}) {
            List<Long> mask = List.of(fill, fill, fill, fill);
            ids.put(mask, masks.size());
            masks.add(mask);
        }
        for (int id = 0; id < count; id++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
            if (state == null) {
                continue;
            }
            long at = (long) id * STATE_BYTES;
            boolean shaped = state.canOcclude() && state.useShapeForLightOcclusion();
            states.set(ValueLayout.JAVA_BYTE, at, (byte) state.getLightEmission());
            states.set(ValueLayout.JAVA_BYTE, at + 1, (byte) state.getLightDampening());
            states.set(ValueLayout.JAVA_BYTE, at + 2, (byte) (shaped ? 1 : 0));
            for (Direction face : Direction.values()) {
                if (shaped) {
                    int mask = ids.computeIfAbsent(mask(state.getFaceOcclusionShape(face), face), key -> {
                        masks.add(key);
                        return masks.size() - 1;
                    });
                    states.set(ValueLayout.JAVA_SHORT, at + 4 + 2L * face.ordinal(), (short) mask);
                }
            }
        }
        MemorySegment bits = arena.allocate(masks.size() * 4L * Long.BYTES, Long.BYTES);
        for (int i = 0; i < masks.size() * 4; i++) {
            bits.setAtIndex(ValueLayout.JAVA_LONG, i, masks.get(i >> 2).get(i & 3));
        }
        return module.prepare(states, count, bits, masks.size());
    }

    /** The part of a face a shape covers: bit {@code u * 16 + v}, u and v the other two axes in x, y, z order. */
    private static List<Long> mask(final VoxelShape shape, final Direction face) {
        long[] bits = new long[4];
        int axis = face.getAxis().ordinal();
        int ua = axis == 0 ? 1 : 0;
        int va = axis == 2 ? 1 : 2;
        shape.forAllBoxes((x0, y0, z0, x1, y1, z1) -> {
            double[] low = {x0, y0, z0};
            double[] high = {x1, y1, z1};
            for (int u = (int) Math.rint(low[ua] * 16); u < Math.rint(high[ua] * 16); u++) {
                for (int v = (int) Math.rint(low[va] * 16); v < Math.rint(high[va] * 16); v++) {
                    bits[(u * 16 + v) >> 6] |= 1L << ((u * 16 + v) & 63);
                }
            }
        });
        return List.of(bits[0], bits[1], bits[2], bits[3]);
    }
}
