package dev.voxelc.api;

/**
 * Runtime control bridge exposed by the client host to an attached {@code voxelc-agent} Web
 * Inspector using primitive {@code int[]}/{@code long} transport across ClassLoader boundaries.
 */
public interface ControlHostBridge {

    /** Config key for Cutout LOD master enable flag. */
    String KEY_CUTOUT_LOD_ENABLED = ConfigKey.CUTOUT_LOD_ENABLED.apiKey();

    /** Default Cutout LOD master enable state. */
    boolean DEFAULT_CUTOUT_LOD_ENABLED = ConfigKey.CUTOUT_LOD_ENABLED.defaultBool();

    /** Zero-allocation no-op bridge used when no client host is registered. */
    ControlHostBridge NO_OP =
            new ControlHostBridge() {
                private static final int[] EMPTY_BITS = new int[0];

                @Override
                public DebugViewMode viewMode() {
                    return DebugViewMode.OFF;
                }

                @Override
                public void setViewMode(DebugViewMode mode) {}

                @Override
                public boolean isVanillaSuppressionEffective() {
                    return false;
                }

                @Override
                public boolean rebuildSections() {
                    return false;
                }

                @Override
                public boolean reloadShaders() {
                    return false;
                }

                @Override
                public boolean resetDefaults() {
                    return false;
                }

                @Override
                public int[] configRawBits() {
                    return EMPTY_BITS;
                }

                @Override
                public int[] configDefaultBits() {
                    return EMPTY_BITS;
                }

                @Override
                public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
                    return false;
                }
            };

    /** Returns the active {@link DebugViewMode}. */
    DebugViewMode viewMode();

    /** Updates the active {@link DebugViewMode}. */
    void setViewMode(DebugViewMode mode);

    /**
     * Returns whether vanilla terrain suppression is effectively active for the current mode and
     * F10 toggle.
     */
    boolean isVanillaSuppressionEffective();

    /** Requests a full terrain section rebuild on the client thread. */
    boolean rebuildSections();

    /** Queues an asynchronous shader hot-reload. */
    boolean reloadShaders();

    /** Resets mutable runtime configuration parameters to their defaults. */
    boolean resetDefaults();

    /**
     * Returns a primitive snapshot of current resolved configuration raw bits ({@code
     * int[ConfigKey.COUNT]}).
     */
    int[] configRawBits();

    /**
     * Returns a primitive snapshot of default configuration raw bits ({@code
     * int[ConfigKey.COUNT]}).
     */
    int[] configDefaultBits();

    /**
     * Returns the 64-bit mask of {@link ConfigKey} ordinals clamped by hardware/correctness limits.
     */
    default long configClampedMask() {
        return 0L;
    }

    /**
     * Atomically applies a validated partial runtime configuration patch into the {@code SESSION}
     * layer (never persisted to {@code client.json}).
     *
     * @param rawBits canonical raw bit values indexed by {@link ConfigKey#ordinal()}
     * @param presentMask 64-bit mask of {@link ConfigKey} ordinals included in the patch
     * @return {@code true} if the patch was applied
     */
    boolean applyConfigRawPatch(int[] rawBits, long presentMask);

    /** Inspects the block or entity currently targeted by the client crosshair. */
    default String inspectCrosshair() {
        return "";
    }

    /**
     * @return whether Cutout LOD is enabled.
     */
    default boolean cutoutLodEnabled() {
        int[] bits = configRawBits();
        int ord = ConfigKey.CUTOUT_LOD_ENABLED.ordinal();
        return bits != null && bits.length > ord ? bits[ord] != 0 : DEFAULT_CUTOUT_LOD_ENABLED;
    }

    /**
     * @param enabled master Cutout LOD enable flag.
     */
    default void setCutoutLodEnabled(boolean enabled) {
        int[] bits = new int[ConfigKey.COUNT];
        bits[ConfigKey.CUTOUT_LOD_ENABLED.ordinal()] = enabled ? 1 : 0;
        applyConfigRawPatch(bits, ConfigKey.CUTOUT_LOD_ENABLED.bit());
    }
}
