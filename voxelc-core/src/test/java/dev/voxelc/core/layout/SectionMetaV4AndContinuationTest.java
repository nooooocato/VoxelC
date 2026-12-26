package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies Phase 1 FR-1 contracts: 64B {@code SectionMeta} V4 ({@code +28 packedModifyStamps},
 * 24-bit {@code biomePaletteSlot}, {@code fadePhase8/fadeIn}, {@code LOD 0..7}), {@code
 * QuadData.FLAG_FLORA_SPLAT}, monotonic {@code worldFrame16} stamping, {@code
 * updateSectionLighting}, and CPU error-partitioned continuation {@code ownerSlot} slices for
 * {@code >65,535}-quad sections.
 */
final class SectionMetaV4AndContinuationTest {

    private static final class SpyArenaBackend implements ArenaPoolBackend {
        final Map<ArenaPoolId, ByteBuffer> pools = new EnumMap<>(ArenaPoolId.class);
        final List<Long> lightGridWriteOffsets = new ArrayList<>();
        final List<Long> biomePaletteWriteOffsets = new ArrayList<>();
        int worldFrame16 = 1;

        @Override
        public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
            pools.put(pool, ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN));
        }

        @Override
        public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
            if (pool == ArenaPoolId.LIGHT_GRID) {
                lightGridWriteOffsets.add(dstByteOffset);
            } else if (pool == ArenaPoolId.BIOME_PALETTE) {
                biomePaletteWriteOffsets.add(dstByteOffset);
            }
            ByteBuffer dst = pools.get(pool);
            if (dst != null && dstByteOffset + src.remaining() <= dst.capacity()) {
                ByteBuffer dup = src.slice();
                dst.duplicate().position((int) dstByteOffset).put(dup);
            }
        }

        @Override
        public int currentWorldFrame16() {
            return worldFrame16;
        }

        @Override
        public void destroyAll() {
            pools.clear();
        }
    }

    @Test
    void sectionMetaV4PacksModifyStampsBiomePaletteSlotLodAndFadeBitsWithin64Bytes() {
        assertEquals(64, SectionMetaLayout.BYTE_SIZE);
        assertEquals(28, SectionMetaLayout.OFFSET_PACKED_MODIFY_STAMPS);
        assertEquals(0xFFFFFF, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);

        int stamps = SectionMetaLayout.packModifyStamps(0x1234, 0xABCD);
        assertEquals(0x1234, SectionMetaLayout.unpackGeoModifyFrame16(stamps));
        assertEquals(0xABCD, SectionMetaLayout.unpackLightModifyFrame16(stamps));
        int updatedLight = SectionMetaLayout.withLightModifyFrame16(stamps, 0xCAFE);
        assertEquals(0x1234, SectionMetaLayout.unpackGeoModifyFrame16(updatedLight));
        assertEquals(0xCAFE, SectionMetaLayout.unpackLightModifyFrame16(updatedLight));

        int packedUniformAndBiome = SectionMetaLayout.packUniformLightAndBiomeSlot(9, 14, 123_456);
        assertEquals(9, SectionMetaLayout.unpackUniformBlockLight(packedUniformAndBiome));
        assertEquals(14, SectionMetaLayout.unpackUniformSkyLight(packedUniformAndBiome));
        assertEquals(123_456, SectionMetaLayout.unpackBiomePaletteSlot(packedUniformAndBiome));

        int sentinelBiome =
                SectionMetaLayout.packUniformLightAndBiomeSlot(
                        0, 15, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
        assertEquals(0, SectionMetaLayout.unpackUniformBlockLight(sentinelBiome));
        assertEquals(15, SectionMetaLayout.unpackUniformSkyLight(sentinelBiome));
        assertEquals(
                SectionMetaLayout.BIOME_PALETTE_SLOT_NONE,
                SectionMetaLayout.unpackBiomePaletteSlot(sentinelBiome));

        int lodAndFlags = SectionMetaLayout.packLodAndFlags(5, true, true, true, false, true);
        assertEquals(5, SectionMetaLayout.unpackLod(lodAndFlags));
        assertTrue(SectionMetaLayout.isActive(lodAndFlags));
        assertTrue(SectionMetaLayout.hasTranslucent(lodAndFlags));
        assertTrue(SectionMetaLayout.hasStream1Bounds(lodAndFlags));
        assertFalse(SectionMetaLayout.hasUniformLight(lodAndFlags));
        assertTrue(SectionMetaLayout.isContinuationSlice(lodAndFlags));
        assertEquals(0, lodAndFlags >>> 8);
    }

    @Test
    void quadDataPacksFloraSplatFlagInBit17WithoutCollidingWithExistingFields() {
        QuadData normal =
                new QuadData(3, 7, 11, 4, 5, QuadDirection.UP, 3, 2, 1, 0, true, 1234, true, 77);
        assertFalse(normal.floraSplat());
        assertEquals(0, normal.packWord1() & QuadData.FLAG_FLORA_SPLAT);

        QuadData splat =
                new QuadData(
                        3, 7, 11, 4, 5, QuadDirection.UP, 3, 2, 1, 0, true, 1234, true, 77, true);
        assertTrue(splat.floraSplat());
        assertEquals(QuadData.FLAG_FLORA_SPLAT, splat.packWord1() & QuadData.FLAG_FLORA_SPLAT);
        assertEquals(splat, QuadData.unpack(splat.packWord0(), splat.packWord1()));
    }

    @Test
    void
            denseSectionOver65535QuadsPartitionsIntoContinuationOwnerSlotsSharingLightGridAndUpdatingStamps() {
        SpyArenaBackend backend = new SpyArenaBackend();
        backend.worldFrame16 = 42;
        // general capacity = quadCapacity / 4 -> 800_000 / 4 = 200_000 general quads
        VmaRegionArena arena = new VmaRegionArena(backend, 800_000, 16);

        int voxelCount = 128;
        int generalCount = 140_000; // 65535 + 65535 + 8930 = 3 slices
        ByteBuffer voxelBuf =
                ByteBuffer.allocate(voxelCount * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer generalBuf =
                ByteBuffer.allocate(generalCount * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightBuf =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer biomeBuf =
                ByteBuffer.allocate(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);

        VmaRegionArena.SectionKey key = new VmaRegionArena.SectionKey(2, 4, -3);
        VmaRegionArena.ResidentSection res =
                arena.uploadSection(
                        SectionUploadPayload.builder(key, 10L, _ -> true, _ -> 0)
                                .voxelQuads(voxelBuf, voxelCount)
                                .generalQuads(generalBuf, generalCount)
                                .lightGrid(lightBuf)
                                .biomePalette(biomeBuf)
                                .lodLevel(0)
                                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                .build());

        assertNotNull(res);
        int primarySlot = res.sectionSlot();
        int[] contSlots = arena.continuationSlots(primarySlot);
        assertEquals(
                2,
                contSlots.length,
                "140,000 general quads require Slice 0 + 2 continuation slices");

        // Exactly 1 LightGrid and 1 BiomePalette upload (shared, zero duplication!)
        assertEquals(
                List.of((long) primarySlot * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION),
                backend.lightGridWriteOffsets);
        assertEquals(
                List.of((long) primarySlot * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION),
                backend.biomePaletteWriteOffsets);

        ByteBuffer metaPool = backend.pools.get(ArenaPoolId.SECTION_META);
        SectionMetaLayout.SectionMeta m0 =
                SectionMetaLayout.readFrom(metaPool, primarySlot * SectionMetaLayout.BYTE_SIZE);
        SectionMetaLayout.SectionMeta m1 =
                SectionMetaLayout.readFrom(metaPool, contSlots[0] * SectionMetaLayout.BYTE_SIZE);
        SectionMetaLayout.SectionMeta m2 =
                SectionMetaLayout.readFrom(metaPool, contSlots[1] * SectionMetaLayout.BYTE_SIZE);

        // Zero dropped quads across slices, each slice strictly <= 65,535
        assertEquals(voxelCount, m0.voxelQuadCount());
        assertEquals(0, m1.voxelQuadCount());
        assertEquals(0, m2.voxelQuadCount());
        assertEquals(65_535, m0.generalQuadCount());
        assertEquals(65_535, m1.generalQuadCount());
        assertEquals(8_930, m2.generalQuadCount());
        assertEquals(
                generalCount,
                m0.generalQuadCount() + m1.generalQuadCount() + m2.generalQuadCount());
        assertEquals(m0.generalQuadOffset() + 65_535, m1.generalQuadOffset());
        assertEquals(m1.generalQuadOffset() + 65_535, m2.generalQuadOffset());

        // Shared sectionCoord, lightGridSlot, biomePaletteSlot, and worldFrame16 stamps
        for (SectionMetaLayout.SectionMeta m : List.of(m0, m1, m2)) {
            assertEquals(2, m.sectionX());
            assertEquals(4, m.sectionY());
            assertEquals(-3, m.sectionZ());
            assertEquals(primarySlot, m.lightGridSlot());
            assertEquals(
                    primarySlot,
                    SectionMetaLayout.unpackBiomePaletteSlot(m.uniformLightAndReserved()));
            assertEquals(42, SectionMetaLayout.unpackGeoModifyFrame16(m.packedModifyStamps()));
            assertEquals(42, SectionMetaLayout.unpackLightModifyFrame16(m.packedModifyStamps()));
            assertTrue(SectionMetaLayout.isActive(m.lodAndFlags()));
        }
        assertFalse(SectionMetaLayout.isContinuationSlice(m0.lodAndFlags()));
        assertTrue(SectionMetaLayout.isContinuationSlice(m1.lodAndFlags()));
        assertTrue(SectionMetaLayout.isContinuationSlice(m2.lodAndFlags()));

        // Lighting-only update writes LightGrid ONCE and updates lightModifyFrame16 across all
        // slices
        backend.worldFrame16 = 99;
        assertTrue(
                arena.updateSectionLighting(
                        key, lightBuf, new SectionMetaLayout.LightUniformity(true, 0xF5), 11L));
        assertEquals(
                2,
                backend.lightGridWriteOffsets.size(),
                "updateSectionLighting must write LightGrid exactly once");
        for (int slot : new int[] {primarySlot, contSlots[0], contSlots[1]}) {
            SectionMetaLayout.SectionMeta updated =
                    SectionMetaLayout.readFrom(metaPool, slot * SectionMetaLayout.BYTE_SIZE);
            assertEquals(
                    42, SectionMetaLayout.unpackGeoModifyFrame16(updated.packedModifyStamps()));
            assertEquals(
                    99, SectionMetaLayout.unpackLightModifyFrame16(updated.packedModifyStamps()));
            assertTrue(SectionMetaLayout.hasUniformLight(updated.lodAndFlags()));
            assertEquals(
                    5,
                    SectionMetaLayout.unpackUniformBlockLight(updated.uniformLightAndReserved()));
            assertEquals(
                    15, SectionMetaLayout.unpackUniformSkyLight(updated.uniformLightAndReserved()));
            assertEquals(
                    primarySlot,
                    SectionMetaLayout.unpackBiomePaletteSlot(updated.uniformLightAndReserved()));
        }

        // Visibility traverser emits Slice 0 + both continuation slots
        float[] openFrustum = new float[24];
        for (int p = 0; p < 6; p++) {
            openFrustum[p * 4 + 3] = 10_000.0f;
        }
        SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
        int[] outSlots = new int[16];
        int emitted =
                traverser.traverse(
                        arena, CameraView.of(32.0, 64.0, -48.0, openFrustum, 8, 16), outSlots);
        assertEquals(3, emitted);
        assertEquals(primarySlot, outSlots[0]);
        assertEquals(contSlots[0], outSlots[1]);
        assertEquals(contSlots[1], outSlots[2]);

        // Shrink re-upload (3 slices -> 1 slice) must clear old continuation slot tracking so no
        // phantom slots emit
        backend.worldFrame16 = 0; // wraparound frame 0 must NOT fall back to frameIndex=65535
        ByteBuffer smallGenBuf =
                ByteBuffer.allocate(32 * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        VmaRegionArena.ResidentSection shrunk =
                arena.uploadSection(
                        SectionUploadPayload.builder(key, 65_535L, _ -> true, _ -> 0)
                                .voxelQuads(voxelBuf, voxelCount)
                                .generalQuads(smallGenBuf, 32)
                                .lightGrid(lightBuf)
                                .biomePalette(biomeBuf)
                                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                .build());
        assertNotNull(shrunk);
        int shrunkSlot = shrunk.sectionSlot();
        assertTrue(shrunkSlot != primarySlot, "COW N+3 shrink re-upload allocates fresh ownerSlot");
        assertEquals(0, arena.continuationSlots(shrunkSlot).length);
        assertFalse(
                arena.isActive(primarySlot),
                "Replaced primary slot must immediately drop from CPU dispatch");
        assertFalse(
                arena.isActive(contSlots[0]),
                "Replaced continuation slot 0 must be inactive after shrink re-upload");
        assertFalse(
                arena.isActive(contSlots[1]),
                "Replaced continuation slot 1 must be inactive after shrink re-upload");
        SectionMetaLayout.SectionMeta shrunkMeta =
                SectionMetaLayout.readFrom(metaPool, shrunkSlot * SectionMetaLayout.BYTE_SIZE);
        assertEquals(
                0,
                SectionMetaLayout.unpackGeoModifyFrame16(shrunkMeta.packedModifyStamps()),
                "worldFrame16 wraparound to 0 must be preserved without falling back to frameIndex");
        int emittedAfterShrink =
                traverser.traverse(
                        arena,
                        CameraView.of(32.0, 64.0, -48.0, openFrustum, 8, 16, true, false),
                        outSlots);
        assertEquals(
                1,
                emittedAfterShrink,
                "emitFrustumBatch must emit only Slice 0 after shrink re-upload");
        assertEquals(shrunkSlot, outSlots[0]);

        // Eviction retires remaining ownerSlot; draining at frameIndex + 3 frees & zeroes all
        // retired slots
        assertTrue(arena.evictSection(key));
        assertEquals(2, arena.drainDeferredFrees(65_538L));
        for (int slot : new int[] {primarySlot, contSlots[0], contSlots[1], shrunkSlot}) {
            SectionMetaLayout.SectionMeta cleared =
                    SectionMetaLayout.readFrom(metaPool, slot * SectionMetaLayout.BYTE_SIZE);
            assertFalse(SectionMetaLayout.isActive(cleared.lodAndFlags()));
        }
        assertEquals(0, arena.residentCount());
        assertEquals(0, arena.allocatedGeneralQuadSlots());
        assertEquals(0, arena.allocatedVoxelQuadSlots());
    }
}
