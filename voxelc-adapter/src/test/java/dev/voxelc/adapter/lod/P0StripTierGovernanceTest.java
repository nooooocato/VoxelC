package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.*;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * TDD contract tests for Track U3.1 FR-4.3 TLSF-legal Stream-1 stripping:
 *
 * <ul>
 *   <li>Tracks {@code slotP0Count[]} purely in RAM ({@code SectionMeta.reserved.y} untouched).
 *   <li>Tier-A ({@code >= 72%}) frees {@code slotP0Count == 0} slabs whole, protecting {@code P0}
 *       glass.
 *   <li>Tier-B ({@code >= 78%}) copies {@code [0 .. p0Count)} into a fresh compact slab and frees
 *       the entire unmodified {@code (oldGenOffset, oldGenCount)} via {@code N+3 deferredFreeRing}
 *       with {@code 0} {@link SizeClassSlabAllocator} offset mismatch exceptions.
 *   <li>{@code >= 85%} or un-compactable pure-{@code P0} triggers Stream-0 {@code MAT_CLASS_GLASS}
 *       fallback with {@code 0} sky-holes and {@code 0} allocator crashes.
 * </ul>
 */
final class P0StripTierGovernanceTest {

    private static SectionUploadPayload makeMixedPayload(
            int sx,
            int sy,
            int sz,
            int lod,
            int voxelQuads,
            int p0Count,
            int totalGeneralQuads,
            long frame) {
        ByteBuffer vBuf =
                ByteBuffer.allocate(Math.max(1, voxelQuads) * QuadData.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < voxelQuads; i++) {
            vBuf.putInt(QuadData.packWord0Raw(0, 0, 0, 1, 1, QuadDirection.UP.dir(), 0xF0, false));
            vBuf.putInt(1);
        }
        vBuf.flip();
        ByteBuffer gBuf =
                ByteBuffer.allocate(totalGeneralQuads * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < totalGeneralQuads; i++) {
            float tag = (float) (i + 1);
            int meta =
                    (i < p0Count)
                            ? GeneralQuadLayout.LAYER_TRANSLUCENT
                            : GeneralQuadLayout.LAYER_CUTOUT;
            GeneralQuadLayout.GeneralQuad q =
                    new GeneralQuadLayout.GeneralQuad(
                            tag,
                            4.0f,
                            4.0f,
                            meta,
                            2.0f,
                            0f,
                            0f,
                            0xFFFFFFFF,
                            0f,
                            2.0f,
                            0f,
                            0xF0,
                            0f,
                            0f,
                            1f,
                            0f,
                            0f,
                            1f,
                            0,
                            0);
            GeneralQuadLayout.writeTo(q, gBuf, i * GeneralQuadLayout.BYTE_SIZE);
        }
        gBuf.limit(totalGeneralQuads * GeneralQuadLayout.BYTE_SIZE);
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frame,
                        _ -> true,
                        k -> Math.abs(k.sx()))
                .lodLevel(lod)
                .nodeShift(0)
                .voxelQuads(vBuf, voxelQuads)
                .generalQuads(gBuf, totalGeneralQuads)
                .p0GeneralQuadCount(p0Count)
                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                .build();
    }

    @Test
    void tierAProtectsP0AndTierBCompactsPrefixViaWholeSlabDeferredFreeWithZeroSlabErrors() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Compact 1,000-quad general pool so utilization hits >= 72% (Tier-A) and >= 78% (Tier-B)
        // cleanly.
        VmaBufferFactory.ArenaCapacityConfig cfg =
                new VmaBufferFactory.ArenaCapacityConfig(10_000, 1_000, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            // Seed 1 LOD 0 section using 400 general quads (40%), so freeAboveLod0=600 and
            // globalLod12Quota=420.
            VmaRegionArena.ResidentSection lod0 =
                    arena.uploadSection(makeMixedPayload(0, 4, 0, 0, 8, 0, 400, 1L));
            VmaRegionArena.ResidentSection mixedGlass =
                    arena.uploadSection(makeMixedPayload(10, 4, 0, 1, 8, 40, 200, 1L));
            VmaRegionArena.ResidentSection floraOnly =
                    arena.uploadSection(makeMixedPayload(20, 4, 0, 1, 8, 0, 160, 1L));
            assertNotNull(lod0);
            assertNotNull(mixedGlass);
            assertNotNull(floraOnly);
            // Total general = 400 + 200 + 160 = 760 / 1,000 (76% >= 72% Tier-A).
            assertEquals(40, arena.sectionP0CountAtSlot(mixedGlass.sectionSlot()));
            assertEquals(0, arena.sectionP0CountAtSlot(floraOnly.sectionSlot()));

            // Reserved field inside SectionMeta MUST stay BIOME_PALETTE_SLOT_NONE (0 B VRAM
            // change!).
            int uniformWord =
                    arena.sectionMetaAtSlot(mixedGlass.sectionSlot()).uniformLightAndReserved();
            assertEquals(
                    SectionMetaLayout.BIOME_PALETTE_SLOT_NONE,
                    SectionMetaLayout.unpackBiomePaletteSlot(uniformWord));

            // Tier-A strip (GENERAL_QUADS = 76% >= 72%): must strip floraOnly whole while
            // protecting mixedGlass!
            int strippedA =
                    assertDoesNotThrow(() ->
                            arena.stripLodGeneralQuadsInPlace(
                                    120, false, null, null, 0, null, null));
            assertEquals(1, strippedA);
            assertEquals(
                    0,
                    arena.findSection(floraOnly.key()).orElseThrow().generalQuadCount(),
                    "Tier-A must free slotP0Count == 0 slabs whole");
            assertEquals(
                    200,
                    arena.findSection(mixedGlass.key()).orElseThrow().generalQuadCount(),
                    "Tier-A must leave slotP0Count > 0 intact");

            // Drain N+3 frees and upload another mixed slot so GENERAL_QUADS hits 800/1000 (80% >=
            // 78% Tier-B!).
            arena.drainDeferredFrees(6L);
            VmaRegionArena.ResidentSection mixedGlass2 =
                    arena.uploadSection(makeMixedPayload(12, 4, 0, 1, 8, 40, 200, 6L));
            assertNotNull(mixedGlass2);
            // Total general = 400 (LOD 0) + 200 (mixed1) + 200 (mixed2) = 800 / 1,000 (80% >= 78%).
            int strippedB =
                    assertDoesNotThrow(() ->
                            arena.stripLodGeneralQuadsInPlace(
                                    100, false, null, null, 0, null, null));
            assertTrue(strippedB >= 1, "Tier-B must compact-strip P1..P3 from mixed P0 section");
            VmaRegionArena.ResidentSection compacted =
                    arena.findSection(mixedGlass2.key())
                            .map(s ->
                                    s.generalQuadCount() == 40
                                            ? s
                                            : arena.findSection(mixedGlass.key()).orElseThrow())
                            .orElseThrow();
            assertEquals(
                    40,
                    compacted.generalQuadCount(),
                    "Tier-B compacted slot must retain exact [0..p0Count) P0 general quads");
            assertEquals(40, arena.sectionP0CountAtSlot(compacted.sectionSlot()));

            // Drain N+3 deferred frees across 4 frames -> must free unmodified whole old slab with
            // 0 IllegalArgumentException!
            assertDoesNotThrow(() -> arena.drainDeferredFrees(12L));
        }
    }

    @Test
    void
            emergencyFallbackAt85PctMarksPureP0SlotsAndReplacesViaUploadSectionAndRetireNodesWithoutSkyHoles() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cfg =
                new VmaBufferFactory.ArenaCapacityConfig(10_000, 1_000, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            // Seed 1 LOD 0 section using 700 general quads (70%), then pure-P0 section using 160
            // quads -> 86% >= 85%.
            VmaRegionArena.ResidentSection lod0 =
                    arena.uploadSection(makeMixedPayload(0, 4, 0, 0, 8, 0, 700, 1L));
            VmaRegionArena.ResidentSection pureP0 =
                    arena.uploadSection(makeMixedPayload(5, 4, 0, 1, 0, 160, 160, 1L));
            assertNotNull(lod0);
            assertNotNull(pureP0);
            assertTrue(arena.generalPoolUtilizationPct() >= 85);

            // At >= 85% or when compacting a pure-P0 section (p0Count == generalQuadCount),
            // fallback kicks in cleanly.
            int stripped =
                    assertDoesNotThrow(() ->
                            arena.stripLodGeneralQuadsInPlace(
                                    100, false, null, null, 0, null, null));
            assertTrue(stripped >= 1 || arena.isSlotNeedingP0Stream0Fallback(pureP0.sectionSlot()));
            assertDoesNotThrow(() -> arena.drainDeferredFrees(10L));

            // Live uploadSection + retireNodes replacement with synthesized Stream-0 glass keeps 0
            // sky-holes & frees GeneralQuads.
            int[] p0Card = {
                MacroCard16.packW0(4, 4, 4, 0, 0),
                MacroCard16.packW1(8, 8, 5, 1, true, false),
                MacroCard16.packW2(0xFFFFFF, 0),
                MacroCard16.packW3(
                        15, 0, 0, 0, 0, MacroCard16.PRIO_P0_GLASS_PORTAL, 0, false, false, 1)
            };
            int[] glassQuads =
                    MacroCard16.synthesizeStream0GlassQuadsFromP0Cards(p0Card, 1, new int[0]);
            ByteBuffer vBuf =
                    ByteBuffer.allocate(glassQuads.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int w : glassQuads) {
                vBuf.putInt(w);
            }
            vBuf.flip();
            SectionUploadPayload fallbackPayload =
                    SectionUploadPayload.builder(pureP0.key(), 11L, _ -> true, _ -> 0)
                            .lodLevel(1)
                            .voxelQuads(vBuf, glassQuads.length / 2)
                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                            .build();
            VmaRegionArena.ResidentSection replaced = arena.uploadSection(fallbackPayload);
            assertNotNull(replaced, "COW uploadSection fallback replacement must succeed");
            assertTrue(
                    arena.findSection(pureP0.key()).orElseThrow().voxelQuadCount() > 0,
                    "Stream-0 MAT_CLASS_GLASS fallback leaves 0 sky-holes");
            assertEquals(0, arena.findSection(pureP0.key()).orElseThrow().generalQuadCount());
            assertDoesNotThrow(() -> arena.drainDeferredFrees(15L));

            // Explicit N+3 retirement via live retireNodes path cleans up cleanly with 0 allocator
            // exceptions.
            assertEquals(1, arena.retireNodes(new long[] {fallbackPayload.nodeKey()}));
            assertTrue(arena.findSection(pureP0.key()).isEmpty());
            assertDoesNotThrow(() -> arena.drainDeferredFrees(19L));
        }
    }
}
