package dev.vertex.engine.api;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * Keeps the server's region data (blocks, entities and points of interest) in place of its own
 * {@code .mca} files.
 *
 * <p>The engine marks every folder a store has written to with the id of the module it belongs to.
 * A server that finds a mark without that module refuses to open the folder, since it would see
 * no chunks there and generate all of them again.
 *
 * @since 0.4.0
 */
public interface RegionStore {

    /**
     * Opens a region of 32x32 chunks. The engine holds at most one open {@link Region} for each.
     *
     * @param folder the folder the server would keep its own file in, which may not exist yet
     * @param create whether to open a region that has no data yet
     * @param sync   whether a write must have reached the disk when it returns
     * @return {@code null} when there is no data and {@code create} is {@code false}
     */
    Region open(Path folder, int regionX, int regionZ, boolean create, boolean sync) throws IOException;

    /**
     * One region. Chunks are numbered {@code z * 32 + x} within it and their data is uncompressed
     * NBT. Any thread may call any method at any time.
     */
    interface Region extends AutoCloseable {

        boolean has(int chunk);

        /** The chunk's data, which the caller may keep, or {@code null} when it has none. */
        ByteBuffer read(int chunk) throws IOException;

        /** Replaces the chunk's data. When this throws, the data from before is still there. */
        void write(int chunk, ByteBuffer nbt) throws IOException;

        void clear(int chunk) throws IOException;

        /** Returns once everything written so far has reached the disk. */
        void flush() throws IOException;

        @Override
        void close() throws IOException;
    }
}
