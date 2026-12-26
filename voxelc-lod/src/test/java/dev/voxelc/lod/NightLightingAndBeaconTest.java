package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L0 contract tests for Track {@code U3.1} {@code FR-5} {@code GOAL-5}:
 *
 * <ul>
 *   <li>Dual {@code (selfEmit4, haloBlk4)} rollup preserving {@code emit >= 3} cave glow and
 *       village street halos while decaying isolated lone torches {@code -2} per octave.
 *   <li>{@code P1} {@code EMISSIVE_FIXTURE} lanterns/torches ({@code emit >= 4}, exempt from {@code
 *       < 6}-card dust cull and never downgraded/duplicated into {@code P3}).
 *   <li>Sky-unobstructed beacon anchor extraction ({@code <= 8/page}), zero {@code MacroCard16}
 *       beacon emission, {@link VclodV5Codec} binary round-trip ({@code 0 B} overhead when empty),
 *       and camera-facing dynamic Stream-2 beam quad emission ({@code LOD 1..4} up to {@code Y =
 *       320}).
 * </ul>
 */
final class NightLightingAndBeaconTest {

    private static final int STONE = 1;
    private static final int TORCH = 2;
    private static final int LANTERN = 3;
    private static final int POPPY = 4;
    private static final int BEACON = 5;
    private static final int BLUE_GLASS = 6;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF7D7D7D,
                0f,
                0f);
        b.set(
                TORCH,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.EMISSIVE_FIXTURE.mask(),
                14,
                0,
                0.25f,
                20,
                0,
                0xFFFFD26A,
                0.6f,
                0.3f);
        b.set(
                LANTERN,
                BlockStateFlagBit.EMISSIVE_FIXTURE.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.PERFORATED_SOLID.mask(),
                15,
                0,
                0.45f,
                21,
                0,
                0xFFFFE088,
                0f,
                0f);
        b.set(
                POPPY,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.30f,
                30,
                0,
                0xFFE03030,
                0.5f,
                0.4f);
        b.set(
                BEACON,
                BlockStateFlagBit.BEACON_EMITTER.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.STATIC_BE_PROXY.mask(),
                15,
                0,
                1.0f,
                40,
                0,
                0xFF9BEFFF,
                0f,
                0f);
        b.set(
                BLUE_GLASS,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.30f,
                50,
                0,
                0xFF3366FF,
                0f,
                0f);
        return b.build();
    }

    private static VoxelSectionSnapshot snapshotWith(int[] blockIds, byte[] packedLight) {
        byte[] light =
                packedLight != null ? packedLight : new byte[VoxelSectionSnapshot.HALO_VOLUME];
        if (packedLight == null) {
            Arrays.fill(light, (byte) 0xF0);
        }
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(biomes, 1);
        return new VoxelSectionSnapshot(
                0, 0, 0, 1L, 1L, false, 0x3F, true, blockIds, light, biomes);
    }

    @Test
    void dualSelfEmitAndHaloBlkRollupPreservesCaveGlowStreetHalosAndDecaysLoneTorches() {
        BlockStateDescriptorTable desc = descriptors();

        // 1. Cave glow (blockLight == 3, selfEmit == 0) + enclosed dark cave walls -> preserved
        // across LOD 1..4!
        int[] caveBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] caveLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(caveLight, (byte) 0x00);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                caveBlocks[VoxelSectionSnapshot.index(x, 0, z)] = STONE;
                caveLight[VoxelSectionSnapshot.index(x, 1, z)] =
                        (byte) 0x03; // sky=0, blk=3 cave glow above floor!
            }
        }
        VoxelSectionSnapshot caveSnap = snapshotWith(caveBlocks, caveLight);
        MacroCellAggregator.MacroCellGridSoa caveLod1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        caveSnap,
                        1,
                        desc,
                        0xFF66AA44,
                        0xFF559933,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        boolean anyCaveHalo3 = false;
        for (int i = 0; i < 512; i++) {
            if (caveLod1.isSolid(i) && caveLod1.haloBlkLight(i) >= 3) {
                anyCaveHalo3 = true;
                break;
            }
        }
        assertTrue(
                anyCaveHalo3,
                "LOD 1 cave floor adjacent to blockLight == 3 must capture haloBlk >= 3");

        byte[] sidecar = VolumetricSidecar.extractFromLod1Grid(caveLod1, true, false);
        assertTrue(sidecar.length > 0, "Lit cave LOD 1 must emit sidecar carrying haloBlk4");
        MacroCellAggregator.MacroCellGridSoa hydrated =
                new MacroCellAggregator.MacroCellGridSoa(512);
        hydrated.reset(1, 8, 2);
        VclodV5Codec.hydrateGridFromSidecar(sidecar, hydrated, 10, 0xFF3F76E4);
        boolean anyHydratedHalo3 = false;
        for (int i = 0; i < 512; i++) {
            if (hydrated.haloBlkLight(i) >= 3) {
                anyHydratedHalo3 = true;
                break;
            }
        }
        assertTrue(anyHydratedHalo3, "VolumetricSidecar hydration must restore haloBlk >= 3");

        MacroCellAggregator.MacroCellGridSoa caveLod2 =
                PorterDuffPyramidRollup.rollup2x2x2(caveLod1, 2);
        MacroCellAggregator.MacroCellGridSoa caveLod3 =
                PorterDuffPyramidRollup.rollup2x2x2(caveLod2, 3);
        MacroCellAggregator.MacroCellGridSoa caveLod4 =
                PorterDuffPyramidRollup.rollup2x2x2(caveLod3, 4);
        MacroVoxelDownsampler.DownsampledSection caveLod4Meshed =
                MacroSectionMesher.emitMacroSectionSoa(
                        4, caveLod4, null, desc, null, 0xFF66AA44, 0xFF559933, false);
        assertTrue(
                (caveLod4Meshed.uniformLight() & 0xF) >= 3,
                "Rolled-up LOD 4 cave glow (emit=3) must keep uniform block light >= 3, got "
                        + (caveLod4Meshed.uniformLight() & 0xF));

        // 2. Village street halo (8 lit ground cells haloBlk=10, cluster >= 3) vs Lone torch
        // (-2/octave decay):
        MacroCellAggregator.MacroCellGridSoa villageLod1 =
                new MacroCellAggregator.MacroCellGridSoa(512);
        villageLod1.reset(1, 8, 2);
        int stoneFlag = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
        for (int z = 0; z < 8; z++) {
            for (int x = 0; x < 8; x++) {
                int idx = villageLod1.index(x, 0, z);
                villageLod1.setUniformMats(idx, 10, 10, 0);
                villageLod1.setCellMetrics(
                        idx,
                        stoneFlag,
                        0xFFFFFFFF,
                        0xFFFFFFFF,
                        0xFF7D7D7D,
                        3,
                        10,
                        10,
                        2,
                        0,
                        0,
                        1.0f,
                        1.0f,
                        0f,
                        0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        0.0f);
            }
        }
        MacroCellAggregator.MacroCellGridSoa villageLod2 =
                PorterDuffPyramidRollup.rollup2x2x2(villageLod1, 2);
        assertEquals(
                10,
                villageLod2.emittedLight(villageLod2.index(0, 0, 0)),
                "Clustered village lamps (cluster >= 3) must preserve selfEmit without lone-torch decay");
        assertTrue(
                villageLod2.haloBlkLight(villageLod2.index(0, 0, 0)) >= 8,
                "Village street halo must remain bright after area-weighted rollup");

        MacroCellAggregator.MacroCellGridSoa loneLod1 =
                new MacroCellAggregator.MacroCellGridSoa(512);
        loneLod1.reset(1, 8, 2);
        for (int z = 0; z < 8; z++) {
            for (int x = 0; x < 8; x++) {
                int idx = loneLod1.index(x, 0, z);
                int se = (x == 0 && z == 0) ? 14 : 0;
                int hl = (x == 0 && z == 0) ? 14 : 0;
                int cl = (x == 0 && z == 0) ? 1 : 0;
                loneLod1.setUniformMats(idx, 10, 10, 0);
                loneLod1.setCellMetrics(
                        idx,
                        stoneFlag,
                        0xFFFFFFFF,
                        0xFFFFFFFF,
                        0xFF7D7D7D,
                        3,
                        se,
                        hl,
                        cl,
                        0,
                        0,
                        1.0f,
                        1.0f,
                        0f,
                        0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        0.0f);
            }
        }
        MacroCellAggregator.MacroCellGridSoa loneLod2 =
                PorterDuffPyramidRollup.rollup2x2x2(loneLod1, 2);
        MacroCellAggregator.MacroCellGridSoa loneLod3 =
                PorterDuffPyramidRollup.rollup2x2x2(loneLod2, 3);
        MacroCellAggregator.MacroCellGridSoa loneLod4 =
                PorterDuffPyramidRollup.rollup2x2x2(loneLod3, 4);
        assertEquals(
                12,
                loneLod2.emittedLight(loneLod2.index(0, 0, 0)),
                "Lone torch must decay -2 at LOD 2");
        assertEquals(
                10,
                loneLod3.emittedLight(loneLod3.index(0, 0, 0)),
                "Lone torch must decay -2 at LOD 3");
        assertEquals(
                8,
                loneLod4.emittedLight(loneLod4.index(0, 0, 0)),
                "Lone torch must decay -2 at LOD 4");
    }

    @Test
    void p1EmissiveFixturesExemptFromDustCullAndNotDuplicatedAsP3() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[VoxelSectionSnapshot.index(x, 0, z)] = STONE;
            }
        }
        // Only 2 emissive fixtures (strictly < 6 dust cull threshold!) and 1 P3 poppy.
        blocks[VoxelSectionSnapshot.index(2, 1, 2)] = TORCH;
        blocks[VoxelSectionSnapshot.index(6, 1, 6)] = LANTERN;
        blocks[VoxelSectionSnapshot.index(10, 1, 10)] = POPPY;

        VoxelSectionSnapshot snap = snapshotWith(blocks, null);
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF66AA44,
                        0xFF559933,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult res =
                MacroStream1ProxyExtractor.extract(1, snap, grid, desc, 0xFF66AA44, 0xFF559933);

        int p1Count = 0;
        int p3Count = 0;
        int[] cards = res.cards4();
        for (int i = 0; i < res.cardCount(); i++) {
            int w3 = cards[i * MacroCard16.INT_STRIDE + 3];
            int prio = MacroCard16.unpackPrio2(w3);
            if (prio == MacroCard16.PRIO_P1_FENCE_GRATE) {
                p1Count++;
                assertTrue(
                        MacroCard16.unpackEmissive(w3), "P1 fixture card must be marked emissive");
            } else if (prio == MacroCard16.PRIO_P3_CROP_FLORA) {
                p3Count++;
            }
        }
        assertEquals(
                2,
                p1Count,
                "Both P1 EMISSIVE_FIXTURE cards (torch + lantern) must survive < 6-card dust cull");
        assertEquals(
                0,
                p3Count,
                "Single P3 poppy must be dust-culled and EMISSIVE_FIXTURE must not emit into P3");
    }

    @Test
    void sparsePageBeaconsExtractedPersistedAndEmittedAsStream2BeamsWithoutMacroCards() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // 10 sky-unobstructed beacons in section (only 8 may be kept per page),
        // plus 1 obstructed beacon capped by STONE, and 1 tinted by BLUE_GLASS!
        for (int i = 0; i < 10; i++) {
            blocks[VoxelSectionSnapshot.index(i + 1, 4, 2)] = BEACON;
        }
        blocks[VoxelSectionSnapshot.index(1, 5, 2)] = BLUE_GLASS; // tints first beacon blue!
        blocks[VoxelSectionSnapshot.index(14, 4, 14)] = BEACON;
        blocks[VoxelSectionSnapshot.index(14, 6, 14)] = STONE; // blocks sky!
        light[VoxelSectionSnapshot.index(14, 5, 14)] = 0x0F;

        VoxelSectionSnapshot snap = snapshotWith(blocks, light);
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap,
                        1,
                        desc,
                        0xFF66AA44,
                        0xFF559933,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        null,
                        4);

        // Zero MacroCard16 cards should be emitted for beacons (matId 40); only BLUE_GLASS (50) P0
        // may emit!
        int[] cards = sec.macroCards16();
        int nCards = cards.length / MacroCard16.INT_STRIDE;
        for (int ci = 0; ci < nCards; ci++) {
            int b = ci * MacroCard16.INT_STRIDE;
            int matId = MacroCard16.unpackRuntimeMatId16(cards[b + 1], cards[b + 3]);
            assertFalse(matId == 40, "MacroCard16 beacons must be completely retired");
        }

        // Sky-unobstructed beacon count capped <= 8 per section/page, obstructed beacon excluded,
        // glass tint honored!
        List<VclodV5Codec.PageBeacon> pageBeacons = sec.beaconsForSection(2, 4, 3);
        assertEquals(
                VclodV5Codec.MAX_PAGE_BEACONS,
                pageBeacons.size(),
                "Page/section beacons must be capped strictly at MAX_PAGE_BEACONS (8)");
        VclodV5Codec.PageBeacon tinted =
                pageBeacons.stream()
                        .filter(b -> b.worldX() == (2 * 16 + 1) && b.worldZ() == (3 * 16 + 2))
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                0xFF3366FF,
                tinted.rgb() | 0xFF000000,
                "Stained glass above beacon must tint beam RGB");
        boolean hasBlocked =
                pageBeacons.stream()
                        .anyMatch(b -> b.worldX() == (2 * 16 + 14) && b.worldZ() == (3 * 16 + 14));
        assertFalse(hasBlocked, "Sky-obstructed beacon under STONE roof must be excluded");

        // Encode/decode VclodV5Codec round-trip: 0 B trailing overhead when empty, exact round-trip
        // with beacons.
        VclodV5Codec.PageNodeEntry dummyNode =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 2, 4, 3),
                        (byte) 1,
                        (byte) 0x01,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 64,
                        (short) 79,
                        new int[] {0x0020_0001, 1},
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new byte[0],
                        false);
        VclodCodec.ReusableByteBuffer bufNoBeacon = new VclodCodec.ReusableByteBuffer(1024);
        int rawNoBeacon =
                VclodV5Codec.encodeRawPage(
                        List.of(dummyNode), List.of(), VclodCodec.IDENTITY_KEY_LOOKUP, bufNoBeacon);
        int rawLegacy =
                VclodV5Codec.encodeRawPage(
                        List.of(dummyNode), VclodCodec.IDENTITY_KEY_LOOKUP, bufNoBeacon);
        assertEquals(rawLegacy, rawNoBeacon, "Empty beacon list must write 0 trailing bytes");

        VclodCodec.ReusableByteBuffer bufWithBeacon = new VclodCodec.ReusableByteBuffer(2048);
        int rawWithBeacon =
                VclodV5Codec.encodeRawPage(
                        List.of(dummyNode),
                        pageBeacons,
                        VclodCodec.IDENTITY_KEY_LOOKUP,
                        bufWithBeacon);
        assertTrue(rawWithBeacon > rawLegacy, "Non-empty beacons must persist in page trailer");
        VclodV5Codec.DecodedPage decoded =
                VclodV5Codec.decodeRawPage(
                        ByteBuffer.wrap(bufWithBeacon.array(), 0, rawWithBeacon)
                                .order(ByteOrder.LITTLE_ENDIAN),
                        0,
                        rawWithBeacon,
                        1,
                        VclodCodec.IDENTITY_ID_RESOLVER);
        assertEquals(
                pageBeacons, decoded.beacons(), "decodeRawPage must round-trip persisted beacons");

        VclodV5Codec.OffHeapPageDecodeScratch offHeap =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        VclodV5Codec.decodeRawPageIntoOffHeap(
                ByteBuffer.wrap(bufWithBeacon.array(), 0, rawWithBeacon)
                        .order(ByteOrder.LITTLE_ENDIAN),
                0,
                rawWithBeacon,
                1,
                VclodCodec.IDENTITY_ID_RESOLVER,
                null,
                offHeap,
                false);
        assertEquals(
                pageBeacons.size(),
                offHeap.decodedBeaconCount(),
                "OffHeap decode must expose beacons");
        assertEquals(pageBeacons, offHeap.copyDecodedBeacons());

        // Dynamic Stream-2 beam emitter skips beacons inside R_live and emits L1..4 beams up to Y =
        // 320!
        ByteBuffer captured =
                ByteBuffer.allocate(32 * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        int[] quadCount = {0};
        DynamicQuadSink sink =
                (ox,
                        oy,
                        oz,
                        packedMeta,
                        ux,
                        uy,
                        uz,
                        packedColor,
                        vx,
                        vy,
                        vz,
                        packedLight,
                        uvOriginU,
                        uvOriginV,
                        uvAxisUu,
                        uvAxisUv,
                        uvAxisVu,
                        uvAxisVv,
                        bakedShadeOrAux,
                        auxFlags) -> {
                    int slot = quadCount[0]++;
                    GeneralQuadLayout.writeTo(
                            new GeneralQuadLayout.GeneralQuad(
                                    ox,
                                    oy,
                                    oz,
                                    packedMeta,
                                    ux,
                                    uy,
                                    uz,
                                    packedColor,
                                    vx,
                                    vy,
                                    vz,
                                    packedLight,
                                    uvOriginU,
                                    uvOriginV,
                                    uvAxisUu,
                                    uvAxisUv,
                                    uvAxisVu,
                                    uvAxisVv,
                                    bakedShadeOrAux,
                                    auxFlags),
                            captured,
                            slot * GeneralQuadLayout.BYTE_SIZE);
                    return slot;
                };
        VclodV5Codec.PageBeacon insideLive = new VclodV5Codec.PageBeacon(10, 64, 10, 0xFFFFFFFF);
        VclodV5Codec.PageBeacon horizonBeacon = new VclodV5Codec.PageBeacon(400, 64, 0, 0xFF3366FF);
        int emitted =
                HorizonBeaconStream2Emitter.emitCameraFacingBeams(
                        List.of(insideLive, horizonBeacon),
                        0.0,
                        70.0,
                        0.0,
                        192.0,
                        2048.0,
                        0.5f,
                        0.5f,
                        sink);
        assertEquals(1, emitted, "Only horizon beacon outside R_live may emit a Stream-2 beam");
        assertEquals(1, quadCount[0]);
        GeneralQuadLayout.GeneralQuad quad = GeneralQuadLayout.readFrom(captured, 0);
        assertTrue(
                GeneralQuadLayout.isCameraRelative(quad.packedMeta()),
                "Horizon beacon must be Stream-2 camera-relative");
        assertEquals(
                GeneralQuadLayout.LAYER_TRANSLUCENT,
                GeneralQuadLayout.renderLayer(quad.packedMeta()));
        assertEquals(-5.0f, quad.originY(), 1e-4f);
        assertEquals(255.0f, quad.edgeVY(), 1e-4f, "Beam vertical extent must reach Y = 320");
    }
}
