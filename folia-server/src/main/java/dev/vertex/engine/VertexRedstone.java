package dev.vertex.engine;

import dev.vertex.engine.api.RedstoneRules;
import io.papermc.paper.configuration.GlobalConfiguration;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;

/** Asked wherever Paper has redstone act differently from the official server. */
public final class VertexRedstone {

    private static final RedstoneRules PAPER = new RedstoneRules(false, false, false, false, false, false);
    /** Set once, before the first tick. */
    private static volatile RedstoneRules rules;

    private VertexRedstone() {
    }

    static synchronized void register(RedstoneRules registered) {
        if (rules != null) {
            throw new IllegalStateException("another module already sets the redstone rules");
        }
        rules = java.util.Objects.requireNonNull(registered);
    }

    private static RedstoneRules rules() {
        RedstoneRules set = rules;
        return set == null ? PAPER : set;
    }

    public static boolean pistonDuplication() {
        return rules().pistons() || GlobalConfiguration.get().unsupportedSettings.allowPistonDuplication;
    }

    public static boolean headlessPistons() {
        return rules().pistons() || GlobalConfiguration.get().unsupportedSettings.allowHeadlessPistons;
    }

    public static boolean blockBreaking() {
        return rules().blockBreaking() || GlobalConfiguration.get().unsupportedSettings.allowPermanentBlockBreakExploits;
    }

    public static boolean hooksWithoutBlock() {
        return rules().tripwire() || GlobalConfiguration.get().unsupportedSettings.skipTripwireHookPlacementValidation;
    }

    public static boolean hoppers() {
        return rules().hoppers();
    }

    public static boolean allTnt() {
        return rules().tnt();
    }

    public static boolean alwaysTicks(Entity entity) {
        return rules().entities() && (entity instanceof ItemEntity || entity instanceof AbstractMinecart);
    }
}
