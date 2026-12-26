package dev.voxelc.api;

import java.util.Locale;
import java.util.Optional;

/** Canonical VoxelC viewport rendering and debug visualization modes in exact F8 cycle order. */
public enum DebugViewMode {
    OFF(0, "Off", BlitBranch.NONE, false, false, false),
    SHADED(5, "Shaded", BlitBranch.SHADED_SPLIT, true, true, true),
    NORMAL_MATERIAL(1, "Normal / Material", BlitBranch.DEBUG_BLIT, false, false, true),
    REVERSED_Z_DEPTH(2, "Reversed-Z Depth", BlitBranch.DEBUG_BLIT, false, false, true),
    TILE_HEATMAP(3, "Tile Heatmap (32x32)", BlitBranch.DEBUG_BLIT, false, false, false),
    SECTION_BOUNDARY(6, "Section Boundary", BlitBranch.DEBUG_BLIT, false, false, true),
    UV_AO(7, "UV / AO", BlitBranch.DEBUG_BLIT, false, false, true),
    HIZ_PYRAMID(8, "Hi-Z Pyramid", BlitBranch.DEBUG_BLIT, false, false, false),
    WIREFRAME(9, "Wireframe", BlitBranch.DEBUG_BLIT, false, false, true),
    TEXTURE_MIP_LOD(11, "Texture Mip LOD", BlitBranch.DEBUG_BLIT, false, false, false),
    GEOMETRY_LOD(12, "Geometry LOD", BlitBranch.DEBUG_BLIT, false, false, false),
    WHITE_AO(10, "White AO", BlitBranch.SHADED_SPLIT, true, true, true);

    private static final DebugViewMode[] VALUES = values();

    private final int shaderModeId;
    private final String displayLabel;
    private final BlitBranch blitBranch;
    private final boolean writesDepth;
    private final boolean autoSuppressesVanilla;
    private final boolean dispatchesTranslucent;

    DebugViewMode(
            int shaderModeId,
            String displayLabel,
            BlitBranch blitBranch,
            boolean writesDepth,
            boolean autoSuppressesVanilla,
            boolean dispatchesTranslucent) {
        this.shaderModeId = shaderModeId;
        this.displayLabel = displayLabel;
        this.blitBranch = blitBranch;
        this.writesDepth = writesDepth;
        this.autoSuppressesVanilla = autoSuppressesVanilla;
        this.dispatchesTranslucent = dispatchesTranslucent;
    }

    /** Blit pass routing branch associated with a {@link DebugViewMode}. */
    public enum BlitBranch {
        NONE,
        SHADED_SPLIT,
        DEBUG_BLIT
    }

    /**
     * Returns the GPU {@code FrameUniforms.binAndDebug.y} shader mode identifier.
     *
     * @return shader mode id
     */
    public int shaderModeId() {
        return shaderModeId;
    }

    /**
     * Returns the human-readable HUD display label for this mode.
     *
     * @return display label
     */
    public String displayLabel() {
        return displayLabel;
    }

    /**
     * Returns the blit pipeline branch executed for this mode.
     *
     * @return blit branch
     */
    public BlitBranch blitBranch() {
        return blitBranch;
    }

    /**
     * Returns whether the resolve pass writes depth to the main target.
     *
     * @return {@code true} if depth is written
     */
    public boolean writesDepth() {
        return writesDepth;
    }

    /**
     * Returns whether this mode renders as a blended debug overlay rather than a depth-writing
     * shaded pass.
     *
     * @return {@code true} for debug overlay modes
     */
    public boolean isOverlay() {
        return blitBranch == BlitBranch.DEBUG_BLIT;
    }

    /**
     * Returns whether this mode automatically suppresses vanilla terrain rendering without manual
     * F10 override.
     *
     * @return {@code true} if vanilla terrain is automatically suppressed
     */
    public boolean autoSuppressesVanilla() {
        return autoSuppressesVanilla;
    }

    /**
     * Returns whether Pass 5 ({@code raster_translucent}) is dispatched in this mode.
     *
     * @return {@code true} if translucent rasterization runs
     */
    public boolean dispatchesTranslucent() {
        return dispatchesTranslucent;
    }

    /**
     * Returns whether VoxelC compute rasterization is active in this mode.
     *
     * @return {@code true} for all modes other than {@link #OFF}
     */
    public boolean isEnabled() {
        return this != OFF;
    }

    /**
     * Returns whether this mode routes through the split shaded blit ({@code blit_voxel} + {@code
     * blit_general}).
     *
     * @return {@code true} for shaded split modes
     */
    public boolean isShaded() {
        return blitBranch == BlitBranch.SHADED_SPLIT;
    }

    /**
     * Cycles forward to the next mode in F8 order, wrapping from {@link #WHITE_AO} to {@link #OFF}.
     *
     * @return next view mode
     */
    public DebugViewMode next() {
        return VALUES[(ordinal() + 1) % VALUES.length];
    }

    /**
     * Cycles backward to the previous mode in Shift+F8 order, wrapping from {@link #OFF} to {@link
     * #WHITE_AO}.
     *
     * @return previous view mode
     */
    public DebugViewMode previous() {
        return VALUES[(ordinal() - 1 + VALUES.length) % VALUES.length];
    }

    /**
     * Resolves a mode by enum name, ignoring ASCII case.
     *
     * @param name candidate mode name, may be {@code null}
     * @return matching mode, or empty if unrecognized
     */
    public static Optional<DebugViewMode> fromNameIgnoreCase(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String normalized = name.trim().toUpperCase(Locale.ROOT);
        for (DebugViewMode mode : VALUES) {
            if (mode.name().equals(normalized)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves a mode by its GPU {@code shaderModeId}.
     *
     * @param shaderModeId GPU shader mode identifier
     * @return matching mode, or empty if unrecognized
     */
    public static Optional<DebugViewMode> fromShaderModeId(int shaderModeId) {
        for (DebugViewMode mode : VALUES) {
            if (mode.shaderModeId == shaderModeId) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
