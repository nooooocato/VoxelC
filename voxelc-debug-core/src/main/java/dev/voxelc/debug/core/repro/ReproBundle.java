package dev.voxelc.debug.core.repro;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Immutable data model for compact, self-contained {@code .voxelc-repro} headless GPU reproduction
 * archives. Supports both {@link TextureMode#SCRUBBED_CI} (100% proprietary RGB erased, exact alpha
 * &amp; 2-bit {@code MacroMaskHeader} preserved) and {@link TextureMode#LOCAL_EXACT}.
 */
public final class ReproBundle {

    /** Current archive binary/manifest schema version. */
    public static final int FORMAT_VERSION = 1;

    private ReproBundle() {}

    /** Texture export mode controlling proprietary RGB scrubbing. */
    public enum TextureMode {
        /**
         * Erases 100% of proprietary RGB texels into hash-colored procedural checkerboard while
         * preserving exact alpha.
         */
        SCRUBBED_CI,
        /**
         * Preserves CPU-exported local RGBA8 texels (never raw-copied from non-TRANSFER_SRC
         * Renderpearl images).
         */
        LOCAL_EXACT
    }

    /** Deterministic Hi-Z initialization strategy used during headless replay. */
    public enum HiZInitMode {
        /**
         * Forces {@code hiZPhaseMode = 0} for deterministic single-frame replay without prior Hi-Z
         * history.
         */
        SINGLE_FRAME_HIZ0,
        /**
         * Runs Frame 0 warmup ({@code hiZPhaseMode = 0}) to populate the real Hi-Z pyramid, then
         * replays Frame 1 with Two-Phase Hi-Z.
         */
        TWO_FRAME_WARMUP
    }

    /** Archive header metadata persisted as {@code manifest.json} inside the ZIP bundle. */
    public record Manifest(
            int formatVersion,
            String label,
            TextureMode textureMode,
            HiZInitMode hiZInitMode,
            int viewportWidth,
            int viewportHeight,
            int sectionCount,
            int materialCount,
            int variantCount,
            int cutoutMaskCount,
            int dynamicQuadCount,
            int atlasWidth,
            int atlasHeight) {
        public Manifest {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(textureMode, "textureMode");
            Objects.requireNonNull(hiZInitMode, "hiZInitMode");
        }
    }

    /**
     * Compacted per-section GPU data with contiguous {@code compactedSlot} starting at {@code 0}.
     */
    public record SectionSlice(
            int compactedSlot,
            int originalOwnerSlot,
            int sectionX,
            int sectionY,
            int sectionZ,
            int lodAndFlags,
            int stream1BoundsLow,
            int stream1BoundsHigh,
            List<QuadData> voxelQuads,
            List<GeneralQuadLayout.GeneralQuad> generalQuads,
            byte[] lightGrid,
            int[] biomePalette) {
        public SectionSlice {
            voxelQuads = List.copyOf(Objects.requireNonNull(voxelQuads, "voxelQuads"));
            generalQuads = List.copyOf(Objects.requireNonNull(generalQuads, "generalQuads"));
            lightGrid =
                    lightGrid != null ? Arrays.copyOf(lightGrid, lightGrid.length) : new byte[0];
            biomePalette =
                    biomePalette != null
                            ? Arrays.copyOf(biomePalette, biomePalette.length)
                            : new int[0];
        }

        @Override
        public byte[] lightGrid() {
            return Arrays.copyOf(lightGrid, lightGrid.length);
        }

        @Override
        public int[] biomePalette() {
            return Arrays.copyOf(biomePalette, biomePalette.length);
        }
    }

    /** Complete in-memory representation of a compacted {@code .voxelc-repro} archive. */
    public record ReproBundleData(
            Manifest manifest,
            byte[] frameUniforms,
            byte[] shadingUniforms,
            byte[] skyCloudUniforms,
            List<SectionSlice> sections,
            List<MaterialEntryLayout.MaterialEntry> materials,
            List<MaterialVariantLayout.MaterialVariant> variants,
            List<MacroMaskHeaderLayout.MacroMaskEntry> cutoutMasks,
            List<GeneralQuadLayout.GeneralQuad> dynamicQuads,
            byte[] atlasRgbaBytes) {
        public ReproBundleData {
            Objects.requireNonNull(manifest, "manifest");
            frameUniforms =
                    Arrays.copyOf(
                            Objects.requireNonNull(frameUniforms, "frameUniforms"),
                            frameUniforms.length);
            shadingUniforms =
                    Arrays.copyOf(
                            Objects.requireNonNull(shadingUniforms, "shadingUniforms"),
                            shadingUniforms.length);
            skyCloudUniforms =
                    skyCloudUniforms != null
                            ? Arrays.copyOf(skyCloudUniforms, skyCloudUniforms.length)
                            : new byte[0];
            sections = List.copyOf(Objects.requireNonNull(sections, "sections"));
            materials = List.copyOf(Objects.requireNonNull(materials, "materials"));
            variants = List.copyOf(Objects.requireNonNull(variants, "variants"));
            cutoutMasks = List.copyOf(Objects.requireNonNull(cutoutMasks, "cutoutMasks"));
            dynamicQuads = List.copyOf(Objects.requireNonNull(dynamicQuads, "dynamicQuads"));
            atlasRgbaBytes =
                    atlasRgbaBytes != null
                            ? Arrays.copyOf(atlasRgbaBytes, atlasRgbaBytes.length)
                            : new byte[0];
        }

        @Override
        public byte[] frameUniforms() {
            return Arrays.copyOf(frameUniforms, frameUniforms.length);
        }

        @Override
        public byte[] shadingUniforms() {
            return Arrays.copyOf(shadingUniforms, shadingUniforms.length);
        }

        @Override
        public byte[] skyCloudUniforms() {
            return Arrays.copyOf(skyCloudUniforms, skyCloudUniforms.length);
        }

        @Override
        public byte[] atlasRgbaBytes() {
            return Arrays.copyOf(atlasRgbaBytes, atlasRgbaBytes.length);
        }
    }
}
