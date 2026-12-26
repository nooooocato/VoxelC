package dev.voxelc.api;

import java.util.Arrays;
import java.util.Objects;

/**
 * Primitive ordinal-indexed configuration table generalizing {@code FrameResourceTable}: stores
 * canonical raw bits in {@code int[ConfigKey.COUNT]} with {@code presentMask}, {@code clampedMask},
 * per-key {@code sourceLayer}, and bitwise {@link #diffImpact(ConfigTable)}.
 */
public final class ConfigTable {

    private static final DebugViewMode[] VIEW_MODES = DebugViewMode.values();

    private final int[] rawBits = new int[ConfigKey.COUNT];
    private final byte[] sourceLayer = new byte[ConfigKey.COUNT];
    private long presentMask;
    private long clampedMask;

    public ConfigTable() {
        resetAllToDefaults();
    }

    private ConfigTable(boolean emptyLayer) {
        resetAllToDefaults();
        if (emptyLayer) {
            this.presentMask = 0L;
        }
    }

    public static ConfigTable defaults() {
        return new ConfigTable();
    }

    public static ConfigTable emptyLayer() {
        return new ConfigTable(true);
    }

    public int getInt(ConfigKey k) {
        return rawBits[k.ordinal()];
    }

    public float getFloat(ConfigKey k) {
        return Float.intBitsToFloat(rawBits[k.ordinal()]);
    }

    public boolean getBool(ConfigKey k) {
        return rawBits[k.ordinal()] != 0;
    }

    public DebugViewMode getViewMode() {
        return VIEW_MODES[rawBits[ConfigKey.VIEW_MODE.ordinal()]];
    }

    public int rawBits(ConfigKey k) {
        return rawBits[k.ordinal()];
    }

    public int sourceLayer(ConfigKey k) {
        return sourceLayer[k.ordinal()];
    }

    public long presentMask() {
        return presentMask;
    }

    public long clampedMask() {
        return clampedMask;
    }

    public boolean isPresent(ConfigKey k) {
        return (presentMask & k.bit()) != 0L;
    }

    public boolean isClamped(ConfigKey k) {
        return (clampedMask & k.bit()) != 0L;
    }

    public void setInt(ConfigKey k, int v, int layer) {
        setRawBits(k, v, layer);
    }

    public void setFloat(ConfigKey k, float v, int layer) {
        setRawBits(k, v == 0.0f ? 0 : Float.floatToRawIntBits(v), layer);
    }

    public void setBool(ConfigKey k, boolean v, int layer) {
        setRawBits(k, v ? 1 : 0, layer);
    }

    public void setViewMode(DebugViewMode m, int layer) {
        setRawBits(ConfigKey.VIEW_MODE, Objects.requireNonNull(m).ordinal(), layer);
    }

    public void setRawBits(ConfigKey key, int bits, int layer) {
        Objects.requireNonNull(key, "key");
        if (!key.isAllowedInLayer(layer)) {
            throw new IllegalArgumentException(
                    "Key '" + key.apiKey() + "' is not writable in layer " + layer);
        }
        int c = key.validateRawBits(bits);
        rawBits[key.ordinal()] = c;
        sourceLayer[key.ordinal()] = (byte) layer;
        presentMask |= key.bit();
    }

    public void setRawBitsClamped(ConfigKey key, int bits, int layer, boolean clamped) {
        rawBits[key.ordinal()] = key.canonicalizeBits(bits);
        sourceLayer[key.ordinal()] = (byte) layer;
        presentMask |= key.bit();
        if (clamped) {
            clampedMask |= key.bit();
        } else {
            clampedMask &= ~key.bit();
        }
    }

    public void clear(ConfigKey k) {
        rawBits[k.ordinal()] = k.defaultBits();
        sourceLayer[k.ordinal()] = ConfigKey.LAYER_BUILTIN;
        presentMask &= ~k.bit();
        clampedMask &= ~k.bit();
    }

    public void clearAll() {
        resetAllToDefaults();
        presentMask = 0L;
    }

    /** Atomically validates and applies all bits flagged in {@code patchMask} at {@code layer}. */
    public void applyRawPatch(int[] patchBits, long patchMask, int layer) {
        if (Objects.requireNonNull(patchBits, "patchBits").length < ConfigKey.COUNT) {
            throw new IllegalArgumentException("patchBits length must be >= " + ConfigKey.COUNT);
        }
        int[] canonical = new int[ConfigKey.COUNT];
        for (long m = patchMask; m != 0L; m &= m - 1L) {
            int ord = Long.numberOfTrailingZeros(m);
            if (ord >= ConfigKey.COUNT) {
                throw new IllegalArgumentException("Unknown ordinal: " + ord);
            }
            ConfigKey k = ConfigKey.byOrdinal(ord);
            if (!k.isAllowedInLayer(layer)) {
                throw new IllegalArgumentException(
                        "Key '" + k.apiKey() + "' is not writable in layer " + layer);
            }
            canonical[ord] = k.validateRawBits(patchBits[ord]);
        }
        for (long m = patchMask; m != 0L; m &= m - 1L) {
            int ord = Long.numberOfTrailingZeros(m);
            rawBits[ord] = canonical[ord];
            sourceLayer[ord] = (byte) layer;
            presentMask |= (1L << ord);
        }
    }

    /**
     * Computes the highest {@link ReloadImpact} across all keys whose raw bits differ from {@code
     * other}.
     */
    public ReloadImpact diffImpact(ConfigTable other) {
        long changed = 0L;
        for (int i = 0; i < ConfigKey.COUNT; i++) {
            if (this.rawBits[i] != other.rawBits[i]) {
                changed |= (1L << i);
            }
        }
        if ((changed & ConfigKey.ARENA_MASK) != 0L) {
            return ReloadImpact.ARENA;
        }
        if ((changed & ConfigKey.REMESH_MASK) != 0L) {
            return ReloadImpact.REMESH;
        }
        if ((changed & ConfigKey.SAMPLER_MASK) != 0L) {
            return ReloadImpact.SAMPLER;
        }
        if ((changed & ConfigKey.POLICY_MASK) != 0L) {
            return ReloadImpact.POLICY;
        }
        return ReloadImpact.NONE;
    }

    public boolean isVanillaSuppressionEffective() {
        DebugViewMode mode = getViewMode();
        return mode.autoSuppressesVanilla()
                || (mode.isOverlay() && getBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS));
    }

    public int[] snapshotRawBits() {
        return rawBits.clone();
    }

    public ConfigTable copy() {
        ConfigTable o = new ConfigTable(true);
        o.copyFrom(this);
        return o;
    }

    public void copyFrom(ConfigTable src) {
        System.arraycopy(src.rawBits, 0, this.rawBits, 0, ConfigKey.COUNT);
        System.arraycopy(src.sourceLayer, 0, this.sourceLayer, 0, ConfigKey.COUNT);
        this.presentMask = src.presentMask;
        this.clampedMask = src.clampedMask;
    }

    private void resetAllToDefaults() {
        for (int i = 0; i < ConfigKey.COUNT; i++) {
            rawBits[i] = ConfigKey.byOrdinal(i).defaultBits();
        }
        Arrays.fill(sourceLayer, (byte) ConfigKey.LAYER_BUILTIN);
        presentMask = ConfigKey.ALL_KEYS_MASK;
        clampedMask = 0L;
    }
}
