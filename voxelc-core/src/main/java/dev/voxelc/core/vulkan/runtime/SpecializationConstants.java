package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.HardwareSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkSpecializationInfo;
import org.lwjgl.vulkan.VkSpecializationMapEntry;

/**
 * Tier B Vulkan Specialization Constants for scalar compute-pipeline tuning knobs
 * ({@code [[vk::constant_id(N)]]} in {@code common/config.slang}).
 *
 * <p>Allows driver-level constant folding and dead-branch elimination at {@code vkCreateComputePipelines}
 * time without triggering Slang recompilation or invalidating shader cache keys.
 */
public record SpecializationConstants(
        int heavyTileChunkQuads,
        boolean enableCutoutAlphaMask,
        boolean enableTileLights,
        boolean enableDiagCounters,
        boolean enableTierATextures,
        boolean enableStaticBindless,
        int debugViewMode
) {

    /** {@code [[vk::constant_id(0)]]} for {@code kHeavyTileChunkQuads}. */
    public static final int ID_HEAVY_TILE_CHUNK_QUADS = 0;
    /** {@code [[vk::constant_id(1)]]} for {@code kEnableCutoutAlphaMask}. */
    public static final int ID_ENABLE_CUTOUT_ALPHA_MASK = 1;
    /** {@code [[vk::constant_id(2)]]} for {@code kEnableTileLights}. */
    public static final int ID_ENABLE_TILE_LIGHTS = 2;
    /** {@code [[vk::constant_id(3)]]} for {@code kEnableDiagCounters}. */
    public static final int ID_ENABLE_DIAG_COUNTERS = 3;
    /** {@code [[vk::constant_id(4)]]} for {@code kEnableTierATextures}. */
    public static final int ID_ENABLE_TIER_A_TEXTURES = 4;
    /** {@code [[vk::constant_id(5)]]} for {@code kEnableStaticBindless}. */
    public static final int ID_ENABLE_STATIC_BINDLESS = 5;
    /** {@code [[vk::constant_id(6)]]} for {@code kDebugViewMode} (default strictly {@code 5 = DEBUG_MODE_SHADED}). */
    public static final int ID_DEBUG_VIEW_MODE = 6;
    /** Production default for {@link #ID_DEBUG_VIEW_MODE} ({@code 5 = DEBUG_MODE_SHADED}, never {@code 0 = OFF}). */
    public static final int DEFAULT_DEBUG_VIEW_MODE = DebugViewMode.SHADED.shaderModeId();

    private static final int[] CONSTANT_IDS = {
            ID_HEAVY_TILE_CHUNK_QUADS,
            ID_ENABLE_CUTOUT_ALPHA_MASK,
            ID_ENABLE_TILE_LIGHTS,
            ID_ENABLE_DIAG_COUNTERS,
            ID_ENABLE_TIER_A_TEXTURES,
            ID_ENABLE_STATIC_BINDLESS,
            ID_DEBUG_VIEW_MODE
    };

    private static final String[] METADATA_NAMES = {
            "kHeavyTileChunkQuads",
            "kEnableCutoutAlphaMask",
            "kEnableTileLights",
            "kEnableDiagCounters",
            "kEnableTierATextures",
            "kEnableStaticBindless",
            "kDebugViewMode"
    };

    /** Returns a defensive copy of the explicit {@code [[vk::constant_id(N)]]} ID table. */
    public static int[] constantIds() {
        return CONSTANT_IDS.clone();
    }

    /** Default specialization constants matching {@code common/config.slang} defaults. */
    public static final SpecializationConstants DEFAULT =
            new SpecializationConstants(256, true, false, false, false, false, DEFAULT_DEBUG_VIEW_MODE);

    public SpecializationConstants {
        if (heavyTileChunkQuads <= 0) {
            throw new IllegalArgumentException("heavyTileChunkQuads must be > 0");
        }
        if (debugViewMode < 0) {
            throw new IllegalArgumentException("debugViewMode must be >= 0");
        }
    }

    /** Backward-compatible 6-argument constructor defaulting {@code debugViewMode} to {@code 5 = SHADED}. */
    public SpecializationConstants(
            int heavyTileChunkQuads,
            boolean enableCutoutAlphaMask,
            boolean enableTileLights,
            boolean enableDiagCounters,
            boolean enableTierATextures,
            boolean enableStaticBindless
    ) {
        this(heavyTileChunkQuads, enableCutoutAlphaMask, enableTileLights, enableDiagCounters,
                enableTierATextures, enableStaticBindless, DEFAULT_DEBUG_VIEW_MODE);
    }

    /** Returns a copy with {@code debugViewMode} updated for on-demand F8 debug specialization. */
    public SpecializationConstants withDebugViewMode(int modeId) {
        return modeId == this.debugViewMode ? this : toBuilder().debugViewMode(modeId).build();
    }

    /** Creates a fluent builder initialized with {@link #DEFAULT} values. */
    public static Builder builder() {
        return new Builder(DEFAULT);
    }

    /** Creates a fluent builder seeded with {@code snapshot}'s {@code heavyTileChunkQuads}. */
    public static Builder fromHardware(HardwareSnapshot snapshot) {
        int chunkQuads = snapshot != null && snapshot.heavyTileChunkQuads() > 0
                ? snapshot.heavyTileChunkQuads()
                : DEFAULT.heavyTileChunkQuads;
        return builder().heavyTileChunkQuads(chunkQuads);
    }

    /** Returns a mutable builder pre-populated with this instance's values. */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /** Fluent builder for {@link SpecializationConstants}. */
    public static final class Builder {
        private int heavyTileChunkQuads;
        private boolean enableCutoutAlphaMask;
        private boolean enableTileLights;
        private boolean enableDiagCounters;
        private boolean enableTierATextures;
        private boolean enableStaticBindless;
        private int debugViewMode;

        private Builder(SpecializationConstants base) {
            this.heavyTileChunkQuads = base.heavyTileChunkQuads;
            this.enableCutoutAlphaMask = base.enableCutoutAlphaMask;
            this.enableTileLights = base.enableTileLights;
            this.enableDiagCounters = base.enableDiagCounters;
            this.enableTierATextures = base.enableTierATextures;
            this.enableStaticBindless = base.enableStaticBindless;
            this.debugViewMode = base.debugViewMode;
        }

        public Builder heavyTileChunkQuads(int value) {
            this.heavyTileChunkQuads = value;
            return this;
        }

        public Builder enableCutoutAlphaMask(boolean value) {
            this.enableCutoutAlphaMask = value;
            return this;
        }

        public Builder enableTileLights(boolean value) {
            this.enableTileLights = value;
            return this;
        }

        public Builder enableDiagCounters(boolean value) {
            this.enableDiagCounters = value;
            return this;
        }

        public Builder enableTierATextures(boolean value) {
            this.enableTierATextures = value;
            return this;
        }

        public Builder enableStaticBindless(boolean value) {
            this.enableStaticBindless = value;
            return this;
        }

        public Builder debugViewMode(int value) {
            this.debugViewMode = value;
            return this;
        }

        public SpecializationConstants build() {
            return new SpecializationConstants(
                    heavyTileChunkQuads,
                    enableCutoutAlphaMask,
                    enableTileLights,
                    enableDiagCounters,
                    enableTierATextures,
                    enableStaticBindless,
                    debugViewMode);
        }
    }

    private int[] toIntValues() {
        return new int[] {
                heavyTileChunkQuads,
                enableCutoutAlphaMask ? 1 : 0,
                enableTileLights ? 1 : 0,
                enableDiagCounters ? 1 : 0,
                enableTierATextures ? 1 : 0,
                enableStaticBindless ? 1 : 0,
                debugViewMode
        };
    }

    /**
     * Allocates and populates a {@link VkSpecializationInfo} on {@code stack} for
     * {@code VkPipelineShaderStageCreateInfo.pSpecializationInfo(...)}.
     */
    public VkSpecializationInfo toVkSpecializationInfo(MemoryStack stack) {
        int[] values = toIntValues();
        VkSpecializationMapEntry.Buffer entries = VkSpecializationMapEntry.calloc(values.length, stack);
        ByteBuffer data = stack.malloc(Integer.BYTES * values.length).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < values.length; i++) {
            int offset = i * Integer.BYTES;
            entries.get(i).constantID(CONSTANT_IDS[i]).offset(offset).size(Integer.BYTES);
            data.putInt(offset, values[i]);
        }
        return VkSpecializationInfo.calloc(stack)
                .pMapEntries(entries)
                .pData(data);
    }

    /** Returns an immutable key-value metadata map reflecting all Tier B specialization constants. */
    public Map<String, String> toMetadataMap() {
        int[] values = toIntValues();
        Map<String, String> meta = new LinkedHashMap<>(values.length);
        for (int i = 0; i < values.length; i++) {
            meta.put(METADATA_NAMES[i], Integer.toString(values[i]));
        }
        return Collections.unmodifiableMap(meta);
    }
}
