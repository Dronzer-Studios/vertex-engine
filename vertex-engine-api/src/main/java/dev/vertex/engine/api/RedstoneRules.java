package dev.vertex.engine.api;

/**
 * Where redstone goes by the rules of the official server again, instead of those Paper changed.
 * Everything not named here is as the official server does it already, or cannot be: a region never
 * reaches into land that another region ticks or that is not loaded.
 *
 * @param pistons        blocks keep their place in the world until a piston has moved all of them, so that what
 *                       depends on it works, such as duplicating TNT, rails and carpets. Pistons can lose their heads
 * @param blockBreaking  pistons and explosions can break bedrock and other blocks that players cannot
 * @param tripwire       a tripwire hook that is gone already is still set, which string duplicators need
 * @param hoppers        a hopper that could not pass on an item tries again in the next tick
 * @param tnt            any amount of primed TNT ticks at once
 * @param entities       items and minecarts tick at any distance from players
 * @since 0.7.0
 */
public record RedstoneRules(boolean pistons, boolean blockBreaking, boolean tripwire, boolean hoppers, boolean tnt, boolean entities) {
}
