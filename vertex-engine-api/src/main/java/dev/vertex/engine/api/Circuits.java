package dev.vertex.engine.api;

/**
 * Runs redstone in place of the server, in the same order.
 *
 * <p>The module keeps the queue of block updates of each region and the rules for the blocks it knows, and reads the
 * blocks from memory the engine keeps up to date. What the world has to show of it, it writes to a list, which the
 * engine carries out before it answers any question that may depend on it, and when a call returns.
 *
 * <p>Blocks and block states are the server's numbers for them. Positions are longs as the server packs them: x in
 * the upper 26 bits, then z in 26, then y in 12. Directions are down, up, north, south, west, east from 0. Addresses
 * are of native memory.
 *
 * @since 0.8.0
 */
public interface Circuits {

    // What the list asks for. An entry has three longs: this from bit 0, flags from bit 8, a state from bit 24 and a
    // number from bit 40; a position; and one more number.
    /** Write the state, and nothing that follows from it. */
    int SET = 1;
    /** Write what a comparator gives: the number. */
    int COMPARATOR = 2;
    /** Play a sound of the state: the number is one of those below. */
    int SOUND = 3;
    int GAME_EVENT = 4;
    int LEVEL_EVENT = 5;
    int WATER_TICK = 6;
    /** More updates followed from one than the server allows, and the rest is left out. */
    int TOO_MANY = 7;
    /**
     * Make the block entity of a moving block. The state is the one that moves; the last long has the way the piston
     * faces, from bit 3 whether it extends, and from bit 4 whether this is its head or base.
     */
    int MOVING = 8;
    /** Send players the block as it is. */
    int RESEND = 9;
    /** Have a tripwire hook be heard: the number is one of those below. */
    int HOOK = 10;

    int SOUND_BULB = 1;
    /** Of a door, trapdoor or gate; the last long of the entry says whether it opens. */
    int SOUND_DOOR = 2;
    int SOUND_PISTON_OUT = 3;
    int SOUND_PISTON_IN = 4;

    int HOOK_ON = 1;
    int HOOK_OFF = 2;
    int HOOK_ATTACH = 3;
    int HOOK_DETACH = 4;

    int EVENT_OPEN = 1;
    int EVENT_CLOSE = 2;
    int EVENT_NOTE = 3;
    int EVENT_ACTIVATE = 4;
    int EVENT_DEACTIVATE = 5;
    int EVENT_DESTROY = 6;

    // Flags of the desk.
    /** A plugin listens to {@code BlockRedstoneEvent}. */
    int REDSTONE_EVENT = 1;
    /** A plugin listens to {@code BlockPhysicsEvent}. */
    int PHYSICS_EVENT = 2;
    /** The server records changes instead of making them: leave all blocks to it. */
    int SERVER_ONLY = 4;
    int NO_NOTE_BLOCKS = 16;
    /** A plugin listens to a {@code BlockPistonEvent}. */
    int PISTON_EVENT = 32;
    /** Pistons duplicate blocks as on the official server. */
    int DUPLICATE = 64;
    /** Pistons may remove what players cannot. */
    int BREAK_BLOCKS = 128;
    /** The server is set to leave string alone: leave hooks to it. */
    int NO_TRIPWIRE = 256;
    /** A hook is written back even if it is not there any more, as on the official server. */
    int HOOKS_ANYWHERE = 512;

    /** Given to {@link World#neighborChanged} if there is no event to call. */
    long NO_EVENT = Long.MIN_VALUE;

    /**
     * Describes the blocks, once and before anything else.
     *
     * @param states   four longs for each state; the layout is in the engine's {@code VertexStates}
     * @param defaults for each block its number and that of its first state, as ints
     * @param voidAir  the state outside of the world's height
     */
    void start(long states, int count, long defaults, int blocks, int voidAir);

    /** Whether the module decides which ticks run when. */
    boolean runsTicks();

    Region region(World world, int minY, int height, int mostUpdates);

    /** The redstone of one region. Only the thread that ticks it calls. Exceptions of {@link World} come out of these. */
    interface Region {

        /**
         * Memory both sides use. Longs: the region's redstone time, flags in the first half and nothing in the
         * other, whether the engine holds back an exception, the address and the length of the list, and the address,
         * room and length of the list of blocks that changed, where each has a position, then the state before and
         * from bit 16 the one after. If a comparator gives something else now, both are the same, bit 32 is set, and what
         * it gives is from bit 33. Last, as ints, the world border: the first x inside, the first beyond, and the same for z; and the
         * address of a long that counts the ticks scheduled in the world, which other threads count on as well. Who has gone through a list sets its length to 0.
         */
        long desk();

        /** Makes more room for blocks that changed. */
        void grow();

        /** The region has other land from now on. All addresses it knows may go. */
        void forget();

        /** The chunk goes, and with it the addresses in it. */
        void dropChunk(int x, int z);

        void tell(long pos, int source);

