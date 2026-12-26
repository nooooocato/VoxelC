package dev.voxelc.lod;

import dev.voxelc.schema.layout.SectionMetaLayout;

/** Pre-meshed, pre-packed binary GPU pool payloads ready for direct arena upload (FR-4). */
public record PackedSectionPayload(
        byte[] voxelQuads,
        int voxelQuadCount,
        byte[] generalQuads,
        int generalQuadCount,
        byte[] lightGrid,
        byte[] biomePalette,
        int biomePaletteBytes,
        boolean hasTranslucent,
        short visibilityMask,
        SectionMetaLayout.Stream1Bounds stream1Bounds,
        SectionMetaLayout.Stream0LayoutHints stream0Hints,
        int lodLevel,
        boolean lightOnly,
        boolean fine1mCells,
        int p0GeneralQuadCount) {

    public PackedSectionPayload {
        lodLevel = Math.clamp(lodLevel, 0, SectionMetaLayout.LOD_MASK);
        p0GeneralQuadCount = Math.max(0, Math.min(p0GeneralQuadCount, generalQuadCount));
    }

    public PackedSectionPayload(
            byte[] voxelQuads,
            int voxelQuadCount,
            byte[] generalQuads,
            int generalQuadCount,
            byte[] lightGrid,
            byte[] biomePalette,
            int biomePaletteBytes,
            boolean hasTranslucent,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel,
            boolean lightOnly,
            boolean fine1mCells) {
        this(
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                biomePaletteBytes,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                lightOnly,
                fine1mCells,
                0);
    }

    public PackedSectionPayload(
            byte[] voxelQuads,
            int voxelQuadCount,
            byte[] generalQuads,
            int generalQuadCount,
            byte[] lightGrid,
            byte[] biomePalette,
            int biomePaletteBytes,
            boolean hasTranslucent,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel,
            boolean lightOnly) {
        this(
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                biomePaletteBytes,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                lightOnly,
                false);
    }

    public PackedSectionPayload(
            byte[] voxelQuads,
            int voxelQuadCount,
            byte[] generalQuads,
            int generalQuadCount,
            byte[] lightGrid,
            byte[] biomePalette,
            int biomePaletteBytes,
            boolean hasTranslucent,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel) {
        this(
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                biomePaletteBytes,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                false,
                false);
    }

    public PackedSectionPayload(
            byte[] voxelQuads,
            int voxelQuadCount,
            byte[] generalQuads,
            int generalQuadCount,
            byte[] lightGrid,
            byte[] biomePalette,
            int biomePaletteBytes,
            boolean hasTranslucent,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints) {
        this(
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                biomePaletteBytes,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                0,
                false,
                false);
    }

    public long totalBytes() {
        return (long) voxelQuads.length
                + generalQuads.length
                + lightGrid.length
                + biomePaletteBytes;
    }
}
