package dev.vertex.engine.api;

/**
 * Finds paths for walking mobs in place of the server's own search.
 *
 * <p>The engine asks only for mobs that use the plain walking rules, and does the rest itself:
 * where the search starts, and everything a module says it can not answer. The answer has to be
 * the path the server would have found.
 *
 * @since 0.5.0
 */
public interface PathSearch {

    /** Set for water. */
    int WATER = 1;
    /** A whole block of collision. */
    int FULL = 2;
    /** Neither whole nor nothing, or not the same for every mob: ask {@link World#collides}. */
    int PARTIAL = 4;
    /** Its collision reaches into the blocks beside it: ask {@link World#collides} there too. */
    int LARGE = 8;
    /** Its height is not the same everywhere: ask {@link World#top}. */
    int MOVING = 16;
    /** Changes what the ground beside it is: water, lava, fire and what hurts to touch. */
    int NEARBY = 32;

    /** Something to search with. Each is used by one thread. */
    Worker worker();

    interface Worker {

        /**
         * What the bytes in sections stand for, at most 256 things. Called before the first search and
         * again when it changes.
         *
         * @param kinds places in the server's {@code PathType}
         * @param flags {@link #WATER} and the like
         * @param tops  where the collision ends, from the bottom of the block
         */
        void blocks(byte[] kinds, byte[] flags, double[] tops);

        /** Puts the path into the query. Returns {@code false} when it can not tell. */
        boolean search(Query query, World world);
    }

    /** What has to be looked up in the server while a search runs. */
    interface World {

        /**
         * The address of a section's 4096 bytes, in the order y, z, x, and after them, as an {@code int},
         * how many of its blocks are {@link #NEARBY}. They stay as they are for the length of the search.
         * 0 when the chunk is not loaded.
         *
         * @param index counted from the bottom of the world
         */
        long section(int chunkX, int index, int chunkZ);

        boolean collides(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

        double top(int x, int y, int z);
    }

    /** One search and its answer. Reused from one search to the next. */
    final class Query {

        /** The chunks that may be looked at. */
        public int chunkX, chunkZ, chunksX, chunksZ;
        public int minY, sections;

        public double x, y, z;
        public double minBoxX, minBoxY, minBoxZ, maxBoxX, maxBoxY, maxBoxZ;
        /** The mob's block, and its size in blocks. */
        public int blockX, blockY, blockZ;
        public int sizeX, sizeY, sizeZ;
        public float width, height, upStep;
        public int maxFall;
        public boolean passesDoors, opensDoors, floats, walksOverFences;

        /** What each kind of ground costs this mob, and any other. */
        public float[] malus, defaultMalus;

        public int startX, startY, startZ, startKind;
        public float startMalus;

        /** Three numbers for each target. */
        public int[] targets;
        public int targetCount;
        public float maxLength;
        public int reach, maxVisited;

        /** The answer: how many nodes the path has, or 0 when there is none. */
        public int nodes;
        public int target;
        public boolean reached;
        /** x, y, z, kind and closed for each node. */
        public int[] nodeInts = new int[5 * 64];
        /** g, h, f, walked distance and malus for each node. */
        public float[] nodeFloats = new float[5 * 64];

        /** Makes room for a path of {@code count} nodes. */
        public void path(final int count) {
            this.nodes = count;
            if (this.nodeInts.length < 5 * count) {
                this.nodeInts = new int[5 * count * 2];
                this.nodeFloats = new float[5 * count * 2];
            }
        }
    }
}
