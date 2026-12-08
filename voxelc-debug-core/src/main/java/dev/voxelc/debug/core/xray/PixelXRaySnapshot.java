package dev.voxelc.debug.core.xray;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable GPU state snapshot consumed by {@link PixelXRayAnalyzer} for zero-intrusion forward
 * unpacking of an arbitrary screen pixel {@code (x, y)} and its {@code 3x3} visibility window.
 */
public final class PixelXRaySnapshot {

    /** Decoded {@code SectionMeta} slice for an active resident {@code ownerSlot}. */
    public record SectionMetaInfo(
            int secX, int secY, int secZ,
            int voxelQuadOffset, int voxelQuadCount,
            int generalQuadOffset, int generalQuadCount,
            int lodAndFlags, int lightGridSlot, int uniformLightAndReserved
    ) {
    }

    /** Decoded Stream 1 or Stream 2 {@code GeneralQuad} (80B) fields. */
    public record GeneralQuadInfo(
            float ox, float oy, float oz,
            float ux, float uy, float uz,
            float vx, float vy, float vz,
            float uvOx, float uvOy,
            float uvUx, float uvUy,
            float uvVx, float uvVy,
            int packedMeta,
            int packedColor,
            int packedLight,
            int bakedShadeOrAux,
            int auxFlags
    ) {
    }

    /** Composite key identifying a static primitive by {@code (ownerSlot, localIndex)}. */
    public record StaticPrimKey(int ownerSlot, int localIndex) {
    }

    /**
     * Texture mip-chain metadata {@code (width, height, mipCount)} for CPU↔GPU Mip LOD parity.
     *
     * @param width    base mip width in texels
     * @param height   base mip height in texels
     * @param mipCount total mipmap level count
     */
    public record TextureDims(int width, int height, int mipCount) {
        public TextureDims {
            if (width <= 0 || height <= 0 || mipCount <= 0) {
                throw new IllegalArgumentException(
                        "TextureDims must be positive: " + width + "x" + height + " mips=" + mipCount);
            }
        }
    }

    private final int viewportWidth;
    private final int viewportHeight;
    private final float[] camRelViewProj;
    private final int camSecX;
    private final int camSecY;
    private final int camSecZ;
    private final float camFracX;
    private final float camFracY;
    private final float camFracZ;
    private final long[] visWindow3x3;
    private final Map<Integer, SectionMetaInfo> sectionMetas;
    private final Map<StaticPrimKey, QuadData> voxelQuads;
    private final Map<StaticPrimKey, GeneralQuadInfo> staticGeneralQuads;
    private final Map<StaticPrimKey, StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> staticSidecars;
    private final Map<Integer, GeneralQuadInfo> dynamicQuads;
    private final Map<Integer, MaterialEntryLayout.MaterialEntry> materials;
    private final Map<Integer, MaterialVariantLayout.MaterialVariant> materialVariants;
    private final Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> cutoutMasks;
    private final Map<Integer, byte[]> lightGrids;
    private final Map<Integer, int[]> biomePalettes;
    private final Map<String, float[]> stageColors;
    private final TextureDims blockAtlasDims;
    private final Map<Integer, TextureDims> tierAColorPoolDims;
    private final Map<Integer, TextureDims> bindlessTex2DDims;

    private PixelXRaySnapshot(Builder b) {
        this.viewportWidth = b.viewportWidth;
        this.viewportHeight = b.viewportHeight;
        this.camRelViewProj = b.camRelViewProj.clone();
        this.camSecX = b.camSecX;
        this.camSecY = b.camSecY;
        this.camSecZ = b.camSecZ;
        this.camFracX = b.camFracX;
        this.camFracY = b.camFracY;
        this.camFracZ = b.camFracZ;
        this.visWindow3x3 = b.visWindow3x3.clone();
        this.sectionMetas = Map.copyOf(b.sectionMetas);
        this.voxelQuads = Map.copyOf(b.voxelQuads);
        this.staticGeneralQuads = Map.copyOf(b.staticGeneralQuads);
        this.staticSidecars = Map.copyOf(b.staticSidecars);
        this.dynamicQuads = Map.copyOf(b.dynamicQuads);
        this.materials = Map.copyOf(b.materials);
        this.materialVariants = Map.copyOf(b.materialVariants);
        this.cutoutMasks = Map.copyOf(b.cutoutMasks);
        this.lightGrids = Map.copyOf(b.lightGrids);
        this.biomePalettes = Map.copyOf(b.biomePalettes);
        Map<String, float[]> copiedStages = new LinkedHashMap<>();
        for (Map.Entry<String, float[]> e : b.stageColors.entrySet()) {
            copiedStages.put(e.getKey(), e.getValue().clone());
        }
        this.stageColors = Map.copyOf(copiedStages);
        this.blockAtlasDims = b.blockAtlasDims;
        this.tierAColorPoolDims = Map.copyOf(b.tierAColorPoolDims);
        this.bindlessTex2DDims = Map.copyOf(b.bindlessTex2DDims);
    }

