package dev.vertex.engine.api;

/**
 * Decides how much a region saves on its entities.
 *
 * <p>The engine asks about once a second for each region of each world, on that region's thread.
 *
 * @since 0.5.0
 */
public interface EntityLimits {

    /**
     * @param before what this returned for the region last time; {@code null} for a new region
     * @return {@code null} to save nothing
     */
    Limits decide(Load load, Limits before);

    /**
     * How many more threads may help the region find places for mobs to spawn and work out what players
     * are told about entities. What spawns, and how much, is the same with any number.
     *
     * @since 0.6.0
     */
    default int helpers(Load load) {
        return 0;
    }

    /**
     * @param tickMillis how long the region's ticks took over the last five seconds, on average
     * @param players    players in the region
     * @param entities   entities in the region that tick
     */
    record Load(String world, double tickMillis, int players, int entities) {
    }

    /**
     * Mobs closer to a player than {@code near} blocks tick as always. Those up to {@code far} do so
     * every {@code every} ticks, those beyond every {@code farEvery}, and stand still in between. Mobs
     * that walk, fall, swim, burn, are hurt, have a target, are led or carry someone are left alone.
     *
     * @param state     for the module's own use, to find again in {@code before}
     * @param itemReach how far a dropped item looks for others to merge with, in blocks
     * @param orbReach  the same for experience, which then merges whatever its group; 0 to change nothing
     */
    record Limits(int state, double near, double far, int every, int farEvery, double itemReach, double orbReach) {
    }
}
