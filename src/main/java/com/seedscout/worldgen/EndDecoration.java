package com.seedscout.worldgen;

import com.seedscout.SeedScoutClient;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * Replays End decoration (islands, End City pieces, return gateways, chorus) on top of noise terrain, in vanilla's
 * step order, so code that reads finished chunks (gateway exits) sees what the game would.
 */
final class EndDecoration {
    private static final int CAPACITY = 1024;
    private static final Map<String, Long> FAILURES = new ConcurrentHashMap<>();

    private record Decorated(Long2ObjectOpenHashMap<BlockState> writes, List<BlockPos> returns) {}

    /** A feature vanilla may run in some chunk, with its index in the step for the feature seed. */
    private record Planned(int index, PlacedFeature feature, boolean filtersBiome) {}

    private final long seed;
    private final FeatureFinder features;
    private final StructureReplay structures;
    private final TerrainSampler terrain;
    private final LevelHeightAccessor height;
    private final RegistryAccess registries;
    private final PlacedFeature returnFeature;
    private final int returnStep;
    private final List<List<Planned>> plan = new ArrayList<>();
    private final Map<Long, CompletableFuture<Decorated>> decorated = lru();
    private final Map<Long, CompletableFuture<List<BlockPos>>> upToReturns = lru();
    private final Map<Long, CompletableFuture<Long2ObjectOpenHashMap<BlockState>>> views = lru();

    EndDecoration(long seed, FeatureFinder features, StructureReplay structures, TerrainSampler terrain,
                  LevelHeightAccessor height, RegistryAccess registries, FeatureFinder.Entry returns) {
        this.seed = seed;
        this.features = features;
        this.structures = structures;
        this.terrain = terrain;
        this.height = height;
        this.registries = registries;
        this.returnFeature = returns == null ? null : returns.feature();
        this.returnStep = returns == null ? -1 : returns.step();
        Set<PlacedFeature> possible = featuresOf(features.generator().getBiomeSource().possibleBiomes());
        for (FeatureSorter.StepFeatureData step : features.steps()) {
            List<Planned> planned = new ArrayList<>();
            List<PlacedFeature> list = step.features();
            for (int index = 0; index < list.size(); index++) {
                PlacedFeature feature = list.get(index);
                if (!possible.contains(feature)) continue;
                planned.add(new Planned(index, feature, feature.placement().stream().anyMatch(BiomeFilter.class::isInstance)));
            }
            plan.add(planned);
        }
    }

    private static Set<PlacedFeature> featuresOf(Iterable<Holder<Biome>> biomes) {
        Set<PlacedFeature> out = new HashSet<>();
        for (Holder<Biome> biome : biomes) {
            for (var step : biome.value().getGenerationSettings().features()) {
                for (Holder<PlacedFeature> feature : step) out.add(feature.value());
            }
        }
        return out;
    }

