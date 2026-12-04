package dev.voxelc.core.arena;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Serializes section geometry, auxiliary pools, and 64-byte {@code SectionMeta} payloads into
 * {@link ArenaPoolBackend}.
 */
final class ArenaSectionPoolWriter {

    private final ArenaPoolBackend backend;
    private final ByteBuffer metaScratch =
            ByteBuffer.allocate(SectionMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);

    ArenaSectionPoolWriter(ArenaPoolBackend backend) {
        this.backend = backend;
    }

    void writeSectionBuffersAndMeta(
            VmaRegionArena.SectionKey key,
            int sectionSlot,
            int voxelOffset,
            int voxelQuadCount,
            ByteBuffer voxelQuads,
            int generalOffset,
            int generalQuadCount,
            ByteBuffer generalQuads,
            ByteBuffer generalLodSidecars,
            boolean occupancyBitmapEnabled,
            ByteBuffer occupancy,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints) {
        if (voxelQuadCount > 0 && voxelQuads != null && voxelQuads.remaining() > 0) {
            backend.writePool(ArenaPoolId.QUAD_DATA, (long) voxelOffset * QuadData.BYTE_SIZE, voxelQuads);
        }
        if (generalQuadCount > 0 && generalQuads != null && generalQuads.remaining() > 0) {
            backend.writePool(ArenaPoolId.STATIC_GENERAL_QUAD,
                    (long) generalOffset * GeneralQuadLayout.BYTE_SIZE, generalQuads);
            if (generalLodSidecars != null && generalLodSidecars.remaining() > 0) {
                backend.writePool(ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR,
                        (long) generalOffset * StaticGeneralLodSidecarLayout.BYTE_SIZE, generalLodSidecars);
            }
        }
        if (occupancyBitmapEnabled) {
            writeSectionAux(ArenaPoolId.OCCUPANCY_BITMAP, sectionSlot, occupancy);
        }
        writeSectionAux(ArenaPoolId.LIGHT_GRID, sectionSlot, lightGrid);
        writeSectionAux(ArenaPoolId.BIOME_PALETTE, sectionSlot, biomePalette);

        SectionMetaLayout.Stream1Bounds safeBounds =
                stream1Bounds != null ? stream1Bounds : SectionMetaLayout.Stream1Bounds.EMPTY;
        SectionMetaLayout.Stream0LayoutHints safeHints =
                stream0Hints != null ? stream0Hints : SectionMetaLayout.Stream0LayoutHints.EMPTY;
        int packedUniformLight = safeHints.uniformLight()
                ? SectionMetaLayout.packUniformLight(
                        safeHints.uniformLightByte() & 0xF,
                        (safeHints.uniformLightByte() >>> 4) & 0xF)
                : 0;
        SectionMetaLayout.SectionMeta meta = new SectionMetaLayout.SectionMeta(
                key.sx(), key.sy(), key.sz(),
                voxelOffset, voxelQuadCount,
                generalOffset, generalQuadCount,
                sectionSlot * SectionMetaLayout.OCCUPANCY_WORDS_PER_SECTION,
                SectionMetaLayout.packLodAndFlags(
                        0, true, hasTranslucent, safeBounds.valid(), safeHints.uniformLight()),
                sectionSlot,
                safeBounds.boundsLow(),
                safeBounds.boundsHigh(),
                safeHints.voxelDirEnd01(),
                safeHints.voxelDirEnd23(),
                safeHints.voxelDirEnd45(),
                packedUniformLight);
        metaScratch.clear();
        SectionMetaLayout.writeTo(meta, metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.SECTION_META, (long) sectionSlot * SectionMetaLayout.BYTE_SIZE, metaScratch);
    }

    void zeroSectionMetaSlot(int sectionSlot) {
        metaScratch.clear();
        SectionMetaLayout.writeZeroed(metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.SECTION_META,
                (long) sectionSlot * SectionMetaLayout.BYTE_SIZE, metaScratch);
    }

    private void writeSectionAux(ArenaPoolId pool, int sectionSlot, ByteBuffer data) {
        if (data != null && data.remaining() > 0) {
            backend.writePool(pool, (long) sectionSlot * pool.elementByteSize(), data);
        }
    }
}
