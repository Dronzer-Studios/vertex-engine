package dev.vertex.engine.api;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** What a module is handed at enable time. The engine's own internals stay out of reach. */
public interface ModuleContext {

    /**
     * Registers the chunk-generation hook and the stages it takes over from the server. One
     * module owns terrain: a second registration is refused rather than silently overriding the
     * first, since which one won would otherwise depend on module load order.
     *
     * @param stages every stage the hook's output already includes. {@link ChunkStage#NOISE} is
     *               implied and may be omitted. Naming a stage the module does not actually
     *               produce leaves that stage missing from the world -- the server will not run
     *               its own.
     */
    void registerChunkGeneration(ChunkGenerationHook hook, Set<ChunkStage> stages);

    /**
     * Registers what lights new chunks. A second registration is refused.
     *
     * @since 0.3.0
     */
    void registerChunkLighter(ChunkLighter lighter);

    /**
     * Registers what keeps region data. A second registration is refused.
     *
     * @since 0.4.0
     */
    void registerRegionStore(RegionStore store);

    /**
     * Registers what finds paths for walking mobs. A second registration is refused.
     *
     * @since 0.5.0
     */
    void registerPathSearch(PathSearch search);

    /**
     * Registers what decides how much regions save on entities. A second registration is refused.
     *
     * @since 0.5.0
     */
    void registerEntityLimits(EntityLimits limits);

    /**
     * Registers where redstone goes by the official server's rules. A second registration is refused.
     *
     * @since 0.7.0
     */
    void registerRedstoneRules(RedstoneRules rules);

    /**
     * Registers what works out the power of redstone dust. A second registration is refused.
     *
     * @since 0.8.0
     */
    void registerDustSearch(DustSearch search);

    /**
     * Registers numbers the engine puts into {@code vertex/stats.json} once a second, for dashboards.
     * Totals since the start are best for counts and times: the reader makes rates of them.
     *
     * @param stats called on a thread of the engine's own; has to be quick and safe from any thread
     * @since 0.6.0
     */
    void registerStats(Supplier<? extends Map<String, ? extends Number>> stats);

    /** {@code vertex/<id>/}, created on demand, for this module's config and data. */
    Path dataDirectory();
}
