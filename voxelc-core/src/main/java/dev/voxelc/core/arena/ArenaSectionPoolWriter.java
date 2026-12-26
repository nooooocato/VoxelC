package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Serializes section geometry, auxiliary pools, and 64-byte {@code SectionMeta} V4 payloads
 * (including multi-slice continuation {@code ownerSlot}s and lighting-only updates) into {@link
 * ArenaPoolBackend}.
 */
final class ArenaSectionPoolWriter {

    static final int BULK_ZERO_SLOTS = 256;
    private static final ByteBuffer ZERO_META_CHUNK =
            ByteBuffer.allocate(BULK_ZERO_SLOTS * SectionMetaLayout.BYTE_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asReadOnlyBuffer();

    private final ArenaPoolBackend backend;
    private final ByteBuffer metaScratch =
            ByteBuffer.allocate(SectionMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);

    ArenaSectionPoolWriter(ArenaPoolBackend backend) {
        this.backend = backend;
    }

    /**
     * Writes Stream 0/1 geometry and shared auxiliary pools once for a section (primary + any
     * continuation slices).
     */
    void writeSectionDataPools(
            int lightGridSlot,
            int biomePaletteSlot,
            int voxelOffset,
            int voxelQuadCount,
            ByteBuffer voxelQuads,
            int generalOffset,
            int generalQuadCount,
            ByteBuffer generalQuads,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette) {
        if (voxelQuadCount > 0 && voxelQuads != null && voxelQuads.remaining() > 0) {
            backend.writePool(
                    ArenaPoolId.QUAD_DATA, (long) voxelOffset * QuadData.BYTE_SIZE, voxelQuads);
        }
        if (generalQuadCount > 0 && generalQuads != null && generalQuads.remaining() > 0) {
            backend.writePool(
                    ArenaPoolId.STATIC_GENERAL_QUAD,
                    (long) generalOffset * GeneralQuadLayout.BYTE_SIZE,
                    generalQuads);
        }
        if (lightGridSlot >= 0) {
            writeSectionAux(ArenaPoolId.LIGHT_GRID, lightGridSlot, lightGrid);
        }
        if (biomePaletteSlot >= 0
                && biomePaletteSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) {
            writeSectionAux(ArenaPoolId.BIOME_PALETTE, biomePaletteSlot, biomePalette);
        }
    }

    /** Writes only the 5,832B {@code LightGrid} for {@code lightGridSlot}. */
    void writeLightGrid(int lightGridSlot, ByteBuffer lightGrid) {
        writeSectionAux(ArenaPoolId.LIGHT_GRID, lightGridSlot, lightGrid);
    }

    /** Writes a contiguous {@code STATIC_GENERAL_QUAD} prefix starting at {@code generalOffset}. */
    void writeGeneralQuads(int generalOffset, ByteBuffer generalQuads) {
        if (generalQuads != null && generalQuads.remaining() > 0) {
            backend.writePool(
                    ArenaPoolId.STATIC_GENERAL_QUAD,
                    (long) generalOffset * GeneralQuadLayout.BYTE_SIZE,
                    generalQuads);
        }
    }

    /** Writes a single 64B {@code SectionMeta} V4 entry at {@code ownerSlot}. */
    void writeSectionMeta(int ownerSlot, SectionMetaLayout.SectionMeta meta) {
        metaScratch.clear();
        SectionMetaLayout.writeTo(meta, metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(
                ArenaPoolId.SECTION_META,
                (long) ownerSlot * SectionMetaLayout.BYTE_SIZE,
                metaScratch);
    }

    void zeroSectionMetaSlot(int sectionSlot) {
        metaScratch.clear();
        SectionMetaLayout.writeZeroed(metaScratch, 0);
        metaScratch.position(0).limit(SectionMetaLayout.BYTE_SIZE);
        backend.writePool(
                ArenaPoolId.SECTION_META,
                (long) sectionSlot * SectionMetaLayout.BYTE_SIZE,
                metaScratch);
    }

    /**
     * Zeroes a contiguous range {@code [startSlot .. startSlot + slotCount)} of {@code SectionMeta}
     * slots in ascending {@code BULK_ZERO_SLOTS}-slot chunks, avoiding O(N^2) per-slot overlap
     * scans in {@code RingStagingBelt} during world unload / shutdown.
     */
    void zeroSectionMetaRange(int startSlot, int slotCount) {
        int remaining = slotCount;
        int cur = startSlot;
        while (remaining > 0) {
            int chunk = Math.min(BULK_ZERO_SLOTS, remaining);
            ByteBuffer slice = ZERO_META_CHUNK.slice(0, chunk * SectionMetaLayout.BYTE_SIZE);
            backend.writePool(
                    ArenaPoolId.SECTION_META, (long) cur * SectionMetaLayout.BYTE_SIZE, slice);
            cur += chunk;
            remaining -= chunk;
        }
    }

    private void writeSectionAux(ArenaPoolId pool, int sectionSlot, ByteBuffer data) {
        if (data != null && data.remaining() > 0) {
            backend.writePool(pool, (long) sectionSlot * pool.elementByteSize(), data);
        }
    }
}