    public int viewportWidth() { return viewportWidth; }
    public int viewportHeight() { return viewportHeight; }
    public float[] camRelViewProj() { return camRelViewProj.clone(); }
    public int camSecX() { return camSecX; }
    public int camSecY() { return camSecY; }
    public int camSecZ() { return camSecZ; }
    public float camFracX() { return camFracX; }
    public float camFracY() { return camFracY; }
    public float camFracZ() { return camFracZ; }
    public long[] visWindow3x3() { return visWindow3x3.clone(); }
    public SectionMetaInfo sectionMeta(int ownerSlot) { return sectionMetas.get(ownerSlot); }
    public QuadData voxelQuad(int ownerSlot, int localIdx) { return voxelQuads.get(new StaticPrimKey(ownerSlot, localIdx)); }
    public GeneralQuadInfo staticGeneralQuad(int ownerSlot, int localIdx) { return staticGeneralQuads.get(new StaticPrimKey(ownerSlot, localIdx)); }
    public StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar staticSidecar(int ownerSlot, int localIdx) {
        return staticSidecars.get(new StaticPrimKey(ownerSlot, localIdx));
    }
    public GeneralQuadInfo dynamicQuad(int dynamicIdx) { return dynamicQuads.get(dynamicIdx); }
    public MaterialEntryLayout.MaterialEntry material(int matId) { return materials.get(matId); }
    public MaterialVariantLayout.MaterialVariant materialVariant(int varIdx) { return materialVariants.get(varIdx); }
    public MacroMaskHeaderLayout.MacroMaskEntry cutoutMask(int maskId) { return cutoutMasks.get(maskId); }
    public byte[] lightGrid(int slot) { return lightGrids.get(slot); }
    public int[] biomePalette(int ownerSlot) { return biomePalettes.get(ownerSlot); }
    public Map<String, float[]> stageColors() { return stageColors; }
    public TextureDims blockAtlasDims() { return blockAtlasDims; }
    public TextureDims tierAColorPoolDims(int poolId) { return tierAColorPoolDims.get(poolId); }
    public TextureDims bindlessTex2DDims(int slot) { return bindlessTex2DDims.get(slot); }

    /** Fluent builder for {@link PixelXRaySnapshot}. */
    public static final class Builder {
        private final int viewportWidth;
        private final int viewportHeight;
        private final float[] camRelViewProj;
        private int camSecX;
        private int camSecY;
        private int camSecZ;
        private float camFracX;
        private float camFracY;
        private float camFracZ;
        private final long[] visWindow3x3 = new long[9];
        private final Map<Integer, SectionMetaInfo> sectionMetas = new LinkedHashMap<>();
        private final Map<StaticPrimKey, QuadData> voxelQuads = new LinkedHashMap<>();
        private final Map<StaticPrimKey, GeneralQuadInfo> staticGeneralQuads = new LinkedHashMap<>();
        private final Map<StaticPrimKey, StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> staticSidecars = new LinkedHashMap<>();
        private final Map<Integer, GeneralQuadInfo> dynamicQuads = new LinkedHashMap<>();
        private final Map<Integer, MaterialEntryLayout.MaterialEntry> materials = new LinkedHashMap<>();
        private final Map<Integer, MaterialVariantLayout.MaterialVariant> materialVariants = new LinkedHashMap<>();
        private final Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> cutoutMasks = new LinkedHashMap<>();
        private final Map<Integer, byte[]> lightGrids = new LinkedHashMap<>();
        private final Map<Integer, int[]> biomePalettes = new LinkedHashMap<>();
        private final Map<String, float[]> stageColors = new LinkedHashMap<>();
        private TextureDims blockAtlasDims;
        private final Map<Integer, TextureDims> tierAColorPoolDims = new LinkedHashMap<>();
        private final Map<Integer, TextureDims> bindlessTex2DDims = new LinkedHashMap<>();

