package dev.vertex.engine;

import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.ChunkRequest;
import dev.vertex.engine.api.ChunkStage;
import dev.vertex.engine.api.HookResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.slf4j.Logger;

import java.util.EnumSet;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

/**
 * The single call site the fork patches into upstream worldgen.
 *
 * <p>Kept out of {@code ChunkStatusTasks} so the patch against Minecraft's own source stays a
 * three-line early return: everything that could need changing lives here, in the fork's own
 * source tree, where it does not have to be rebased against Mojang.
 */
public final class VertexChunkBridge {

    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Primed after a module writes terrain. These two are what the noise stage normally leaves
     * behind, and surface rules, carvers and structure placement all read them -- a chunk whose
     * blocks came from a module but whose heightmaps did not would put structures at whatever
     * height vanilla last believed in.
     */
    private static final EnumSet<Heightmap.Types> WORLDGEN_HEIGHTMAPS =
            EnumSet.of(Heightmap.Types.OCEAN_FLOOR_WG, Heightmap.Types.WORLD_SURFACE_WG);

    private VertexChunkBridge() {
    }

    /**
     * Offers one chunk to the registered module.
     *
     * <p>Called from the {@code BIOMES} status, not {@code NOISE}. That is deliberate and is the
     * point of the whole arrangement: the server runs {@code BIOMES} before {@code NOISE}, and a
     * multi-noise module resolves biomes and terrain in a single pass. Hooking the later stage
     * would mean the server had already paid for a full {@code createBiomes} pass -- recomputing
     * exactly the climate samples the module was about to produce -- before the module ran at
     * all. Generating at the earliest stage that needs the data, and letting every later stage
     * read what was produced, removes that duplicate outright.
     *
     * @return {@code true} when the module generated it and the server must skip its own biome
     *         pass; {@code false} in every other case, including every failure
     */
    public static boolean generateChunk(final ServerLevel level, final ChunkGenerator generator,
                                        final ChunkAccess chunk) {
        VertexEngine engine = VertexEngine.get();
        if (!generates(engine, generator)) {
            return false;
        }
        ChunkRequest request = request(level, chunk);

        HookResult result;
        try {
            result = engine.generateChunk(request, new ChunkAccessTarget(chunk, level.registryAccess()));
        } catch (Throwable t) {
            // engine.generateChunk already catches what the module throws; this catches a
            // failure in the write itself, which would otherwise take the worldgen thread -- and
            // on Folia the whole region -- down with it.
            LOGGER.error("[VertexEngine] writing chunk (" + request.chunkX() + ", " + request.chunkZ()
                    + ") failed -- falling back to vanilla", t);
            return false;
        }
        if (result.status() != HookResult.Status.SUCCESS) {
            return false;
        }

        finish(chunk);
        return true;
    }

    /**
     * Offers one chunk to the module for generation off this thread. {@code null} when it did not
     * take it; otherwise completes with whether it generated the chunk, never exceptionally.
     */
    public static CompletableFuture<Boolean> generateChunkElsewhere(final ServerLevel level, final ChunkGenerator generator,
                                                                    final ChunkAccess chunk) {
        VertexEngine engine = VertexEngine.get();
        if (!generates(engine, generator)) {
            return null;
        }
        CompletableFuture<HookResult> result;
        try {
            result = engine.chunkHook().generateAsync(request(level, chunk), new ChunkAccessTarget(chunk, level.registryAccess()));
        } catch (Throwable t) {
            LOGGER.error("[VertexEngine] offering chunk " + chunk.getPos() + " for generation elsewhere failed", t);
            return null;
        }
        if (result == null) {
            return null;
        }
        return result.handle((done, error) -> {
            if (error == null && done.status() == HookResult.Status.SUCCESS) {
                finish(chunk);
                return true;
            }
            if (error != null) {
                LOGGER.error("[VertexEngine] generating chunk " + chunk.getPos() + " elsewhere failed -- falling back to vanilla", error);
            }
            return false;
        });
    }

    /**
     * Where the module's terrain is at one column, or empty to work it out from vanilla's noise.
     * Asking the module is cheaper, and is right where its terrain is not quite vanilla's.
     */
    public static OptionalInt baseHeight(final ServerLevel level, final int x, final int z, final Heightmap.Types type) {
        VertexEngine engine = VertexEngine.get();
        if (engine == null || !engine.hasChunkGeneration()) {
            return OptionalInt.empty();
        }
        boolean solidOnly = type == Heightmap.Types.OCEAN_FLOOR_WG || type == Heightmap.Types.OCEAN_FLOOR;
        try {
            return engine.chunkHook().baseHeight(level.dimension().identifier().toString(), level.getSeed(), x, z, solidOnly);
        } catch (Throwable t) {
            LOGGER.error("[VertexEngine] module threw answering a height at " + x + ", " + z, t);
            return OptionalInt.empty();
        }
    }

