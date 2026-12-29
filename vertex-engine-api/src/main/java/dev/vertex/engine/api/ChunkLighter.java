package dev.vertex.engine.api;

import java.lang.foreign.MemorySegment;

/**
 * Computes the light of new chunks for the server's light engine.
 *
 * <p>Everything passes through off-heap buffers, laid out for a native implementation to read in
 * place. A chunk's neighbourhood is its 3x3 of chunks, at {@code z * 3 + x}; a chunk has
 * {@code sections} block sections and two more light sections, one at each end. The server falls
 * back to its own engine whenever {@link #light} returns {@code false}.
 *
 * @since 0.3.0
 */
public interface ChunkLighter {

    int KIND_BLOCK = 0;
    int KIND_SKY = 1;

    /** Ints per block section in {@code blocks}. */
    int BLOCK_INTS = 4;

    /** Light section codes, in and out. */
    int UNLIT = -1;
    int ABSENT = 0;
    int DARK = 1;
    int DATA = 2;
    int CHANGED = 3;
    int FULL = 4;

    /**
     * Called once before the first {@link #light}, with what every block state does to light.
     *
     * @param states 16 bytes per state id: emission, dampening, whether its shape matters, 0, then
     *               six shorts naming the mask of each face (down, up, north, south, west, east)
     * @param masks  four longs per 16x16 face; mask 0 is empty and mask 1 is full
     * @return whether this lighter can be used
     */
    boolean prepare(MemorySegment states, int stateCount, MemorySegment masks, int maskCount);

    /**
     * Lights the middle chunk and raises its lit neighbours.
     *
     * @param blocks  per chunk and section: the state of a uniform section or the offset of its
     *                palette in {@code states}; the palette's length, 0 when cells hold state ids;
     *                the offset of its first word in {@code words}; bits per cell, 0 when uniform
     *                and -1 throughout a chunk that is not there
     * @param light   per chunk and light section, one of the codes above; those that changed come
     *                back as {@link #CHANGED} or {@link #FULL}
     * @param nibbles 2048 bytes per chunk and light section
     * @return {@code false} when the server has to light this chunk itself
     */
    boolean light(int kind, int sections, int air, MemorySegment blocks, MemorySegment states, long statesLength,
                  MemorySegment words, long wordsLength, MemorySegment light, MemorySegment nibbles);
}