        public Builder(int viewportWidth, int viewportHeight, float[] camRelViewProj) {
            if (viewportWidth <= 0 || viewportHeight <= 0) {
                throw new IllegalArgumentException("Viewport must be positive");
            }
            Objects.requireNonNull(camRelViewProj, "camRelViewProj");
            if (camRelViewProj.length != 16) {
                throw new IllegalArgumentException("camRelViewProj must have 16 floats");
            }
            this.viewportWidth = viewportWidth;
            this.viewportHeight = viewportHeight;
            this.camRelViewProj = camRelViewProj.clone();
        }

        public Builder cameraSection(int sx, int sy, int sz) {
            this.camSecX = sx;
            this.camSecY = sy;
            this.camSecZ = sz;
            return this;
        }

        public Builder cameraFrac(float fx, float fy, float fz) {
            this.camFracX = fx;
            this.camFracY = fy;
            this.camFracZ = fz;
            return this;
        }

        public Builder visWindow3x3(long[] vis3x3) {
            Objects.requireNonNull(vis3x3, "vis3x3");
            if (vis3x3.length != 9) {
                throw new IllegalArgumentException("visWindow3x3 must have 9 entries");
            }
            System.arraycopy(vis3x3, 0, this.visWindow3x3, 0, 9);
            return this;
        }

        public Builder visCenterOnly(long centerVis) {
            Arrays.fill(this.visWindow3x3, 0L);
            this.visWindow3x3[4] = centerVis;
            return this;
        }

        public Builder sectionMeta(int ownerSlot, SectionMetaInfo meta) {
            this.sectionMetas.put(ownerSlot, Objects.requireNonNull(meta, "meta"));
            return this;
        }

        public Builder voxelQuad(int ownerSlot, int localIdx, QuadData quad) {
            this.voxelQuads.put(new StaticPrimKey(ownerSlot, localIdx), Objects.requireNonNull(quad, "quad"));
            return this;
        }

        public Builder staticGeneralQuad(
                int ownerSlot, int localIdx, GeneralQuadInfo gq,
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar) {
            StaticPrimKey key = new StaticPrimKey(ownerSlot, localIdx);
            this.staticGeneralQuads.put(key, Objects.requireNonNull(gq, "gq"));
            if (sidecar != null) {
                this.staticSidecars.put(key, sidecar);
            }
            return this;
        }

        public Builder dynamicQuad(int dynamicIdx, GeneralQuadInfo gq) {
            this.dynamicQuads.put(dynamicIdx, Objects.requireNonNull(gq, "gq"));
            return this;
        }

        public Builder material(int matId, MaterialEntryLayout.MaterialEntry entry) {
            this.materials.put(matId, Objects.requireNonNull(entry, "entry"));
            return this;
        }

        public Builder materialVariant(int variantIdx, MaterialVariantLayout.MaterialVariant variant) {
            this.materialVariants.put(variantIdx, Objects.requireNonNull(variant, "variant"));
            return this;
        }

        public Builder macroMask(int maskId, MacroMaskHeaderLayout.MacroMaskEntry mask) {
            this.cutoutMasks.put(maskId, Objects.requireNonNull(mask, "mask"));
            return this;
        }

        public Builder lightGrid(int lightGridSlot, byte[] bytes) {
            this.lightGrids.put(lightGridSlot, Objects.requireNonNull(bytes, "bytes").clone());
            return this;
        }

        public Builder biomePalette(int ownerSlot, int[] argb256) {
            this.biomePalettes.put(ownerSlot, Objects.requireNonNull(argb256, "argb256").clone());
            return this;
        }

        public Builder stageColor(String stageName, float[] rgba) {
            this.stageColors.put(Objects.requireNonNull(stageName, "stageName"),
                    Objects.requireNonNull(rgba, "rgba").clone());
            return this;
        }

        public Builder blockAtlasDims(TextureDims dims) {
            this.blockAtlasDims = dims;
            return this;
        }

        public Builder tierAColorPoolDims(int poolId, TextureDims dims) {
            this.tierAColorPoolDims.put(poolId, Objects.requireNonNull(dims, "dims"));
            return this;
        }

        public Builder bindlessTex2DDims(int bindlessSlot, TextureDims dims) {
            this.bindlessTex2DDims.put(bindlessSlot, Objects.requireNonNull(dims, "dims"));
            return this;
        }

        public PixelXRaySnapshot build() {
            return new PixelXRaySnapshot(this);
        }
    }
}
