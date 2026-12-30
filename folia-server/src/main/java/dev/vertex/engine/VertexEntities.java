package dev.vertex.engine;

import com.mojang.logging.LogUtils;
import dev.vertex.engine.api.EntityLimits;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Lets a module save time on entities in regions that fall behind. What it decided is kept with the
 * region; nothing is saved without a module, or in a region it returned no limits for.
 */
public final class VertexEntities {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int ASK_EVERY = 20;
    /** Blocks a tick, squared. Anything faster is seen to move, and would be seen to stop and start. */
    private static final double MAX_SPEED = 0.01 * 0.01;

    private static volatile @Nullable EntityLimits module;

    /** How many ticks a mob near players takes part in one of, by region, with when that was decided. */
    private static final Map<Long, long[]> SAVING = new ConcurrentHashMap<>();

    private VertexEntities() {
    }

    static synchronized void register(final EntityLimits limits) {
        if (module != null) {
            throw new IllegalStateException("entity limits are already registered by another module");
        }
        module = limits;
    }

    /** Once a tick for each region of each world. */
    public static void beforeTick(final ServerLevel level, final RegionizedWorldData data) {
        final EntityLimits module = VertexEntities.module;
        if (module == null || RegionizedServer.getCurrentTick() % ASK_EVERY != 0) {
            return;
        }
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region = TickRegionScheduler.getCurrentRegion();
        if (region == null) {
            return;
        }
        final double millis = region.getData().getRegionSchedulingHandle().getTickReport5s(System.nanoTime()).timePerTickData().segmentAll().average() / 1.0E6;
        try {
            final EntityLimits.Load load = new EntityLimits.Load(level.dimension().identifier().toString(), millis, data.getLocalPlayers().size(), data.vertex$tickingEntities());
            data.vertexLimits = module.decide(load, data.vertexLimits);
            data.vertexHelpers = module.helpers(load);
            if (data.vertexLimits == null) {
                SAVING.remove(region.id);
            } else {
                SAVING.put(region.id, new long[] {data.vertexLimits.every(), System.nanoTime()});
            }
        } catch (final Throwable e) {
            LOGGER.error("[VertexEngine] a module failed to decide on entity limits; there are none from now on", e);
            data.vertexLimits = null;
            data.vertexHelpers = 0;
            VertexEntities.module = null;
        }
    }

    /** Whether an entity that would tick now sits this tick out. */
    public static boolean skips(final Entity entity, final RegionizedWorldData data) {
        final EntityLimits.Limits limits = data.vertexLimits;
        if (limits == null || !(entity instanceof final Mob mob)) {
            return false;
        }
        if (VertexEntities.module == null) {
            return false;
        }
        final int turn = (int)Math.floorMod(RegionizedServer.getCurrentTick() + entity.getId(), (long)Integer.MAX_VALUE);
        final boolean mayWait = turn % limits.every() != 0;
        final boolean farMayWait = turn % limits.farEvery() != 0;
        if (!mayWait && !farMayWait || !calm(mob)) {
            return false;
        }
        double nearest = Double.MAX_VALUE;
        for (final ServerPlayer player : data.getLocalPlayers()) {
            if (!player.isSpectator()) {
                nearest = Math.min(nearest, player.distanceToSqr(entity));
            }
        }
        if (nearest < limits.near() * limits.near()) {
            return false;
        }
        final boolean skips = nearest < limits.far() * limits.far() ? mayWait : farMayWait;
        if (skips) {
            VertexStats.MOB_TICKS_SAVED.increment();
        }
        return skips;
    }

    /** 1 for a region where every mob ticks as always, otherwise how many ticks one near players waits for its turn. */
    static int savingOf(final long region) {
        final long[] saving = SAVING.get(region);
        if (saving == null) {
            return 1;
        }
        if (System.nanoTime() - saving[1] > 60_000_000_000L) {
            SAVING.remove(region, saving); // Merged into another, or unloaded.
            return 1;
        }
        return (int)saving[0];
    }

    private static boolean calm(final Mob mob) {
        return mob.onGround() && mob.hurtTime == 0 && mob.isAlive() && mob.getTarget() == null && mob.getRemainingFireTicks() <= 0
            && !mob.isInWater() && !mob.isInLava() && !mob.isVehicle() && !mob.isPassenger() && !mob.isLeashed() && mob.portalProcess == null
            && !mob.isNoAi() && mob.tickCount > 100 && mob.getNavigation().isDone() && mob.getDeltaMovement().horizontalDistanceSqr() < MAX_SPEED;
    }

    private static EntityLimits.@Nullable Limits of(final Level level) {
        return module == null || !(level instanceof final ServerLevel server) ? null : server.getCurrentWorldData().vertexLimits;
    }

    /** How far a dropped item looks for others. */
    public static double itemReach(final Level level, final double usual) {
        final EntityLimits.Limits limits = of(level);
        return limits == null ? usual : Math.max(usual, limits.itemReach());
    }

    public static double orbReach(final Level level, final double usual) {
        final EntityLimits.Limits limits = of(level);
        return limits == null ? usual : Math.max(usual, limits.orbReach());
    }
}
