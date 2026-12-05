package com.seedscout.worldgen;

import com.seedscout.compat.Compat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;

final class TerrainSampler {
    private static final int CAPACITY = 256;
    private static final BlockState ABOVE = Blocks.AIR.defaultBlockState();
    private static final BlockState BELOW = Blocks.BEDROCK.defaultBlockState();

    private final NoiseBasedChunkGenerator generator;
    private final RandomState randomState;
    private final HolderLookup.Provider lookup;
    private final LevelHeightAccessor height;
    private final long seed;
    private final AtomicInteger built = new AtomicInteger();
    private final Map<Long, CompletableFuture<ProtoChunk>> chunks = new LinkedHashMap<>(CAPACITY, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, CompletableFuture<ProtoChunk>> eldest) {
            return size() > CAPACITY;
        }
    };

    TerrainSampler(NoiseBasedChunkGenerator generator, RandomState randomState, HolderLookup.Provider lookup,
                   LevelHeightAccessor height, long seed) {
        this.generator = generator;
        this.randomState = randomState;
        this.lookup = lookup;
        this.height = height;
        this.seed = seed;
    }

    BlockState get(int x, int y, int z) {
        if (y < height.getMinY()) return BELOW;
        if (y > height.getMaxY()) return ABOVE;
        return chunk(x >> 4, z >> 4).getBlockState(new BlockPos(x, y, z));
    }

    int minY() {
        return height.getMinY();
    }

    int maxY() {
        return height.getMaxY();
    }

    Reader reader() {
        return new Reader();
    }

    final class Reader {
        private long lastKey;
        private ProtoChunk last;

        BlockState get(int x, int y, int z) {
            if (y < height.getMinY()) return BELOW;
            if (y > height.getMaxY()) return ABOVE;
            long key = ChunkPos.pack(x >> 4, z >> 4);
            if (last == null || key != lastKey) {
                last = chunk(x >> 4, z >> 4);
                lastKey = key;
            }
            return last.getBlockState(new BlockPos(x, y, z));
        }
    }

    int builtChunks() {
        return built.get();
    }

    ProtoChunk chunk(int chunkX, int chunkZ) {
        long key = ChunkPos.pack(chunkX, chunkZ);
        CompletableFuture<ProtoChunk> future;
        boolean owner = false;
        synchronized (chunks) {
            future = chunks.get(key);
            if (future == null) {
                future = new CompletableFuture<>();
                chunks.put(key, future);
                owner = true;
            }
        }
        if (owner) {
            try {
                future.complete(Compat.buildTerrain(generator, randomState, lookup, height, seed, new ChunkPos(chunkX, chunkZ)));
                built.incrementAndGet();
            } catch (RuntimeException | Error e) {
                synchronized (chunks) {
                    chunks.remove(key, future);
                }
                future.completeExceptionally(e);
                throw e;
            }
        }
        return future.join();
    }
}
