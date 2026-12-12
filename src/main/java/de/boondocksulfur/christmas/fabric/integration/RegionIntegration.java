package de.boondocksulfur.christmas.fabric.integration;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import eu.pb4.common.protection.api.CommonProtection;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Claim and protection mods: every mod that supports the Common Protection API (Flan, Get Off
 * My Lawn, ...) plus Open Parties and Claims through its own API.
 *
 * <ul>
 *   <li>Spawns of gifts, decorations and mobs: not inside claims unless {@code regionIntegration.allowInClaims}</li>
 *   <li>Mischief (stealing, pranks) and crop growing: never inside claims</li>
 *   <li>Biome changes: claimed chunks stay unchanged with {@code biome.exclude.claims}</li>
 * </ul>
 */
public final class RegionIntegration {

    private final ChristmasSeasonMod mod;
    private final boolean opac;

    public RegionIntegration(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.opac = FabricLoader.getInstance().isModLoaded("openpartiesandclaims");
    }

    private boolean enabled() {
        return mod.config().getBoolean("regionIntegration.enabled", true);
    }

    /** True if gifts, decorations and mobs may spawn here. */
    public boolean canSpawnAt(ServerLevel level, BlockPos pos) {
        if (!enabled() || mod.config().getBoolean("regionIntegration.allowInClaims", false)) return true;
        boolean blocked = isClaimed(level, pos);
        if (blocked) mod.debug("Spawn blocked by a claim at " + pos.toShortString());
        return !blocked;
    }

    /** Stealing, pranks and crop growing never happen inside claims. */
    public boolean isMischiefProtected(ServerLevel level, BlockPos pos) {
        return enabled() && isClaimed(level, pos);
    }

    /** True if any part of the chunk is claimed ({@code biome.exclude.claims}). */
    public boolean isChunkClaimed(ServerLevel level, int chunkX, int chunkZ) {
        if (!enabled()) return false;
        AABB box = new AABB(chunkX << 4, level.getMinY(), chunkZ << 4, (chunkX << 4) + 16, level.getMaxY() + 1, (chunkZ << 4) + 16);
        return safe(() -> CommonProtection.isAreaProtected(level, box)) || (opac && safe(() -> OpacBridge.isChunkClaimed(level, chunkX, chunkZ)));
    }

    private boolean isClaimed(ServerLevel level, BlockPos pos) {
        return safe(() -> CommonProtection.isProtected(level, pos)) || (opac && safe(() -> OpacBridge.isClaimed(level, pos)));
    }

    /** A failing protection mod must not break the event; the position then counts as protected. */
    private boolean safe(BooleanSupplier check) {
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError e) {
            mod.debug("Protection check failed: " + e);
            return true;
        }
    }

    /** Detected protection mods for {@code /xmas status}. */
    public String status() {
        if (!enabled()) return "off";
        List<String> found = new ArrayList<>();
        for (Identifier id : CommonProtection.getProviderIds()) found.add(id.getNamespace());
        if (opac) found.add("openpartiesandclaims");
        return found.isEmpty() ? "-" : String.join(", ", found);
    }
}
