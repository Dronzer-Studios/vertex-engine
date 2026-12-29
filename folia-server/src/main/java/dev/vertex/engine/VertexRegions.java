package dev.vertex.engine;

import dev.vertex.engine.api.RegionStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The registered {@link RegionStore}, and the marks that keep its folders from being opened without it. */
public final class VertexRegions {

    /** Holds the id of the module a folder's regions belong to. */
    public static final String MARK = "vertex-region-store";

    private static final Set<Path> MARKED = ConcurrentHashMap.newKeySet();

    private static volatile RegionStore store;
    private static volatile String owner;

    private VertexRegions() {
    }

    static synchronized void register(String module, RegionStore registered) {
        if (store != null) {
            throw new IllegalStateException("region storage is already registered by " + owner);
        }
        owner = module;
        store = registered;
    }

    public static boolean active() {
        return store != null;
    }

    /** Throws when {@code folder} holds regions that the server, as it is set up now, would not see. */
    public static void check(Path folder) {
        Path mark = folder.resolve(MARK);
        if (!Files.exists(mark)) {
            return;
        }
        String module;
        try {
            module = Files.readString(mark).trim();
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + mark, e);
        }
        if (!module.equals(owner)) {
            throw new IllegalStateException(folder + " is stored by the module '" + module + "', which is not running. "
                    + "Put its jar back in vertex/modules, or convert the world back with it first. "
                    + "Starting without it would generate every chunk again.");
        }
    }

    public static RegionStore.Region open(Path folder, int regionX, int regionZ, boolean create, boolean sync)
            throws IOException {
        return store.open(folder, regionX, regionZ, create, sync);
    }

    /** Marks {@code folder} as the store's. Has to be on disk before the first write to it. */
    public static void mark(Path folder) throws IOException {
        if (MARKED.contains(folder)) {
            return;
        }
        Files.createDirectories(folder);
        Files.write(folder.resolve(MARK), (owner + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
        MARKED.add(folder);
    }
}
