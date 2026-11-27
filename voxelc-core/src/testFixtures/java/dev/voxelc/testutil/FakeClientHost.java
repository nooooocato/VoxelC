package dev.voxelc.testutil;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Shared headless {@link ControlHostBridge} test double recording rebuild, shader-reload,
 * reset, and config-patch invocations across {@code voxelc-adapter} and {@code voxelc-agent} tests.
 */
public final class FakeClientHost implements ControlHostBridge {

    private DebugViewMode viewMode = DebugViewMode.OFF;
    private boolean manualSuppression;
    private boolean levelLoaded = true;
    private boolean reloadSucceeds = true;
    private int rebuildCount;
    private int reloadCount;
    private int resetCount;
    private final Map<String, Object> configValues = new LinkedHashMap<>();
    private final Map<String, Object> configDefaults = new LinkedHashMap<>();

    /** Creates a fake client host initialized to {@link DebugViewMode#OFF}. */
    public FakeClientHost() {
        configDefaults.put("viewMode", DebugViewMode.OFF.name());
        configValues.putAll(configDefaults);
    }

    /** Configures whether a client level is loaded (controls {@link #rebuildSections()} return value). */
    public FakeClientHost levelLoaded(boolean loaded) {
        this.levelLoaded = loaded;
        return this;
    }

    /** Configures whether {@link #reloadShaders()} succeeds. */
    public FakeClientHost reloadSucceeds(boolean succeeds) {
        this.reloadSucceeds = succeeds;
        return this;
    }

    /** Sets manual vanilla suppression flag. */
    public FakeClientHost manualSuppression(boolean suppressed) {
        this.manualSuppression = suppressed;
        return this;
    }

    /** Returns total number of {@link #rebuildSections()} calls. */
    public int rebuildCount() {
        return rebuildCount;
    }

    /** Returns total number of {@link #reloadShaders()} calls. */
    public int reloadCount() {
        return reloadCount;
    }

    /** Returns total number of {@link #resetDefaults()} calls. */
    public int resetCount() {
        return resetCount;
    }

    @Override
    public DebugViewMode viewMode() {
        return viewMode;
    }

    @Override
    public void setViewMode(DebugViewMode mode) {
        boolean before = isVanillaSuppressionEffective();
        this.viewMode = Objects.requireNonNull(mode, "mode");
        configValues.put("viewMode", mode.name());
        if (before != isVanillaSuppressionEffective()) {
            rebuildSections();
        }
    }

    @Override
    public boolean isVanillaSuppressionEffective() {
        return viewMode.autoSuppressesVanilla() || (viewMode.isOverlay() && manualSuppression);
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
        this.viewMode = DebugViewMode.OFF;
        this.manualSuppression = false;
        configValues.clear();
        configValues.putAll(configDefaults);
        if (before != isVanillaSuppressionEffective()) {
            rebuildSections();
        }
        return true;
    }

    @Override
    public Map<String, Object> configValues() {
        return Map.copyOf(configValues);
    }

    @Override
    public Map<String, Object> configDefaults() {
        return Map.copyOf(configDefaults);
    }

    @Override
    public boolean applyConfigPatch(Map<String, Object> patch) {
        Objects.requireNonNull(patch, "patch");
        boolean before = isVanillaSuppressionEffective();
        configValues.putAll(patch);
        Object rawMode = patch.get("viewMode");
        if (rawMode instanceof String s) {
            DebugViewMode.fromNameIgnoreCase(s).ifPresent(m -> this.viewMode = m);
        }
        Object rawSuppress = patch.get("suppressVanillaFullBlocks");
        if (rawSuppress instanceof Boolean b) {
            this.manualSuppression = b;
        }
        if (before != isVanillaSuppressionEffective()) {
            rebuildSections();
        }
        return true;
    }
}
