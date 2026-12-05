package com.seedscout.worldgen;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** Dev-only check of gateway predictions against vanilla's own exit search and real generated return gateways. */
public final class EndGatewayAudit {
    private EndGatewayAudit() {}

    public record Report(int exits, int exitMatches, int realReturns, int returnMatches, int falseReturns, List<String> lines) {}

    public static Report run(MinecraftServer server, int centerChunkX, int centerChunkZ, int radiusChunks) {
        ServerLevel end = server.getLevel(Level.END);
        if (end == null) throw new IllegalStateException("No End level");
        SeedWorld world = SeedWorld.fromServer(server, Dimension.END);
        List<String> lines = new ArrayList<>();

        List<BlockPos> gateways = EndGatewayFinder.gateways(end.getSeed());
        Method find;
        try {
            find = TheEndGatewayBlockEntity.class.getDeclaredMethod("findOrCreateValidTeleportPos", ServerLevel.class, BlockPos.class);
            find.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Vanilla gateway search not found", e);
        }
        int exitMatches = 0;
        for (int i = 0; i < gateways.size(); i++) {
            BlockPos real;
            try {
                real = ((BlockPos) find.invoke(null, end, gateways.get(i))).above(EndGatewayFinder.EXIT_ABOVE);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Vanilla gateway search failed", e);
            }
            BlockPos predicted = world.gatewayExit(i);
            boolean match = real.equals(predicted);
            if (match) exitMatches++;
            lines.add("exit #" + i + " gateway=" + gateways.get(i).toShortString() + " real=" + real.toShortString()
                    + " predicted=" + predicted.toShortString() + (match ? "" : "  MISMATCH"));
        }

        Set<BlockPos> real = new HashSet<>();
        Set<BlockPos> predicted = new HashSet<>();
        for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
            for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
                LevelChunk chunk = (LevelChunk) end.getChunk(centerChunkX + dx, centerChunkZ + dz, ChunkStatus.FULL, true);
                real.addAll(gatewayBlocks(chunk));
                for (FeatureFinder.FeatureHit hit : world.featuresInChunk(EndGatewayFinder.GATEWAY, centerChunkX + dx, centerChunkZ + dz)) {
                    if (hit.featureId().equals(EndGatewayFinder.RETURN)) predicted.add(new BlockPos(hit.blockX(), hit.blockY(), hit.blockZ()));
                }
            }
        }
        int returnMatches = 0;
        for (BlockPos pos : real) {
            boolean match = predicted.contains(pos);
            if (match) returnMatches++;
            else lines.add("return real=" + pos.toShortString() + "  MISSED");
        }
        int falseReturns = 0;
        for (BlockPos pos : predicted) {
            if (!real.contains(pos)) {
                falseReturns++;
                lines.add("return predicted=" + pos.toShortString() + "  NOT REAL");
            }
        }
        compareBlocksNearCity(end, world, lines);
        return new Report(gateways.size(), exitMatches, real.size(), returnMatches, falseReturns, lines);
    }

    /** Block-by-block check of the replayed decoration (End City pieces included) against real chunks. */
    private static void compareBlocksNearCity(ServerLevel end, SeedWorld world, List<String> lines) {
        EndDecoration decoration = world.gatewayFinder().decoration();
        if (decoration == null) {
            lines.add("blocks: no decoration replay");
            return;
        }
        List<StructureHit> cities = world.findStructures(world.structure(Identifier.withDefaultNamespace("end_city")),
                new ChunkPos(100, 0), 200, 1);
        if (cities.isEmpty()) {
            lines.add("blocks: no End City found");
            return;
        }
        ChunkPos center = cities.get(0).chunk();
        long blocks = 0;
        long wrong = 0;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                LevelChunk chunk = (LevelChunk) end.getChunk(center.x() + dx, center.z() + dz, ChunkStatus.FULL, true);
                int minX = chunk.getPos().getMinBlockX();
                int minZ = chunk.getPos().getMinBlockZ();
                int chunkWrong = 0;
                for (int y = end.getMinY(); y <= end.getMaxY(); y++) {
                    for (int x = minX; x < minX + 16; x++) {
                        for (int z = minZ; z < minZ + 16; z++) {
                            BlockState realState = chunk.getBlockState(new BlockPos(x, y, z));
                            BlockState predicted = decoration.get(x, y, z);
                            blocks++;
                            if (realState.getBlock() != predicted.getBlock()) {
                                wrong++;
                                if (chunkWrong++ < 3) {
                                    lines.add("blocks: " + x + "," + y + "," + z + " real=" + realState.getBlock() + " predicted=" + predicted.getBlock());
                                }
                            }
                        }
                    }
                }
            }
        }
        lines.add("blocks: End City at chunk " + center + ", 7x7 chunks, wrong=" + wrong + " of " + blocks);
    }

    private static List<BlockPos> gatewayBlocks(LevelChunk chunk) {
        List<BlockPos> found = new ArrayList<>();
        LevelChunkSection[] sections = chunk.getSections();
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            if (section.hasOnlyAir() || !section.maybeHas(state -> state.is(Blocks.END_GATEWAY))) continue;
            int baseY = chunk.getMinY() + (i << 4);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (section.getBlockState(x, y, z).is(Blocks.END_GATEWAY)) found.add(new BlockPos(minX + x, baseY + y, minZ + z));
                    }
                }
            }
        }
        return found;
    }
}