    private static final LongAdder HEIGHTS = new LongAdder();
    private static final LongAdder WRONG_HEIGHTS = new LongAdder();

    /** For {@code -Dvertex.heights.check=true}: counts where the module and vanilla's noise disagree. */
    public static void checkHeight(final int module, final int vanilla, final int x, final int z, final Heightmap.Types type) {
        HEIGHTS.increment();
        if (module != vanilla) {
            WRONG_HEIGHTS.increment();
            if (WRONG_HEIGHTS.sum() <= 20) {
                LOGGER.warn("[VertexEngine] {} height at {}, {}: module {}, vanilla {}", type, x, z, module, vanilla);
            }
        }
        if (HEIGHTS.sum() % 100 == 0) {
            LOGGER.info("[VertexEngine] height check: {} asked, {} differ", HEIGHTS.sum(), WRONG_HEIGHTS.sum());
        }
    }

    // Flat and debug worlds are not noise terrain and a module has nothing to say about them;
    // superflat in particular would silently become whatever the module generates.
    private static boolean generates(final VertexEngine engine, final ChunkGenerator generator) {
        return engine != null && engine.hasChunkGeneration() && generator instanceof NoiseBasedChunkGenerator;
    }

    private static ChunkRequest request(final ServerLevel level, final ChunkAccess chunk) {
        return new ChunkRequest(level.dimension().identifier().toString(), level.getSeed(), chunk.getPos().x(), chunk.getPos().z());
    }

    private static void finish(final ChunkAccess chunk) {
        chunk.vertexGeneratedTerrain = true;
        Heightmap.primeHeightmaps(chunk, WORLDGEN_HEIGHTMAPS);
    }

    /**
     * Whether the server must skip its own noise pass for this chunk.
     *
     * <p>Always true for a chunk the module generated: producing terrain is what the hook is for,
     * and {@link ChunkStage#NOISE} is owned unconditionally. The chunk-level check still matters,
     * because a chunk that fell back must still get vanilla noise.
     */
    public static boolean skipNoise(final ServerLevel level, final ChunkGenerator generator,
                                    final ChunkAccess chunk) {
        // An unfinished chunk is saved with the flag, so one unloaded and read back before NOISE
        // still has it. A chunk saved by an older build does not, and would get vanilla noise,
        // surface and carvers on top: generate it again, which is deterministic.
        if (!chunk.vertexGeneratedTerrain) {
            generateChunk(level, generator, chunk);
        }
        return ownsStageFor(chunk, ChunkStage.NOISE);
    }

    /**
     * Whether the server must skip its own surface pass for this chunk.
     *
     * <p>Both conditions matter. The module has to have said it produces surfaces at all, and
     * this particular chunk has to be one it generated -- a chunk that fell back is vanilla noise
     * and needs vanilla's surface rules, or it stays bare stone to the sky.
     */
    public static boolean skipSurface(final ChunkAccess chunk) {
        return ownsStageFor(chunk, ChunkStage.SURFACE);
    }

    /**
     * Whether the server must skip its own feature placement for this chunk: the module already
     * decorated it. Structures are placed regardless; only the per-step feature loop is skipped.
     */
    public static boolean skipFeatures(final ServerLevel level, final ChunkGenerator generator,
                                       final ChunkAccess chunk) {
        // As in skipNoise: a chunk an older build saved lacks the flag, and running vanilla features over terrain the
        // module already decorated would place everything twice. Nothing writes this chunk
        // between the module's write and here (the server's noise, surface and carver passes
        // are skipped, and structures only write the chunk being decorated), so regenerating
        // reproduces exactly what was there.
        VertexEngine engine = VertexEngine.get();
        if (!chunk.vertexGeneratedTerrain && engine != null && engine.ownsStage(ChunkStage.FEATURES)) {
            generateChunk(level, generator, chunk);
        }
        return ownsStageFor(chunk, ChunkStage.FEATURES);
    }

    /** Whether the server must skip its own carvers for this chunk. See {@link #skipSurface}. */
    public static boolean skipCarvers(final ChunkAccess chunk) {
        return ownsStageFor(chunk, ChunkStage.CARVERS);
    }

    /**
     * Whether the server must skip its own {@code createBiomes} pass for this chunk.
     *
     * <p>Same two conditions as {@link #skipSurface}: the module must own the stage, and this
     * chunk must be one it actually generated. A chunk that fell back to vanilla terrain has
     * only its default biome grid, so vanilla has to fill it or the chunk comes out all plains.
     */
    public static boolean skipBiomes(final ChunkAccess chunk) {
        return ownsStageFor(chunk, ChunkStage.BIOMES);
    }

    private static boolean ownsStageFor(final ChunkAccess chunk, final ChunkStage stage) {
        if (!chunk.vertexGeneratedTerrain) {
            return false;
        }
        VertexEngine engine = VertexEngine.get();
        return engine != null && engine.ownsStage(stage);
    }
}
