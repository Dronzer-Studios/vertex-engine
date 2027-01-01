package dev.vertex.engine.api;

/**
 * Works out the power of redstone dust in place of the server, in the same order.
 *
 * <p>When the power of one piece of dust changes, the server tells the blocks around it, and finishes all that
 * follows from one update before the next. The module does that by itself until a block that is not dust has to
 * be told. Then it answers, the engine writes the dust so far into the world and tells the block, and the module
 * goes on. Positions are longs as the server packs them: x in the upper 26 bits, then z in 26, then y in 12.
 *
 * @since 0.8.0
 */
public interface DustSearch {

    /** Set for dust. */
    int WIRE = 1;
    /** Dust the server has to look after: it has no ground, or is not connected as it should be. */
    int ODD = 2;
    /** Power from other blocks can change here without a block changing. */
    int UNSTEADY = 4;

    /** Dust that is to work out its power. */
    int TELL_WIRE = 0;
    /** Dust that is told that the shape of a block beside it changed. */
    int SHAPE_WIRE = 1;
    /** Another block that reacts to an update. */
    int TELL_BLOCK = 2;
    /** Another block that reacts to the shape of the blocks beside it. */
    int SHAPE_BLOCK = 3;

    /** All updates are done. */
    int DONE = 0;
    /** Tell the block at {@code at}. */
    int TELL = 1;
    /** Tell the block at {@code at} that the block in {@code direction} has another shape. */
    int SHAPE = 2;
    /** The dust an update came for is the server's to look after. */
    int NOT_OURS = 3;

    /** One for each region; called by one thread at a time, and from within its own {@link World} never. */
    Worker worker(World world);

    interface Worker {

        /**
         * An update came for the dust at {@code pos}. May be called while earlier work waits for an answer.
         *
         * @param tick    another number in every tick of the region
         * @param changed address of {@code count} pairs of longs: a position where a block changed since the last
         *                call, other than by this module, and 1 if only the power it gives changed, or 0
         * @return {@link #DONE} and the like
         */
        int start(long pos, long tick, long changed, int count);

        /** Goes on after a block was told, until the work above {@code depth} is done. */
        int goOn(int depth, long changed, int count);

        /** How much work is open. */
        int depth();

        /** Gives up the work above {@code depth}. */
        void cut(int depth);

        /** Forgets all it knows of the world. No work is open. */
        void forget();

        /**
         * Address of the last answer, always the same: longs {@code at} and {@code from}, the dust that changed, ints
         * {@code direction} and the power {@code from} got, then the address and the number of pairs of longs that
         * hold a position of dust and the power to write there, before anything else is done.
         */
        long answer();
    }

    interface World {

        /**
         * What is at a position. Right until a block at most 2 steps away changes.
         *
         * @return address of longs: {@link #WIRE} and the like with the power from bit 8 and the power it gets from
         *         other blocks from bit 16, the number of pieces of dust it takes power from, the number of
         *         updates it sends, the positions of the former, and for each of the latter in ascending order its
         *         position, then its place among all updates, {@link #TELL_WIRE} and the like from bit 8, and the
         *         direction of the dust from bit 16. Overwritten by the next call
         */
        long place(long pos);

        /** The power dust at a position gets from other blocks. */
        int signal(long pos);

        /** Whether this region ticks all land around a chunk. */
        boolean ticks(int chunkX, int chunkZ);
    }
}
