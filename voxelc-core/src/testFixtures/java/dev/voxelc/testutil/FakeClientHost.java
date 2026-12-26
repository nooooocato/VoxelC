package dev.voxelc.testutil;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import java.util.Objects;

/**
 * Shared headless {@link ControlHostBridge} test double recording rebuild, shader-reload, reset,
 * and config-patch invocations across {@code voxelc-adapter} and {@code voxelc-agent} tests.
 */
public final class FakeClientHost implements ControlHostBridge {

    private final ConfigTable config = ConfigTable.defaults();
    private final ConfigTable defaults = ConfigTable.defaults();
    private boolean levelLoaded = true;
    private boolean reloadSucceeds = true;
    private int rebuildCount;
    private int reloadCount;
    private int resetCount;

    /** Creates a fake client host initialized to {@link DebugViewMode#OFF}. */
    public FakeClientHost() {
        defaults.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        config.copyFrom(defaults);
    }

    public FakeClientHost levelLoaded(boolean loaded) {
        this.levelLoaded = loaded;
        return this;
    }

    public FakeClientHost reloadSucceeds(boolean succeeds) {
        this.reloadSucceeds = succeeds;
        return this;
    }

    public FakeClientHost manualSuppression(boolean suppressed) {
        config.setBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS, suppressed, ConfigKey.LAYER_SESSION);
        return this;
    }

    public int rebuildCount() {
        return rebuildCount;
    }

    public int reloadCount() {
        return reloadCount;
    }

    public int resetCount() {
        return resetCount;
    }

    @Override
    public DebugViewMode viewMode() {
        return config.getViewMode();
    }

    @Override
    public void setViewMode(DebugViewMode mode) {
        boolean before = isVanillaSuppressionEffective();
        config.setViewMode(Objects.requireNonNull(mode, "mode"), ConfigKey.LAYER_SESSION);
        if (before != isVanillaSuppressionEffective()) {
            rebuildSections();
        }
    }

    @Override
    public boolean isVanillaSuppressionEffective() {
        return config.isVanillaSuppressionEffective();
    }

    @Override
    public boolean rebuildSections() {
        rebuildCount++;
        return levelLoaded;
    }

    @Override
    public boolean reloadShaders() {
        reloadCount++;
        return reloadSucceeds;
    }

    @Override
    public boolean resetDefaults() {
        resetCount++;
        boolean before = isVanillaSuppressionEffective();
        config.copyFrom(defaults);
        if (before != isVanillaSuppressionEffective()) {
            rebuildSections();
        }
        return true;
    }

    @Override
    public int[] configRawBits() {
        return config.snapshotRawBits();
    }

    @Override
    public int[] configDefaultBits() {
        return defaults.snapshotRawBits();
    }

    @Override
    public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
        boolean before = isVanillaSuppressionEffective();
        config.applyRawPatch(rawBits, presentMask, ConfigKey.LAYER_SESSION);
        if (before != isVanillaSuppressionEffective()) {
            rebuildSections();
        }
        return true;
    }
}
