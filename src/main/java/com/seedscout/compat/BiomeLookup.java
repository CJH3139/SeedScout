package com.seedscout.compat;

import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

public interface BiomeLookup {
    Holder<Biome> noiseBiome(int quartX, int quartY, int quartZ);

    Set<Holder<Biome>> biomesWithin(int blockX, int blockY, int blockZ, int radius);
}