        void tellAs(long pos, int state, int source, boolean moved);

        /** @param skip a direction, or 6 */
        void tellAround(long pos, int source, int skip);

        void tellShape(int direction, long pos, long from, int fromState, int flags, int limit);

        /** Runs the tick of a block, or returns false if the server has to. */
        boolean tick(long pos, int state);

        /** Runs all ticks that are due, but at most so many, and returns how many that were. */
        int runTicks(long time, int most);

        /** The engine lends the ticks of a chunk from now on. They follow one by one. */
        void openTicks(int x, int z);

        /** Adds a tick in a chunk whose ticks are lent, unless the block has one. */
        void addTick(long pos, int block, long at, int priority, long order);

        /** As {@link World#hasTick}, for the chunks whose ticks are lent. */
        boolean hasTick(long pos, int block, boolean thisTick);

        /**
         * Writes the first tick of a chunk to {@code into} and forgets it: its position, block, time, priority and
         * order. Returns false once there is none, and from then on the engine has the chunk again.
         */
        boolean giveTick(int x, int z, long into);

        /**
         * Works out a tripwire hook and what it holds, or returns false if the server has to.
         *
         * @param gone        the hook is being removed
         * @param tells       tell the blocks around it
         * @param source      how far from the hook string changed, or -1
         * @param sourceState what is taken to be there
         */
        boolean hook(long pos, int state, boolean gone, boolean tells, int source, int sourceState);

        /** Runs a block event. Answers with whether players are to be told, or {@link #LEFT} if the server has to run it. */
        int blockEvent(long pos, int state, int a, int b);

        int LEFT = 2;

        /**
         * A moving block arrived, and its block entity is gone. Returns false if the server has to do the rest.
         *
         * @param cut    before its time
         * @param source it is the head or the base of the piston
         */
        boolean arrive(long pos, int state, boolean cut, boolean source);

        /** A torch went out, at a position and a redstone time. */
        void addToggle(long pos, long when);

        /** Writes the first torch that went out to {@code into} and forgets it, or returns false if there is none. */
        boolean takeToggle(long into);
    }

    /** One region as the module sees it. Exceptions in these are the engine's to keep until the module returns. */
    interface World {

        /** Address of 4096 states of two bytes, x first, then z, then y. 0 if the region has no such land. */
        long section(int x, int y, int z);

        int state(long pos);

        /** Whether updates get to a position. */
        boolean reaches(long pos);

        /** Whether updates get to all positions in a chunk and the eight around it. */
        boolean inland(int x, int z);

        /** @param eventFrom from where the update comes, if {@code BlockPhysicsEvent} is to be called, or {@link #NO_EVENT} */
        void neighborChanged(long pos, int state, int source, boolean moved, long eventFrom);

        void shapeChanged(int direction, long pos, long from, int fromState, int flags, int limit);

        boolean setBlock(long pos, int state, int flags, int limit);

        void destroyBlock(long pos, boolean drop, int limit);

        int signal(long pos, int direction, boolean direct);

        boolean conducts(long pos);

        /** @param support 0 for the whole face, 1 for its middle, 2 for its rim */
        boolean sturdy(long pos, int direction, int support);

        /** What a comparator reads from a block. */
        int analog(long pos, int direction);

        /** What a comparator reads from an item frame, or -1 if there is none. */
        int frame(long pos, int direction);

        /** What a comparator gives. */
        int comparator(long pos);

        int redstoneEvent(long pos, int old, int current);

        boolean physicsEvent(long pos, int state, long from);

        void schedule(long pos, int block, int delay, int priority);

        boolean hasTick(long pos, int block, boolean thisTick);

        /** Lends the ticks of a chunk, or returns false if they are not the region's to lend. */
        boolean lendTicks(int x, int z);

        /** Whether the blocks in a chunk tick. */
        boolean ticksAt(int x, int z);

        /** Runs the tick of a block the module has no rules for, if the block is still there. */
        void tickBlock(long pos, int block);

        /** Between ticks, at times: lets the server do other work that cannot wait. */
        void betweenTicks();

        void pushEvent(long pos, int block, int a, int b);

        /** What a block becomes beside what is next to it in a direction. */
        int shapeOf(long pos, int state, int direction);

        void removeBlock(long pos);

        /** Tells those around a block that is gone, as the block does itself. */
        void removed(long pos, int state);

        void dropResources(long pos, int state, long piston);

        /** Whether a moving block is being pushed, and not for long enough to arrive if the piston goes back now. */
        boolean justPushed(long pos);

        /**
         * Has a moving block arrive at once, and returns whether there was one.
         *
         * @param only only if it is pushed in this direction; -1 for any
         */
        boolean finishMoving(long pos, int only);

        /**
         * Returns false if a plugin cancelled it.
         *
         * @param positions address of the blocks' positions, first those that move, then those that break
         */
        boolean pistonEvent(long pos, int direction, boolean extend, long positions, int count, int moved);
    }
}
