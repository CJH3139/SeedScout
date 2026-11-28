package com.seedscout.fabric.oneconfig;

import org.polyfrost.oneconfig.api.config.v1.ConfigEntrypoint;

public final class SeedScoutOneConfigEntrypoint implements ConfigEntrypoint {
    @Override
    public void registerConfigs(Context context) {
        new SeedScoutOneConfig();
    }
}
