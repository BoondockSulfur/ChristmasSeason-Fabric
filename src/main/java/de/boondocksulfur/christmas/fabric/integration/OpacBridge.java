package de.boondocksulfur.christmas.fabric.integration;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import xaero.pac.common.server.api.OpenPACServerAPI;

/** Open Parties and Claims; only loaded when the mod is installed. */
final class OpacBridge {

    private OpacBridge() {
    }

    static boolean isClaimed(ServerLevel level, BlockPos pos) {
        return OpenPACServerAPI.get(level.getServer()).getServerClaimsManager().get(level.dimension().identifier(), pos) != null;
    }

    static boolean isChunkClaimed(ServerLevel level, int chunkX, int chunkZ) {
        return OpenPACServerAPI.get(level.getServer()).getServerClaimsManager().get(level.dimension().identifier(), chunkX, chunkZ) != null;
    }
}
