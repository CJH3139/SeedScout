package com.seedscout.worldgen;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.Util;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public final class EndGatewayFinder {
    public static final Identifier GATEWAY = Identifier.fromNamespaceAndPath("seedscout", "end_gateway");
    public static final Identifier EXIT = Identifier.fromNamespaceAndPath("seedscout", "end_gateway_exit");
    public static final Identifier RETURN = Identifier.withDefaultNamespace("end_gateway_return");
    public static final List<Identifier> IDS = List.of(GATEWAY);

    static final int COUNT = 20;
    static final int RING_RADIUS = 96;
    static final int GATEWAY_Y = 75;
    static final int EXIT_ABOVE = 10;
    private static final int EXIT_DISTANCE = 1024;
    private static final int STEP = 16;
    private static final int STEPS = 16;
    private static final int TALLEST_RADIUS = 16;
    private static final int CORRIDOR = 64;
    private static final double REACH = STEP * (STEPS + 1) + CORRIDOR + 16;

    private final TerrainSampler terrain;
    private final FeatureFinder features;
    private final FeatureFinder.Entry returns;
    private final EndDecoration decoration;
    private final List<BlockPos> gateways;
    private final Vec3[] directions = new Vec3[COUNT];
    private final AtomicReferenceArray<CompletableFuture<BlockPos>> exits = new AtomicReferenceArray<>(COUNT);
    private final AtomicBoolean warmed = new AtomicBoolean();

    EndGatewayFinder(long seed, TerrainSampler terrain, FeatureFinder features, StructureReplay cities,
                     LevelHeightAccessor height, RegistryAccess registries) {
        this.terrain = terrain;
        this.features = features;
        this.returns = features.resolve(RETURN);
        this.decoration = new EndDecoration(seed, features, cities, terrain, height, registries, returns);
        this.gateways = gateways(seed);
        for (int i = 0; i < COUNT; i++) {
            directions[i] = new Vec3(gateways.get(i).getX(), 0.0, gateways.get(i).getZ()).normalize();
        }
    }

    /** On the first gateway query, starts every exit in the background so later probes rarely wait on one. */
    private void warmUp() {
        if (!warmed.compareAndSet(false, true)) return;
        for (int i = 0; i < COUNT; i++) {
            int index = i;
            CompletableFuture.runAsync(() -> exit(index));
        }
    }

    EndDecoration decoration() {
        return decoration;
    }

    public static boolean isGateway(Identifier id) {
        return GATEWAY.equals(id);
    }

    static List<BlockPos> gateways(long seed) {
        ObjectArrayList<Integer> order = new ObjectArrayList<>();
        for (int i = 0; i < COUNT; i++) order.add(i);
        Util.shuffle(order, RandomSource.createThreadLocalInstance(seed));
        List<BlockPos> out = new ArrayList<>(COUNT);
        for (int k = order.size() - 1; k >= 0; k--) {
            double angle = 2.0 * (-Math.PI + (Math.PI / 20) * order.get(k));
            out.add(new BlockPos(Mth.floor(RING_RADIUS * Math.cos(angle)), GATEWAY_Y, Mth.floor(RING_RADIUS * Math.sin(angle))));
        }
        return List.copyOf(out);
    }

    public List<BlockPos> gateways() {
        return gateways;
    }

    public List<FeatureFinder.FeatureHit> inChunk(int chunkX, int chunkZ) {
        warmUp();
        int minX = chunkX << 4;
        int minZ = chunkZ << 4;
        List<FeatureFinder.FeatureHit> hits = new ArrayList<>(1);
        for (int i = 0; i < COUNT; i++) {
            if (inBox(gateways.get(i), minX, minZ, minX + 15, minZ + 15)) hits.add(hit(GATEWAY, gateways.get(i)));
            if (!exitPathCrosses(i, minX, minZ, minX + 15, minZ + 15)) continue;
            BlockPos exit = exit(i);
            if (inBox(exit, minX, minZ, minX + 15, minZ + 15)) hits.add(hit(EXIT, exit));
        }
        hits.addAll(returnsInChunk(chunkX, chunkZ));
        return hits;
    }

    private List<FeatureFinder.FeatureHit> returnsInChunk(int chunkX, int chunkZ) {
        if (returns == null || !features.couldPlace(returns, chunkX, chunkZ)) return List.of();
        List<FeatureFinder.FeatureHit> hits = new ArrayList<>(1);
        for (BlockPos pos : decoration.returnGateways(chunkX, chunkZ)) hits.add(hit(RETURN, pos));
        return hits;
    }

    public List<FeatureFinder.FeatureHit> find(int centerChunkX, int centerChunkZ, int radiusChunks,
                                               BooleanSupplier cancelled, RingSearch.Progress progress) {
        warmUp();
        int minX = (centerChunkX - radiusChunks) << 4;
        int minZ = (centerChunkZ - radiusChunks) << 4;
        int maxX = ((centerChunkX + radiusChunks) << 4) + 15;
        int maxZ = ((centerChunkZ + radiusChunks) << 4) + 15;
        List<CompletableFuture<BlockPos>> pending = new ArrayList<>();
        List<FeatureFinder.FeatureHit> hits = new ArrayList<>();
        for (int i = 0; i < COUNT; i++) {
            if (inBox(gateways.get(i), minX, minZ, maxX, maxZ)) hits.add(hit(GATEWAY, gateways.get(i)));
            if (!exitPathCrosses(i, minX, minZ, maxX, maxZ)) continue;
            int index = i;
            pending.add(CompletableFuture.supplyAsync(() -> cancelled.getAsBoolean() ? null : exit(index)));
        }
        hits.addAll(scanReturns(centerChunkX, centerChunkZ, radiusChunks, cancelled, progress));
        for (CompletableFuture<BlockPos> future : pending) {
            BlockPos exit = future.join();
            if (exit != null && inBox(exit, minX, minZ, maxX, maxZ)) hits.add(hit(EXIT, exit));
        }
        return hits;
    }

    private static boolean inBox(BlockPos pos, int minX, int minZ, int maxX, int maxZ) {
        return pos.getX() >= minX && pos.getX() <= maxX && pos.getZ() >= minZ && pos.getZ() <= maxZ;
    }

    private List<FeatureFinder.FeatureHit> scanReturns(int centerChunkX, int centerChunkZ, int radiusChunks,
                                                       BooleanSupplier cancelled, RingSearch.Progress progress) {
        if (returns == null) return List.of();
        int side = 2 * radiusChunks + 1;
        int total = (int) Math.min((long) side * side, Integer.MAX_VALUE);
        AtomicInteger scanned = new AtomicInteger();
        return IntStream.rangeClosed(-radiusChunks, radiusChunks).parallel()
                .mapToObj(dx -> {
                    if (cancelled.getAsBoolean()) return List.<FeatureFinder.FeatureHit>of();
                    List<FeatureFinder.FeatureHit> row = new ArrayList<>();
                    for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
                        row.addAll(returnsInChunk(centerChunkX + dx, centerChunkZ + dz));
                    }
                    progress.update(scanned.addAndGet(side), total);
                    return row;
                })
                .flatMap(List::stream)
                .toList();
    }

    /** Whether gateway {@code index}'s exit can land in the block box: the exit search stays in a corridor along its ray. */
    private boolean exitPathCrosses(int index, int minX, int minZ, int maxX, int maxZ) {
        Vec3 dir = directions[index];
        double lowX = Double.MAX_VALUE;
        double lowZ = Double.MAX_VALUE;
        double highX = -Double.MAX_VALUE;
        double highZ = -Double.MAX_VALUE;
        for (double along : new double[]{EXIT_DISTANCE - REACH, EXIT_DISTANCE + REACH}) {
            for (double across : new double[]{-CORRIDOR - 16, CORRIDOR + 16}) {
                double x = dir.x * along + dir.z * across;
                double z = dir.z * along - dir.x * across;
                lowX = Math.min(lowX, x);
                lowZ = Math.min(lowZ, z);
                highX = Math.max(highX, x);
                highZ = Math.max(highZ, z);
            }
        }
        return highX >= minX && lowX <= maxX + 1 && highZ >= minZ && lowZ <= maxZ + 1;
    }

    private static FeatureFinder.FeatureHit hit(Identifier id, BlockPos pos) {
        return new FeatureFinder.FeatureHit(id, pos.getX(), pos.getY(), pos.getZ());
    }

    public BlockPos exit(int index) {
        while (true) {
            CompletableFuture<BlockPos> future = exits.get(index);
            if (future != null) return future.join();
            CompletableFuture<BlockPos> created = new CompletableFuture<>();
            if (!exits.compareAndSet(index, null, created)) continue;
            try {
                created.complete(computeExit(directions[index]));
            } catch (RuntimeException | Error e) {
                exits.compareAndSet(index, created, null);
                created.completeExceptionally(e);
                throw e;
            }
            return created.join();
        }
    }

    private BlockPos computeExit(Vec3 dir) {
        Vec3 pos = dir.scale(EXIT_DISTANCE);
        for (int limit = STEPS; !isChunkEmpty(pos) && limit-- > 0; pos = pos.add(dir.scale(-STEP))) {}
        for (int limit = STEPS; isChunkEmpty(pos) && limit-- > 0; pos = pos.add(dir.scale(STEP))) {}
        int chunkX = Mth.floor(pos.x / 16.0);
        int chunkZ = Mth.floor(pos.z / 16.0);
        int top = decoration.highestSectionTop(chunkX, chunkZ);
        // Vanilla keeps the reused cursor from betweenClosed instead of a copy, so whenever any spot qualifies the
        // "closest" spawn it returns is wherever the cursor stopped: the last position iterated, the chunk's top corner.
        BlockPos spawn = hasSpawn(chunkX, chunkZ, top) ? new BlockPos((chunkX << 4) + 15, Math.max(top, 30), (chunkZ << 4) + 15)
                : BlockPos.containing(pos.x + 0.5, GATEWAY_Y, pos.z + 0.5);
        return tallestBlock(spawn).above(EXIT_ABOVE);
    }

    private boolean isChunkEmpty(Vec3 pos) {
        return decoration.chunkEmpty(Mth.floor(pos.x / 16.0), Mth.floor(pos.z / 16.0));
    }

    /** Vanilla's spawn test: end stone with two non-full blocks above, from y 30 to the top of the highest section. */
    private boolean hasSpawn(int chunkX, int chunkZ, int maxY) {
        int minX = chunkX << 4;
        int minZ = chunkZ << 4;
        for (BlockPos pos : BlockPos.betweenClosed(new BlockPos(minX, 30, minZ), new BlockPos(minX + 15, maxY, minZ + 15))) {
            if (decoration.get(pos.getX(), pos.getY(), pos.getZ()).is(Blocks.END_STONE)
                    && !full(decoration.get(pos.getX(), pos.getY() + 1, pos.getZ()))
                    && !full(decoration.get(pos.getX(), pos.getY() + 2, pos.getZ()))) {
                return true;
            }
        }
        return false;
    }

    private BlockPos tallestBlock(BlockPos around) {
        int minY = terrain.minY();
        int maxY = terrain.maxY();
        BlockPos tallest = null;
        for (int dx = -TALLEST_RADIUS; dx <= TALLEST_RADIUS; dx++) {
            for (int dz = -TALLEST_RADIUS; dz <= TALLEST_RADIUS; dz++) {
                int x = around.getX() + dx;
                int z = around.getZ() + dz;
                for (int y = maxY; y > (tallest == null ? minY : tallest.getY()); y--) {
                    if (full(decoration.get(x, y, z))) {
                        tallest = new BlockPos(x, y, z);
                        break;
                    }
                }
            }
        }
        return tallest == null ? around : tallest;
    }

    private static boolean full(BlockState state) {
        return state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }
}
