package dev.vertex.engine.api;

import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;

/**
 * Terrain generation supplied by a module, replacing the server's noise pass for one chunk.
 *
 * <p>This is the noise stage only. Surface rules, carvers and features still run afterwards as
 * separate chunk statuses, on top of whatever the module wrote -- a module that already applies
 * its own surface pass will double-apply until those stages are hookable too.
 *
 * <p>Called on a worldgen thread. An implementation must write only through the supplied
 * {@link ChunkTarget} -- reaching for any other chunk crosses a region boundary, which the
 * server does not permit off the owning thread.
 */
public interface ChunkGenerationHook {

    HookResult generate(ChunkRequest request, ChunkTarget target);

    /**
     * Offers the chunk for generation elsewhere, off the calling thread. Returns {@code null} to
     * have {@link #generate} called for it instead. Otherwise the future must complete, on any
     * thread, and the target must not be written after it has.
     *
     * @since 0.3.0
     */
    default CompletableFuture<HookResult> generateAsync(ChunkRequest request, ChunkTarget target) {
        return null;
    }

    /**
     * The height of this module's terrain at one column, before the chunk there exists: one above
     * the highest block that stops the search. Structures are placed by it. Empty leaves the answer
     * to the server, which works it out from vanilla's noise.
     *
     * @param solidOnly whether only solid ground stops the search, not fluid as well
     * @since 0.3.0
     */
    default OptionalInt baseHeight(String dimensionId, long seed, int x, int z, boolean solidOnly) {
        return OptionalInt.empty();
    }
}