    private static <V> Map<Long, V> lru() {
        return new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, V> eldest) {
                return size() > CAPACITY;
            }
        };
    }

    private static <V> V cached(Map<Long, CompletableFuture<V>> cache, long key, Supplier<V> compute) {
        CompletableFuture<V> future;
        boolean owner = false;
        synchronized (cache) {
            future = cache.get(key);
            if (future == null) {
                future = new CompletableFuture<>();
                cache.put(key, future);
                owner = true;
            }
        }
        if (owner) {
            try {
                future.complete(compute.get());
            } catch (RuntimeException | Error e) {
                synchronized (cache) {
                    cache.remove(key, future);
                }
                future.completeExceptionally(e);
                throw e;
            }
        }
        return future.join();
    }

    /** Return gateways placed by this chunk, at the height vanilla's heightmap gives after the earlier decoration. */
    List<BlockPos> returnGateways(int chunkX, int chunkZ) {
        if (returnFeature == null) return List.of();
        long key = ChunkPos.pack(chunkX, chunkZ);
        CompletableFuture<Decorated> full;
        synchronized (decorated) {
            full = decorated.get(key);
        }
        if (full != null && full.isDone() && !full.isCompletedExceptionally()) return full.join().returns();
        return cached(upToReturns, key, () -> decorate(chunkX, chunkZ, true).returns());
    }

    BlockState get(int x, int y, int z) {
        if (y < height.getMinY() || y > height.getMaxY()) return terrain.get(x, y, z);
        BlockState written = view(x >> 4, z >> 4).get(BlockPos.asLong(x, y, z));
        return written != null ? written : terrain.get(x, y, z);
    }

    boolean chunkEmpty(int chunkX, int chunkZ) {
        if (terrain.chunk(chunkX, chunkZ).getHighestFilledSectionIndex() != -1) return false;
        for (BlockState state : view(chunkX, chunkZ).values()) {
            if (!state.isAir()) return false;
        }
        return true;
    }

    /** Top block of the highest non-empty section, like ChunkAccess.getHighestSectionPosition() + 15. */
    int highestSectionTop(int chunkX, int chunkZ) {
        ProtoChunk chunk = terrain.chunk(chunkX, chunkZ);
        int top = chunk.getHighestFilledSectionIndex() == -1 ? height.getMinY() - 1 : chunk.getHighestSectionPosition() + 15;
        for (var entry : view(chunkX, chunkZ).long2ObjectEntrySet()) {
            if (entry.getValue().isAir()) continue;
            top = Math.max(top, (BlockPos.getY(entry.getLongKey()) & ~15) + 15);
        }
        return top;
    }

    private Long2ObjectOpenHashMap<BlockState> view(int chunkX, int chunkZ) {
        return cached(views, ChunkPos.pack(chunkX, chunkZ), () -> {
            Long2ObjectOpenHashMap<BlockState> merged = new Long2ObjectOpenHashMap<>();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dz != 0) collect(merged, chunkX + dx, chunkZ + dz, chunkX, chunkZ);
                }
            }
            collect(merged, chunkX, chunkZ, chunkX, chunkZ);
            return merged;
        });
    }

    private void collect(Long2ObjectOpenHashMap<BlockState> into, int fromX, int fromZ, int chunkX, int chunkZ) {
        Decorated done = cached(decorated, ChunkPos.pack(fromX, fromZ), () -> decorate(fromX, fromZ, false));
        for (var entry : done.writes().long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            if (BlockPos.getX(key) >> 4 == chunkX && BlockPos.getZ(key) >> 4 == chunkZ) into.put(key, entry.getValue());
        }
    }

    private Decorated decorate(int chunkX, int chunkZ, boolean stopAfterReturns) {
        Long2ObjectOpenHashMap<BlockState> writes = new Long2ObjectOpenHashMap<>();
        LongOpenHashSet columns = new LongOpenHashSet();
        List<BlockPos> returns = new ArrayList<>();
        TerrainSampler.Reader reader = terrain.reader();
        DungeonRoom.Blocks blocks = new DungeonRoom.Blocks() {
            @Override
            public BlockState get(int x, int y, int z) {
                BlockState written = writes.get(BlockPos.asLong(x, y, z));
                return written != null ? written : reader.get(x, y, z);
            }

            @Override
            public void set(int x, int y, int z, BlockState state) {
                if (y < height.getMinY() || y > height.getMaxY()) return;
                if (Math.abs((x >> 4) - chunkX) > 1 || Math.abs((z >> 4) - chunkZ) > 1) return;
                writes.put(BlockPos.asLong(x, y, z), state);
                columns.add(ChunkPos.pack(x, z));
            }

            @Override
            public int minY() {
                return height.getMinY();
            }
        };
        WorldGenLevel level = level(blocks, columns);
        WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decorationSeed = random.setDecorationSeed(seed, chunkX << 4, chunkZ << 4);
        Set<PlacedFeature> around = null;
        Map<Long, List<StructureStart>> starts = new HashMap<>();
        for (int step = 0; step < plan.size(); step++) {
            if (stopAfterReturns && step > returnStep) break;
            if (structures != null && structures.placesIn(step)) structures.placeStep(starts, blocks, random, chunkX, chunkZ, step);
            for (Planned planned : plan.get(step)) {
                PlacedFeature feature = planned.feature();
                if (!planned.filtersBiome()) {
                    if (around == null) around = featuresAround(chunkX, chunkZ);
                    if (!around.contains(feature)) continue;
                }
                random.setFeatureSeed(decorationSeed, planned.index(), step);
                boolean isReturn = feature == returnFeature;
                try {
                    features.walk(feature, level, random, chunkX, chunkZ, pos -> {
                        if (feature.feature().value().place(level, features.generator(), random, pos) && isReturn) {
                            returns.add(pos.immutable());
                        }
                    });
                } catch (UnsupportedOperationException e) {
                    String method = String.valueOf(e.getMessage());
                    if (FAILURES.merge(method, 1L, Long::sum) == 1L) {
                        SeedScoutClient.LOGGER.warn("End decoration replay: the proxy level has no {}, so a feature is cut short", method);
                    }
                }
            }
        }
        return new Decorated(writes, List.copyOf(returns));
    }

    /** Features of every biome in the 3x3 chunks around, which vanilla requires for features with no biome filter. */
    private Set<PlacedFeature> featuresAround(int chunkX, int chunkZ) {
        Set<Holder<Biome>> biomes = new HashSet<>();
        int minQuartY = QuartPos.fromBlock(height.getMinY());
        int maxQuartY = QuartPos.fromBlock(height.getMaxY());
        for (int qx = QuartPos.fromSection(chunkX - 1); qx < QuartPos.fromSection(chunkX + 2); qx++) {
            for (int qz = QuartPos.fromSection(chunkZ - 1); qz < QuartPos.fromSection(chunkZ + 2); qz++) {
                for (int qy = minQuartY; qy <= maxQuartY; qy++) {
                    biomes.add(features.noiseBiome(qx, qy, qz));
                }
            }
        }
        return featuresOf(biomes);
    }

    private int heightAt(DungeonRoom.Blocks blocks, LongOpenHashSet columns, Heightmap.Types type, int x, int z) {
        // An untouched column is still bare noise terrain, which the generator answers without building the chunk.
        if (!columns.contains(ChunkPos.pack(x, z))) return features.baseHeight(type, x, z);
        Predicate<BlockState> opaque = type.isOpaque();
        for (int y = height.getMaxY(); y >= height.getMinY(); y--) {
            if (opaque.test(blocks.get(x, y, z))) return y + 1;
        }
        return height.getMinY();
    }

    private WorldGenLevel level(DungeonRoom.Blocks blocks, LongOpenHashSet columns) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "getBlockState" -> {
                BlockPos p = (BlockPos) args[0];
                yield blocks.get(p.getX(), p.getY(), p.getZ());
            }
            case "getFluidState" -> {
                BlockPos p = (BlockPos) args[0];
                yield blocks.get(p.getX(), p.getY(), p.getZ()).getFluidState();
            }
            case "setBlock" -> {
                BlockPos p = (BlockPos) args[0];
                blocks.set(p.getX(), p.getY(), p.getZ(), (BlockState) args[1]);
                yield true;
            }
            case "isStateAtPosition" -> {
                BlockPos p = (BlockPos) args[0];
                @SuppressWarnings("unchecked")
                Predicate<BlockState> test = (Predicate<BlockState>) args[1];
                yield test.test(blocks.get(p.getX(), p.getY(), p.getZ()));
            }
            case "getBlockEntity" -> args.length == 1 ? null : Optional.empty();
            case "scheduleTick", "blockUpdated", "updateNeighborsAt" -> null;
            case "addFreshEntity" -> false;
            case "getBiome" -> features.biome((BlockPos) args[0]);
            case "getHeight" -> {
                if (args == null) yield height.getHeight();
                if (args.length != 3 || !(args[0] instanceof Heightmap.Types type)) throw new UnsupportedOperationException("getHeight");
                yield heightAt(blocks, columns, type, (Integer) args[1], (Integer) args[2]);
            }
            case "getMinY" -> height.getMinY();
            case "getMaxY" -> height.getMaxY();
            case "getSeed" -> seed;
            case "registryAccess" -> registries;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            case "toString" -> "SeedScoutEndLevel";
            default -> {
                if (method.isDefault()) yield InvocationHandler.invokeDefault(proxy, method, args);
                throw new UnsupportedOperationException(method.getName());
            }
        };
        return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[]{WorldGenLevel.class}, handler);
    }
}
