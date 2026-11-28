package com.seedscout.fabric.oneconfig;

import com.seedscout.SeedScoutClient;
import com.seedscout.config.SeedScoutConfig;
import org.polyfrost.oneconfig.api.config.v1.Config;
import org.polyfrost.oneconfig.api.config.v1.Tree;
import org.polyfrost.oneconfig.api.config.v1.annotations.Dropdown;
import org.polyfrost.oneconfig.api.config.v1.annotations.Switch;

public final class SeedScoutOneConfig extends Config {
    private static final int MAX_GUI_SCALE = 6;

    @Dropdown(title = "seedscout.config.gui_scale",
            options = {"seedscout.config.gui_scale.game", "1", "2", "3", "4", "5", "6"})
    public int guiScale = 0;

    @Switch(title = "seedscout.config.disk_cache")
    public boolean diskCache = true;

    @Switch(title = "seedscout.config.beam")
    public boolean showBeam = true;

    @Switch(title = "seedscout.config.slime")
    public boolean showSlimeChunks = false;

    @Switch(title = "seedscout.config.grid")
    public boolean showGrid = false;

    @Switch(title = "seedscout.config.facing")
    public boolean showFacing = true;

    public SeedScoutOneConfig() {
        super("seedscout-oneconfig.json", "assets/seedscout/icon.png", "SeedScout", Category.UTILITY);
        addCallback("guiScale", this::push);
        addCallback("diskCache", this::push);
        addCallback("showBeam", this::push);
        addCallback("showSlimeChunks", this::push);
        addCallback("showGrid", this::push);
        addCallback("showFacing", this::push);
        SeedScoutClient.addConfigListener(this::pull);
    }

    @Override
    protected void onInitialized(Tree tree) {
        pull();
    }

    private void pull() {
        SeedScoutConfig config = SeedScoutClient.config();
        if (config == null) return;
        guiScale = Math.min(config.guiScale, MAX_GUI_SCALE);
        diskCache = config.diskCache;
        showBeam = config.showBeam;
        showSlimeChunks = config.showSlimeChunks;
        showGrid = config.showGrid;
        showFacing = config.showFacing;
    }

    private void push() {
        SeedScoutConfig config = SeedScoutClient.config();
        if (config == null) return;
        config.guiScale = guiScale;
        config.diskCache = diskCache;
        config.showBeam = showBeam;
        config.showSlimeChunks = showSlimeChunks;
        config.showGrid = showGrid;
        config.showFacing = showFacing;
        SeedScoutClient.saveConfig();
    }
}
