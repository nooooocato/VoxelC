package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.lod.*;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for Phase 4 ({@code FR-5}): optical non-bald {@link MacroVoxelDownsampler} and
 * pure-Java LZ4 {@link VclodCodec}.
 */
final class ClipmapLodAndDownsamplerTest {

    @Test
    void
            macroVoxelDownsamplerPreservesCanopiesTrunksFloraSplatNightVillagesAndGrassSideComposite() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        int stoneId = 1;
        int grassId = 2;
        int leavesId = 3;
        int trunkId = 4;
        int wheatId = 5;
        int torchId = 6;
        int glassId = 7;
        int portalId = 8;
        int chestBeId = 9;

        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF808080,
                0f,
                0f);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                11,
                12,
                0xFF7A5A3A,
                0f,
                0f);
        b.set(
                leavesId,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                1,
                0.72f,
                20,
                0,
                0xFFFFFFFF,
                0f,
                0f);
        b.set(
                trunkId,
                BlockStateFlagBit.VERTICAL_COLUMN.mask(),
                0,
                0,
                1.0f,
                21,
                0,
                0xFF6B4F2E,
                0f,
                0f);
        b.set(
                wheatId,
                BlockStateFlagBit.SURFACE_FLORA.mask(),
                0,
                2,
                0.45f,
                22,
                0,
                0xFFE6C83A,
                0.85f,
                0.5f);
        b.set(
                torchId,
                BlockStateFlagBit.CUTOUT.mask(),
                14,
                0,
                0.15f,
                23,
                0,
                0xFFFFCC44,
                0.4f,
                0.2f);
        b.set(
                glassId,
                BlockStateFlagBit.GLASS_SHELL.mask(),
                0,
                0,
                0.25f,
                24,
                0,
                0xFF99CCFF,
                0f,
                0f);
        b.set(
                portalId,
                BlockStateFlagBit.PORTAL_EMISSIVE.mask(),
                11,
                0,
                0.65f,
                25,
                0,
                0xFFAA33FF,
                0f,
                0f);
        b.set(
                chestBeId,
                BlockStateFlagBit.STATIC_BE_PROXY.mask(),
                0,
                0,
                0.8f,
                26,
                0,
                0xFFA56B2A,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        int n = 4; // LOD 2 (4x4x4 = 64 voxels)
        int[] states = new int[n * n * n];
        int[] above = new int[n * n];

        // 1. Anisotropic Beer-Lambert canopy survival: 20% sparse foliage voxels still survive
        // non-bald!
        Arrays.fill(states, 0);
        for (int z = 0; z < n; z++) {
            for (int x = 0; x < n; x++) {
                if (((x + z) & 1) == 0) {
                    states[z * n + x] = leavesId; // 8/64 = 12.5% volume, 50% top cover -> survives
                    // Beer-Lambert!
                }
            }
        }
        MacroVoxelDownsampler.MacroCell canopyCell =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFF3FA035);
        assertTrue(
                canopyCell.solid(), "Beer-Lambert canopy must survive instead of balding at LOD 2");
        assertEquals(20, canopyCell.materialId());
        assertTrue(canopyCell.porosityAo() >= 1 && canopyCell.porosityAo() <= 3);

        // 2. Vertical continuity: 1x1 tree trunk survives at LOD 1 (2m), while isolated 1x1 stalk
        // does
        // NOT inflate to 4m solid pillar at LOD 2; clustered/2x2 trunk or dense grove survives at
        // LOD 2!
        int n1 = 2;
        int[] states1 = new int[n1 * n1 * n1];
        states1[(0 * n1 + 0) * n1 + 0] = trunkId;
        states1[(1 * n1 + 0) * n1 + 0] = trunkId;
        MacroVoxelDownsampler.MacroCell trunkLod1 =
                MacroVoxelDownsampler.downsampleCell(states1, null, n1, 1, table, 0xFF3FA035);
        assertTrue(trunkLod1.solid(), "Vertical 1x1 trunk column must survive at LOD 1 (2m)");
        assertEquals(21, trunkLod1.materialId());

        Arrays.fill(states, 0);
        states[(0 * n + 1) * n + 1] = trunkId;
        states[(1 * n + 1) * n + 1] = trunkId;
        states[(2 * n + 1) * n + 1] = trunkId;
        MacroVoxelDownsampler.MacroCell isolatedTrunkLod2 =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFF3FA035);
        assertFalse(
                isolatedTrunkLod2.solid(),
                "Isolated 1x1 trunk/bamboo without canopy or cluster density must NOT inflate to 4m pillar at LOD 2");

        // Clustered 2x2 trunk (8+ blocks, >= 2 tall) survives at LOD 2!
        for (int y = 0; y < 3; y++) {
            for (int dz = 1; dz <= 2; dz++) {
                for (int dx = 1; dx <= 2; dx++) {
                    states[(y * n + dz) * n + dx] = trunkId;
                }
            }
        }
        MacroVoxelDownsampler.MacroCell thickTrunkLod2 =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFF3FA035);
        assertTrue(thickTrunkLod2.solid(), "Clustered 2x2 trunk must survive at LOD 2");
        assertEquals(21, thickTrunkLod2.materialId());

        // 3. Wheat field +Y surface-flora top-splat + dual-layer grass-side biome composite + night
        // torch radiance!
        Arrays.fill(states, 0);
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < n; z++) {
                for (int x = 0; x < n; x++) {
                    states[(y * n + z) * n + x] = grassId;
                }
            }
        }
        states[(2 * n + 0) * n + 0] = torchId; // lightEmission = 14 >= 4
        Arrays.fill(above, wheatId);
        MacroVoxelDownsampler.MacroCell wheatGround =
                MacroVoxelDownsampler.downsampleCell(states, above, n, 2, table, 0xFF45B040);
        assertTrue(wheatGround.solid());
        assertTrue(
                wheatGround.floraSplatted(),
                "Wheat atop grass must set floraSplatted for +Y FLAG_FLORA_SPLAT");
        assertEquals(
                11,
                wheatGround.sideMaterialId(),
                "Grass-side must retain base grass material ID for blit_voxel.slang dual-layer TINT_GRASS_SIDE compositing");
        assertTrue(wheatGround.sideBiomeTinted());
        assertEquals(
                0xFF45B040,
                wheatGround.sideArgb(),
                "Grass-side must carry pure biomeTintArgb without double-multiplying dirt albedo");
        assertEquals(
                14,
                wheatGround.emittedLight(),
                "Night-village torch lightEmission >= 4 must be preserved");
        assertTrue(
                ((wheatGround.topArgb() >>> 16) & 0xFF) > ((0xFF7A5A3A >>> 16) & 0xFF),
                "Golden wheat top-splat must brighten red/green channel toward wheat albedo");

        // 3b. Untinted solid stone MUST NOT set biomeTint=true (prevents albedo
        // double-multiplication!).
        Arrays.fill(states, stoneId);
        MacroVoxelDownsampler.MacroCell stoneCell =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFF45B040);
        assertTrue(stoneCell.solid());
        assertFalse(stoneCell.topBiomeTinted(), "Untinted stone must NOT set topBiomeTinted");
        assertFalse(stoneCell.sideBiomeTinted(), "Untinted stone must NOT set sideBiomeTinted");
        assertEquals(0xFFFFFFFF, stoneCell.topArgb());

        // 3c. Horizontal full-cube log (both FULL_OPAQUE_CUBE & VERTICAL_COLUMN) contributes to
        // solid fill!
        int horizLogId = 10;
        b.set(
                horizLogId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.VERTICAL_COLUMN.mask(),
                0,
                0,
                1.0f,
                27,
                0,
                0xFF6B4F2E,
                0f,
                0f);
        BlockStateDescriptorTable tableWithLog = b.build();
        Arrays.fill(states, 0);
        // Single 1-voxel-tall roof layer (16/64 = 25% solidFill, vertical col height = 1 < N/2 =
        // 2!)
        for (int z = 0; z < n; z++) {
            for (int x = 0; x < n; x++) {
                states[z * n + x] = horizLogId;
            }
        }
        MacroVoxelDownsampler.MacroCell logRoof =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, tableWithLog, 0xFFFFFFFF);
        assertTrue(
                logRoof.solid(),
                "Horizontal 1-block-tall log roof must survive via solidCount even when col < N/2");
        assertEquals(27, logRoof.materialId());

        // 4. Special proxies: portal & >64m static BE proxy survive cleanly
        Arrays.fill(states, 0);
        states[0] = portalId;
        MacroVoxelDownsampler.MacroCell portalCell =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFFFFFFFF);
        assertTrue(portalCell.solid());
        assertEquals(25, portalCell.materialId());
        assertTrue(portalCell.emittedLight() >= 11);

        // 5. Emitted macro quads are direction-sorted (0..5) and carry QuadData.FLAG_FLORA_SPLAT on
        // +Y face!
        MacroVoxelDownsampler.MacroCell[] grid = new MacroVoxelDownsampler.MacroCell[4096];
        grid[(4 << 8) | (4 << 4) | 4] = wheatGround;
        grid[(4 << 8) | (4 << 4) | 6] = stoneCell;
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.emitMacroQuads(2, grid);
        assertEquals(12, sec.quadCount());
        boolean sawTopFloraSplat = false;
        boolean sawUntintedStoneQuad = false;
        int prevDir = 0;
        for (int i = 0; i < sec.quadCount(); i++) {
            int w0 = sec.packedVoxelQuads()[i * 2];
            int w1 = sec.packedVoxelQuads()[i * 2 + 1];
            QuadData decoded = QuadData.unpack(w0, w1);
            assertTrue(
                    decoded.direction().dir() >= prevDir,
                    "Macro quads must be emitted in monotonic QuadDirection 0..5 order");
            prevDir = decoded.direction().dir();
            if (decoded.direction() == QuadDirection.UP && decoded.floraSplat()) {
                sawTopFloraSplat = true;
            }
            if (decoded.materialId() == 10 && !decoded.biomeTint()) {
                sawUntintedStoneQuad = true;
            }
        }
        assertTrue(
                sawTopFloraSplat,
                "+Y quad of flora-splatted macro cell must carry QuadData.FLAG_FLORA_SPLAT");
        assertTrue(sawUntintedStoneQuad, "Untinted stone quad must have biomeTint=false");

        // 6. Live downsampleSectionSnapshot produces valid LOD 2 macro quads directly from
        // VoxelSectionSnapshot
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                }
            }
        }
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        0,
                        0,
                        1L,
                        1L,
                        false,
                        haloStates,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection liveSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(snap, 2, table, 0xFF45B040);
        assertEquals(2, liveSec.lodLevel());
        assertTrue(
                liveSec.quadCount() > 0,
                "downsampleSectionSnapshot must emit non-empty LOD 2 quads");
    }

    @Test
    void exposedSurfaceOnlyVotingIgnoresBuriedDirtAndPreservesStrictMonotonicityAcrossLod1To3() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        int dirtId = 1;
        int grassId = 2;
        int leavesId = 3;
        int bambooId = 4;
        b.set(
                dirtId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0xFF6A482B,
                0f,
                0f);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                11,
                12,
                0xFF909090,
                0f,
                0f);
        b.set(
                leavesId,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                1,
                0.70f,
                20,
                20,
                0xFFFFFFFF,
                0f,
                0f);
        b.set(
                bambooId,
                BlockStateFlagBit.VERTICAL_COLUMN.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.25f,
                21,
                21,
                0xFF55A832,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        // 1. Grass surface y=15 atop 15 layers of buried dirt (y=0..14) across the whole 18x18x18
        // halo:
        // In every 4x4x4 cell at y=12..15, there are 48 buried dirt voxels and 16 exposed grass
        // voxels.
        // Buried dirt must contribute 0 voting weight so topMat == 11 (grass) across LOD 1..3!
        int[] grassStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int lz = -1; lz <= 16; lz++) {
            for (int lx = -1; lx <= 16; lx++) {
                for (int ly = -1; ly <= 14; ly++) {
                    grassStates[VoxelSectionSnapshot.index(lx, ly, lz)] = dirtId;
                }
                grassStates[VoxelSectionSnapshot.index(lx, 15, lz)] = grassId;
            }
        }
        VoxelSectionSnapshot grassSnap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        grassStates,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        for (int lod = 1; lod <= 3; lod++) {
            var grid =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            grassSnap,
                            lod,
                            table,
                            0xFF45B040,
                            0xFF45B040,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            int topIdx = grid.index(0, grid.cellsPerAxis - 1, 0);
            assertTrue(grid.isSolid(topIdx));
            assertEquals(
                    11,
                    grid.faceMat(topIdx, QuadDirection.UP.dir()),
                    "Buried dirt must contribute 0 weight to topMat at LOD " + lod);
            assertTrue(
                    grid.isFaceTinted(topIdx, QuadDirection.UP.dir()),
                    "Surface grass must retain topBiomeTinted at LOD " + lod);
        }

        // 2. Monotonicity invariant (0 ON -> OFF -> ON flips) for sparse split-layer canopy &
        // bamboo:
        // Construct adversarial split-layer canopy: 1 leaf in every (2x2x2) child at alternating
        // y=1,2!
        int[] vegStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    if ((x & 1) == 0 && (z & 1) == 0 && (y == 1 || y == 2 || y == 5 || y == 6)) {
                        vegStates[VoxelSectionSnapshot.index(x, y, z)] = leavesId;
                    }
                }
            }
        }
        // Plus an isolated bamboo stalk at x=12, z=12, y=0..15 and a dense bamboo grove at
        // x=10..11, z=10..11
        for (int y = 0; y < 16; y++) {
            vegStates[VoxelSectionSnapshot.index(12, y, 12)] = bambooId;
            vegStates[VoxelSectionSnapshot.index(10, y, 10)] = bambooId;
            vegStates[VoxelSectionSnapshot.index(11, y, 10)] = bambooId;
            vegStates[VoxelSectionSnapshot.index(10, y, 11)] = bambooId;
            vegStates[VoxelSectionSnapshot.index(11, y, 11)] = bambooId;
        }
        VoxelSectionSnapshot vegSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        vegStates,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);

        boolean[] lod1Solid = snapshotSolidity(vegSnap, 1, table);
        boolean[] lod2Solid = snapshotSolidity(vegSnap, 2, table);
        boolean[] lod3Solid = snapshotSolidity(vegSnap, 3, table);

        // Verify strict monotonicity: every solid cell at LOD k MUST have >= 1 solid child at LOD k
        // - 1!
        assertMonotonicParentChildren(lod3Solid, 2, lod2Solid, 4, "LOD 3 -> LOD 2");
        assertMonotonicParentChildren(lod2Solid, 4, lod1Solid, 8, "LOD 2 -> LOD 1");

        // Isolated bamboo at (12, y, 12) -> LOD 1 cell (6, y, 6) survives, LOD 2 cell (3, y, 3)
        // does NOT inflate!
        assertTrue(lod1Solid[(0 * 8 + 6) * 8 + 6], "Isolated bamboo must survive at LOD 1 (2m)");
        assertFalse(
                lod2Solid[(0 * 4 + 3) * 4 + 3],
                "Isolated 1x1 bamboo stalk must NOT inflate into 4m pillar at LOD 2");
    }

    private static boolean[] snapshotSolidity(
            VoxelSectionSnapshot snap, int lod, BlockStateDescriptorTable table) {
        var grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        lod,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        int n = grid.cellsPerAxis;
        boolean[] solid = new boolean[n * n * n];
        for (int i = 0; i < solid.length; i++) {
            solid[i] = grid.isSolid(i);
        }
        return solid;
    }

    private static void assertMonotonicParentChildren(
            boolean[] parent, int pn, boolean[] child, int cn, String label) {
        for (int py = 0; py < pn; py++) {
            for (int pz = 0; pz < pn; pz++) {
                for (int px = 0; px < pn; px++) {
                    if (!parent[(py * pn + pz) * pn + px]) {
                        continue;
                    }
                    boolean anyChild = false;
                    for (int dy = 0; dy < 2; dy++) {
                        for (int dz = 0; dz < 2; dz++) {
                            for (int dx = 0; dx < 2; dx++) {
                                if (child[
                                        ((py * 2 + dy) * cn + (pz * 2 + dz)) * cn
                                                + (px * 2 + dx)]) {
                                    anyChild = true;
                                }
                            }
                        }
                    }
                    assertTrue(
                            anyChild,
                            label
                                    + " monotonicity violated (ON->OFF->ON) at parent ("
                                    + px
                                    + ","
                                    + py
                                    + ","
                                    + pz
                                    + ")");
                }
            }
        }
    }

    @Test
    void
            macroSectionMesherEnforcesWatertightCrossLodBordersCavesShorelinesSkirtsAndDeepRockCulling() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        int stoneId = 1;
        int grassId = 2;
        int waterId = 3;
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0xFF808080,
                0f,
                0f);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                11,
                12,
                0xFF909090,
                0f,
                0f);
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0xBCAAAAAA,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        // 1. 45-deg slope border: 50% opaque halo (y=0..1 stone, y=2..3 air at x=16) must NOT cull
        // +X face!
        int[] slopeStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 4; y++) {
                    slopeStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                }
            }
            for (int y = 0; y < 2; y++) {
                slopeStates[VoxelSectionSnapshot.index(16, y, z)] = stoneId;
            }
        }
        VoxelSectionSnapshot slopeSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        slopeStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection slopeLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(slopeSnap, 2, table, 0xFF45B040);
        assertTrue(
                hasQuadWithDir(slopeLod2, QuadDirection.EAST),
                "50% partial halo on 45-deg slope border must NOT cull +X macro face");

        // 2. Deep underground cave with maxSkyLight == 0 must remain visible at LOD 2 & LOD 3!
        int[] caveStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] zeroSky = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 4; y++) {
                    caveStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                }
                for (int y = 12; y < 16; y++) {
                    caveStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                }
            }
        }
        VoxelSectionSnapshot caveSnap =
                new VoxelSectionSnapshot(
                        0,
                        1,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        caveStates,
                        zeroSky,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        for (int lod = 2; lod <= 3; lod++) {
            MacroVoxelDownsampler.DownsampledSection caveSec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(
                            caveSnap, lod, table, 0xFF45B040);
            assertTrue(
                    caveSec.quadCount() > 0,
                    "Zero-skylight cave at LOD " + lod + " must NOT be erased");
            assertTrue(caveSec.visibilityMask() != SectionVisibilityBuilder.NONE_VISIBLE);
        }

        // 3. Unloaded neighbor cliff border (residentCardinalMask == 0): must NOT erase cliff side
        // walls!
        int[] cliffStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    cliffStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                }
            }
        }
        VoxelSectionSnapshot unloadedCliffSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0,
                        true,
                        cliffStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection cliffLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        unloadedCliffSnap, 2, table, 0xFF45B040);
        assertTrue(
                hasQuadWithDir(cliffLod2, QuadDirection.EAST),
                "Unloaded neighbor cliff border must retain exterior +X cliff walls");

        // 4. Shoreline & 1-cell downward seam skirt: grass shore at y=4..7 (my=1), water in halo
        // x=16 (y=0..7)
        // plus air below at x=12..15, y=0..3 -> must emit +X shore wall AND 1-cell downward skirt
        // at my=0!
        int[] shoreStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 4; y < 8; y++) {
                    shoreStates[VoxelSectionSnapshot.index(x, y, z)] = grassId;
                }
                if (x < 12) {
                    for (int y = 0; y < 4; y++) {
                        shoreStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                    }
                }
            }
            for (int y = 0; y < 8; y++) {
                shoreStates[VoxelSectionSnapshot.index(16, y, z)] = waterId;
            }
        }
        VoxelSectionSnapshot shoreSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        shoreStates,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection shoreLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(shoreSnap, 2, table, 0xFF45B040);
        assertTrue(
                hasQuadAtCell(shoreLod2, QuadDirection.EAST, 3, 1),
                "Water in halo must NOT cull +X shore wall");
        assertTrue(
                hasQuadAtCell(shoreLod2, QuadDirection.EAST, 3, 0),
                "Exposed macro shore/cliff rim at my=1 must emit 1-cell downward seam skirt at my=0");

        // 5. Deeply buried 100% opaque stone across entire 18x18x18 halo -> 0 quads culled cleanly!
        int[] buriedStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(buriedStates, stoneId);
        VoxelSectionSnapshot buriedSnap =
                new VoxelSectionSnapshot(
                        0,
                        0,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        buriedStates,
                        zeroSky,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        for (int lod = 1; lod <= 3; lod++) {
            MacroVoxelDownsampler.DownsampledSection buriedSec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(
                            buriedSnap, lod, table, 0xFF45B040);
            assertEquals(
                    0,
                    buriedSec.quadCount(),
                    "100% buried opaque rock at LOD " + lod + " must cull to 0 quads");
            assertEquals(SectionVisibilityBuilder.NONE_VISIBLE, buriedSec.visibilityMask());
        }
    }

    private static boolean hasQuadWithDir(
            MacroVoxelDownsampler.DownsampledSection sec, QuadDirection dir) {
        for (int i = 0; i < sec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[i * 2], sec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == dir) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasQuadAtCell(
            MacroVoxelDownsampler.DownsampledSection sec, QuadDirection dir, int cx, int cy) {
        for (int i = 0; i < sec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[i * 2], sec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == dir
                    && cx >= q.x()
                    && cx < q.x() + (dir.dir() < 2 ? 1 : q.width())
                    && cy >= q.y()
                    && cy < q.y() + ((dir.dir() == 2 || dir.dir() == 3) ? 1 : q.height())) {
                return true;
            }
        }
        return false;
    }

    @Test
    void vclodLz4CodecRoundTripsCompressesAndRejectsCorruption() {
        int[] repeatedQuads = new int[512];
        for (int i = 0; i < repeatedQuads.length; i++) {
            repeatedQuads[i] = 0x10203000 | (i & 7);
        }
        int[] palette = {0xFFFFFFFF, 0xFF45B040, 0xFFE6C83A};
        long keyA = PackedNodeKey.packLod0(12, 4, -8);
        long keyB = PackedNodeKey.packLod0(13, 4, -8);
        List<VclodCodec.RegionEntry> input =
                List.of(
                        new VclodCodec.RegionEntry(
                                keyA,
                                (byte) 2,
                                (short) 0x7FFF,
                                (byte) 0xF0,
                                repeatedQuads,
                                palette),
                        new VclodCodec.RegionEntry(
                                keyB,
                                (byte) 3,
                                (short) 0x00FF,
                                (byte) 0xF4,
                                repeatedQuads,
                                palette));

        byte[] archive = VclodCodec.encodeRegion(input);
        assertTrue(archive.length > VclodCodec.HEADER_BYTES);

        List<VclodCodec.RegionEntry> decoded = VclodCodec.decodeRegion(archive);
        assertEquals(2, decoded.size());
        assertEquals(keyA, decoded.get(0).sectionKey());
        assertEquals(2, decoded.get(0).lodLevel());
        assertArrayEquals(repeatedQuads, decoded.get(0).packedVoxelQuads());
        assertArrayEquals(palette, decoded.get(0).biomePalette());
        assertEquals(keyB, decoded.get(1).sectionKey());

        // Flip a byte inside the compressed payload -> CRC32 / LZ4 check must reject corruption!
        byte[] corrupted = archive.clone();
        corrupted[corrupted.length - 1] ^= 0x55;
        assertThrows(IllegalArgumentException.class, () -> VclodCodec.decodeRegion(corrupted));

        // B2: Large (> 2.1 MiB) incompressible random payload must round-trip cleanly without
        // buffer overflow!
        Random rng = new Random(0x56434C4F44L);
        int[] randomQuads = new int[550_000]; // 2.2 MB incompressible random data
        for (int i = 0; i < randomQuads.length; i++) {
            randomQuads[i] = rng.nextInt();
        }
        List<VclodCodec.RegionEntry> largeInput =
                List.of(
                        new VclodCodec.RegionEntry(
                                keyA, (byte) 4, (short) 0x7FFF, (byte) 0xF0, randomQuads, palette));
        byte[] largeArchive = VclodCodec.encodeRegion(largeInput);
        List<VclodCodec.RegionEntry> largeDecoded = VclodCodec.decodeRegion(largeArchive);
        assertEquals(1, largeDecoded.size());
        assertArrayEquals(randomQuads, largeDecoded.get(0).packedVoxelQuads());

        // M2: Malformed/truncated headers, integer-overflow lengths, and repeated 0xFF LZ4 streams
        // must throw IAE!
        assertThrows(IllegalArgumentException.class, () -> VclodCodec.decodeRegion(new byte[4]));

        // Craft valid archive header + CRC wrapping a truncated entry header (only 8 bytes)
        byte[] truncatedRaw = new byte[12];
        ByteBuffer.wrap(truncatedRaw)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0, 1); // count = 1, only 8 bytes remain (< 20B)
        byte[] truncatedArchive = wrapRawAsValidArchive(truncatedRaw);
        assertThrows(
                IllegalArgumentException.class, () -> VclodCodec.decodeRegion(truncatedArchive));

        // Craft valid archive wrapping overflow quadIntLen = 0x4000_0000 (int * 4 wraps to 0!)
        byte[] overflowRaw = new byte[24];
        ByteBuffer ov = ByteBuffer.wrap(overflowRaw).order(ByteOrder.LITTLE_ENDIAN);
        ov.putInt(0, 1);
        ov.putLong(4, keyA);
        ov.put(12, (byte) 1);
        ov.putShort(13, (short) 0);
        ov.put(15, (byte) 0);
        ov.putInt(16, 0x4000_0000);
        ov.putInt(20, 0);
        byte[] overflowArchive = wrapRawAsValidArchive(overflowRaw);
        assertThrows(
                IllegalArgumentException.class, () -> VclodCodec.decodeRegion(overflowArchive));
    }

    @Test
    void worldStreamingSchedulerRefinesResidentAndCoarseEmptySectionsWhenCameraApproaches() {
        LodDesiredField.BaselineRingRadii solved =
                LodDesiredField.solveBaselineRingRadii(
                        LodDesiredField.CameraFieldInput.standard(
                                0.0, 64.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 8, 32, false,
                                1.0f, 3));
        float[] radii = {
            (float) solved.r0Blocks(),
            (float) solved.r1Blocks(),
            (float) solved.r2Blocks(),
            (float) solved.r3Blocks(),
            (float) solved.rMaxBlocks()
        };
        float r0 = radii[0];

        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        scheduler.setLodRingSelector(
                (horizDist, _, _) -> LodParameterSolver.selectBaseLod(horizDist, radii, 3));
        scheduler.updateCamera(0.0, 64.0, 0.0, 0.016, radii);

        int farSecX = (int) Math.ceil((r0 + 80.0) / 16.0);
        long solidKey = PackedNodeKey.packLod0(farSecX, 4, 0);
        long emptyCoarseKey = PackedNodeKey.packLod0(farSecX, 5, 0);

        scheduler.onSectionDirty(farSecX, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(farSecX, 5, 0, WorldSectionResidencyTable.DIRTY_GEO);
        long[] keys = new long[4];
        byte[] lods = new byte[4];
        int[] flags = new int[4];
        long[] gens = new long[4];
        assertEquals(2, scheduler.pollNextBatch(4, keys, lods, flags, gens));
        assertTrue(lods[0] >= 1 && lods[1] >= 1, "Far sections must stream initially at LOD >= 1");

        // Mark both settled: one RESIDENT at LOD 1, one EMPTY at LOD 1.
        assertTrue(scheduler.onSectionUploadOutcome(farSecX, 4, 0, (byte) 1, true, false));
        assertTrue(scheduler.onSectionUploadOutcome(farSecX, 5, 0, (byte) 1, false, true));
        assertEquals(0, scheduler.residency().dirtyCount());

        // Move camera directly to farSecX: BOTH resident LOD 1 and coarse-empty LOD 1 MUST re-dirty
        // and refine to LOD 0!
        scheduler.updateCamera(farSecX * 16.0 + 8.0, 64.0, 8.0, 0.016, radii);
        assertEquals(
                2,
                scheduler.residency().dirtyCount(),
                "Approaching LOD 1 sections must re-queue both resident and coarse-empty entries for LOD 0 refinement");
        assertTrue(
                scheduler.residency().hasGpuSlot(solidKey),
                "Existing LOD 1 GPU slot must remain active during refinement to avoid void flashes");

        int refined = scheduler.pollNextBatch(4, keys, lods, flags, gens);
        assertEquals(2, refined);
        assertEquals(0, lods[0], "Approached section must refine to LOD 0");
        assertEquals(0, lods[1], "Approached coarse-empty section must refine to LOD 0");
    }

    @Test
    void macroDownsamplerModeVotesMaterialsSeparatesWaterCanopyLogSidesAndSamplesExposedLight() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        int grassId = 1;
        int dirtId = 2;
        int sandId = 3;
        int waterId = 4;
        int leavesId = 5;
        int logId = 6;
        int stoneId = 7;

        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                10,
                11,
                0,
                0xFFE0E0E0,
                0f,
                0f);
        b.set(
                dirtId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                12,
                12,
                0,
                0xFF866043,
                0f,
                0f);
        b.set(
                sandId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                13,
                13,
                0,
                0xFFDBD3A0,
                0f,
                0f);
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.85f,
                14,
                14,
                0,
                0xFFE0E0E0,
                0f,
                0f);
        b.set(
                leavesId,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                1,
                0.70f,
                15,
                15,
                0,
                0xFFE0E0E0,
                0f,
                0f);
        b.set(
                logId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.VERTICAL_COLUMN.mask(),
                0,
                0,
                1.0f,
                16,
                17,
                0,
                0xFF6B4F2E,
                0f,
                0f); // top rings=16, bark side=17
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                18,
                18,
                0,
                0xFF7D7D7D,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        // 1. 6 leaves + 2 logs in 2x2x2 crown -> canopy MUST win (with foliage tint, NOT brown
        // logs!)
        int[] crown = {logId, leavesId, leavesId, leavesId, logId, leavesId, leavesId, leavesId};
        MacroVoxelDownsampler.MacroCell crownCell =
                MacroVoxelDownsampler.downsampleCell(
                        crown, null, 2, 1, table, 0xFF45B040, 0xFF2D8A2E, 0xFF2255DD);
        assertEquals(15, crownCell.materialId(), "Canopy leaves (6) must beat minority logs (2)");
        assertEquals(0xFF2D8A2E, crownCell.topArgb(), "Canopy must receive foliageTintArgb");

        // 2. Upright log trunk cell -> top=16 (rings), side=17 (bark)!
        int[] trunk = {logId, 0, 0, 0, logId, 0, 0, 0};
        MacroVoxelDownsampler.MacroCell trunkCell =
                MacroVoxelDownsampler.downsampleCell(
                        trunk, null, 2, 1, table, 0xFF45B040, 0xFF2D8A2E, 0xFF2255DD);
        assertEquals(16, trunkCell.materialId(), "Upright log top must use top rings material");
        assertEquals(
                17, trunkCell.sideMaterialId(), "Upright log sides must use bark side material");

        // 3. Coastal shallow ocean (4 sand at y=0, 4 water at y=1) -> water MUST win with blue
        // waterTintArgb!
        int[] oceanCellStates = {
            sandId, sandId, sandId, sandId, waterId, waterId, waterId, waterId
        };
        MacroVoxelDownsampler.MacroCell oceanCell =
                MacroVoxelDownsampler.downsampleCell(
                        oceanCellStates, null, 2, 1, table, 0xFF45B040, 0xFF2D8A2E, 0xFF2255DD);
        assertTrue(oceanCell.isFluid());
        assertEquals(
                14, oceanCell.materialId(), "Water on top must beat sand floor in coastal ocean");
        assertTrue(oceanCell.topBiomeTinted(), "Water must be biome-tinted");
        int oceanRgb = oceanCell.topArgb();
        int ob = oceanRgb & 0xFF, og = (oceanRgb >>> 8) & 0xFF, or = (oceanRgb >>> 16) & 0xFF;
        assertTrue(
                ob > og && ob > or,
                "Unified Beer-Lambert LOD 1 water must remain blue-dominant (never gray/yellow): "
                        + Integer.toHexString(oceanRgb));

        // 4. Sunlit ocean snapshot where (8,8,8) is underwater/dark (light=0) but y=15..16 above
        // water has sky=15:
        int[] oceanHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] oceanLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    if (y <= 13) {
                        oceanHalo[idx] = waterId;
                        oceanLight[idx] = 0; // dark underwater interior at (8,8,8)!
                    } else {
                        oceanHalo[idx] = 0;
                        oceanLight[idx] = (byte) 0xF0; // sky=15 above water
                    }
                }
            }
        }
        VoxelSectionSnapshot oceanSnap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        oceanHalo,
                        oceanLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection oceanSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        oceanSnap, 1, table, 0xFF45B040, 0xFF2D8A2E, 0xFF2255DD);
        assertEquals(
                15,
                (oceanSec.uniformLight() >>> 4) & 0xF,
                "Sunlit ocean must inherit sky=15 from exposed air above water, NOT 0 from dark (8,8,8)");
        assertEquals(SectionVisibilityBuilder.ALL_VISIBLE, oceanSec.visibilityMask());

        // 5. Buried 100%-solid stone underground section surrounded by solid stone halo -> 0 quads
        // & NONE_VISIBLE!
        int[] buriedHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(buriedHalo, stoneId);
        VoxelSectionSnapshot buriedSnap =
                new VoxelSectionSnapshot(
                        0,
                        -2,
                        0,
                        1L,
                        1L,
                        false,
                        buriedHalo,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection buriedSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        buriedSnap, 1, table, 0xFF45B040, 0xFF2D8A2E, 0xFF2255DD);
        assertEquals(
                0,
                buriedSec.quadCount(),
                "Completely buried solid rock section must cull all 6 halo-occluded faces");
        assertEquals(
                SectionVisibilityBuilder.NONE_VISIBLE,
                buriedSec.visibilityMask(),
                "Completely solid underground rock section must report NONE_VISIBLE");
    }

    @Test
    void task44GreedyMeshingTopDrop4OceanLod1TranslucentAndFloraCoverage() {
        int sandId = 1, waterId = 2, grassId = 3, shortGrassId = 4;
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        b.set(
                sandId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFFDBD3A0,
                0f,
                0f);
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                11,
                11,
                0,
                0xFFB8B8B8,
                0f,
                0f);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                12,
                13,
                0,
                0xFF909090,
                0f,
                0f);
        b.set(
                shortGrassId,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.2f,
                0,
                0,
                0,
                0xCC888888,
                0.65f,
                0.7f);
        BlockStateDescriptorTable table = b.build();

        // Ocean section Y=3 (world y=48..63): sand y=0..7, water y=8..14 (top 62.875m), air
        // y=15..16 (sky=15).
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    if (y <= 7) {
                        halo[idx] = sandId;
                        light[idx] = 0x20; // dim underwater sky=2
                    } else if (y <= 14) {
                        halo[idx] = waterId;
                        light[idx] = 0x40;
                    } else {
                        halo[idx] = 0;
                        light[idx] = (byte) 0xF0; // open sky=15 above sea level
                    }
                }
            }
        }
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        halo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);

        // 1 & 2. Unified LOD 1, 2 & 3: greedy Stream-0 Beer-Lambert ocean with exact topDrop4
        // (1.125m drop -> 62.875m),
        // eliminating translucent-LOD1 vs opaque-LOD2 patchwork across [R0_xz..R1] and enabling
        // .vclod caching for LOD 1!
        for (int lod : new int[] {1, 2, 3}) {
            MacroVoxelDownsampler.DownsampledSection sec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(
                            snap, lod, table, 0xFF45B040, 0xFF2D8A2E, 0xFF3F76E4);
            assertEquals(
                    0,
                    sec.generalQuads().size(),
                    "LOD " + lod + " water uses Stream 0, not Stream 1");
            assertEquals(
                    2,
                    sec.quadCount(),
                    "LOD "
                            + lod
                            + " ocean must keep sand seabed UP quad underneath 1 merged water UP quad");
            int waterQuadIdx = -1;
            for (int qi = 0; qi < sec.quadCount(); qi++) {
                QuadData cand =
                        QuadData.unpack(
                                sec.packedVoxelQuads()[qi * 2], sec.packedVoxelQuads()[qi * 2 + 1]);
                if (cand.materialId() == 11) {
                    waterQuadIdx = qi;
                    break;
                }
            }
            assertTrue(waterQuadIdx >= 0, "Expected merged LOD " + lod + " ocean water quad");
            QuadData q =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[waterQuadIdx * 2],
                            sec.packedVoxelQuads()[waterQuadIdx * 2 + 1]);
            assertEquals(QuadDirection.UP, q.direction());
            assertEquals(16 >> lod, q.width());
            assertEquals(16 >> lod, q.height());
            assertEquals(
                    QuadData.packScaledTopDrop4(1, 1 << lod),
                    q.topDrop4(),
                    "LOD " + lod + " water topDrop4 must encode 1.0m block drop in 16-step scale");
            assertTrue(
                    q.centerOccluded(),
                    "LOD " + lod + " water UP quad must set FLAG_MACRO_FLUID_INSET in word1[16]");
            double worldY =
                    48.0
                            + (q.y() + 1) * (1 << lod)
                            - (q.topDrop4() * ((1 << lod) * 0.0625)
                                    + (q.centerOccluded()
                                            ? QuadData.FLUID_SURFACE_INSET_METERS
                                            : 0.0));
            assertEquals(
                    62.0 + (1.0 - QuadData.FLUID_SURFACE_INSET_METERS),
                    worldY,
                    1e-5,
                    "LOD "
                            + lod
                            + " water surface must match Vanilla MC 26.3 water level 62.887889m");
            int hue2 =
                    QuadData.unpackMacroPorosityAo2(sec.packedVoxelQuads()[waterQuadIdx * 2 + 1]);
            assertTrue(
                    hue2 >= 0 && hue2 <= 3,
                    "LOD " + lod + " ocean packs 2-bit seabed hue in [0..3]");
            assertEquals(15, QuadData.unpackMacroSky4(sec.packedVoxelQuads()[waterQuadIdx * 2]));
            assertEquals(0, QuadData.unpackMacroBlk4(sec.packedVoxelQuads()[waterQuadIdx * 2]));
            assertEquals(
                    15,
                    (sec.uniformLight() >>> 4) & 0xF,
                    "LOD " + lod + " ocean must clamp uniform sky=15");
            // Unbaked waterTint RGB + packed (d4<<4)|seabedLuma4 alpha for GPU Beer-Lambert
            // evaluation
            int palTint = sec.biomePalette()[q.biomeColorIdx()];
            assertEquals(
                    0x3F76E4,
                    palTint & 0x00FFFFFF,
                    "Ocean biome palette entry must keep clean unbaked waterTint RGB");
            int depthNibble = (palTint >>> 28) & 0xF;
            assertTrue(
                    depthNibble >= 1,
                    "Ocean palette alpha upper nibble must encode nonzero water depth, got "
                            + depthNibble);
        }

        // 3. Flora-splat coverage packs real w in [0, 0.75] into topArgb alpha byte (<= 191, never
        // 0xFF)!
        int[] grassCell = {
            grassId,
            grassId,
            grassId,
            grassId,
            shortGrassId,
            shortGrassId,
            shortGrassId,
            shortGrassId
        };
        MacroVoxelDownsampler.MacroCell floraCell =
                MacroVoxelDownsampler.downsampleCell(
                        grassCell, null, 2, 1, table, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4);
        assertTrue(floraCell.floraSplatted());
        int alpha = (floraCell.topArgb() >>> 24) & 0xFF;
        assertTrue(
                alpha >= 20 && alpha <= 191,
                "Flora coverage alpha must reflect w in [0.08, 0.75], got " + alpha);
        assertEquals(
                QuadData.packScaledTopDrop4(1, 2),
                floraCell.topDrop4(),
                "1-block grass + short_grass drops 1.0m");
    }

    @Test
    void netherLavaAndModdedFluidsRouteByRealTranslucencyAndArbitrarySeaLevel() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        int netherrackId = 1,
                lavaId = 2,
                customOpaqueFluidId = 3,
                clearWaterId = 4,
                untintedHoneyId = 5;
        b.set(
                netherrackId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF6B3030,
                1.0f,
                0.7f);
        // Nether lava: FLUID, NOT TRANSLUCENT, NOT BIOME_TINTED, emit=15
        b.set(
                lavaId,
                BlockStateFlagBit.FLUID.mask(),
                15,
                0,
                1.0f,
                20,
                20,
                0,
                0xFFD86018,
                1.0f,
                0.5f);
        // Modded opaque non-emissive fluid (e.g. Create chocolate / oil): FLUID, NOT TRANSLUCENT,
        // NOT BIOME_TINTED
        b.set(
                customOpaqueFluidId,
                BlockStateFlagBit.FLUID.mask(),
                0,
                0,
                1.0f,
                30,
                30,
                0,
                0xFF5A341C,
                1.0f,
                0.5f);
        // Custom clear-water resource pack: baked real alpha=0x66 (~0.40) and meanLuma=0xD8 (~0.85)
        // in proxyArgb
        b.set(
                clearWaterId,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.4f,
                40,
                40,
                0,
                0x66D8D8D8,
                1.0f,
                0.2f);
        // Modded untinted translucent fluid (e.g. translucent honey / wine): FLUID | TRANSLUCENT,
        // NOT BIOME_TINTED
        b.set(
                untintedHoneyId,
                BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                0,
                0,
                0.6f,
                50,
                50,
                0,
                0xA0E8A020,
                1.0f,
                0.4f);
        BlockStateDescriptorTable table = b.build();

        // 1. Nether lava sea at Y=31 (section Y=1, world y=16..31): netherrack y=0..7, lava y=8..15
        // (top 31.875m), air y=16
        int[] lavaHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] netherLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    if (y <= 7) {
                        lavaHalo[idx] = netherrackId;
                        netherLight[idx] = 0x00; // Nether has sky=0
                    } else if (y <= 15) {
                        lavaHalo[idx] = lavaId;
                        netherLight[idx] = 0x0F; // block light 15, sky 0
                    } else {
                        lavaHalo[idx] = 0;
                        netherLight[idx] = 0x0E;
                    }
                }
            }
        }
        VoxelSectionSnapshot lavaSnap =
                new VoxelSectionSnapshot(
                        0,
                        1,
                        0,
                        1L,
                        1L,
                        false,
                        lavaHalo,
                        netherLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        for (int lod : new int[] {1, 2, 3}) {
            MacroVoxelDownsampler.DownsampledSection sec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(
                            lavaSnap, lod, table, 0xFF45B040, 0xFF2D8A2E, 0xFF3F76E4);
            assertEquals(
                    0,
                    sec.generalQuads().size(),
                    "Opaque Nether lava at LOD "
                            + lod
                            + " MUST stay in Stream 0, never Stream-1 translucent");
            assertEquals(
                    1,
                    sec.quadCount(),
                    "Opaque lava must occlude netherrack beneath and greedy-merge its exposed top to 1 Stream-0 quad");
            QuadData q = QuadData.unpack(sec.packedVoxelQuads()[0], sec.packedVoxelQuads()[1]);
            assertEquals(QuadDirection.UP, q.direction());
            assertFalse(q.biomeTint(), "Lava must NEVER be biome-water-tinted");
            assertEquals(0, q.topDrop4(), "Lava top at local y=15 has 0 block drop");
            assertTrue(q.centerOccluded(), "Lava top must set FLAG_MACRO_FLUID_INSET in word1[16]");
            double worldY =
                    16.0
                            + (q.y() + 1) * (1 << lod)
                            - (q.topDrop4() * ((1 << lod) * 0.0625)
                                    + (q.centerOccluded()
                                            ? QuadData.FLUID_SURFACE_INSET_METERS
                                            : 0.0));
            assertEquals(
                    32.0 - QuadData.FLUID_SURFACE_INSET_METERS,
                    worldY,
                    1e-5,
                    "Nether lava sea must align to exact 31.887889m at LOD " + lod);
            assertEquals(15, sec.maxEmittedLight(), "Lava sea must preserve full 15 emission");
            assertEquals(
                    15, sec.uniformLight() & 0xF, "Nether lava uniform block light must be 15");
            assertEquals(0, (sec.uniformLight() >>> 4) & 0xF, "Nether sky light must remain 0");
        }

        // 2. Arbitrary high sea level (e.g. TFC Y=144, section Y=9, world y=144..159) with
        // clear-water alpha=0.40:
        // solid floor y=-1, single layer water y=0 -> world top 144.875m!
        int[] tfcHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] tfcLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    tfcHalo[idx] = (y == -1) ? netherrackId : (y == 0 ? clearWaterId : 0);
                    tfcLight[idx] = (byte) 0xF0;
                }
            }
        }
        VoxelSectionSnapshot tfcSnap =
                new VoxelSectionSnapshot(
                        0,
                        9,
                        0,
                        1L,
                        1L,
                        false,
                        tfcHalo,
                        tfcLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection tfcLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        tfcSnap, 2, table, 0xFF45B040, 0xFF2D8A2E, 0xFF3F76E4);
        assertEquals(1, tfcLod2.quadCount());
        QuadData tfcQ =
                QuadData.unpack(tfcLod2.packedVoxelQuads()[0], tfcLod2.packedVoxelQuads()[1]);
        double tfcWorldY =
                144.0
                        + (tfcQ.y() + 1) * 4.0
                        - (tfcQ.topDrop4() * (4.0 * 0.0625)
                                + (tfcQ.centerOccluded()
                                        ? QuadData.FLUID_SURFACE_INSET_METERS
                                        : 0.0));
        assertEquals(
                145.0 - QuadData.FLUID_SURFACE_INSET_METERS,
                tfcWorldY,
                1e-5,
                "TFC-style arbitrary sea level Y=144 must align to exact 144.887889m");
        // Verify baked fluid alpha=0.40 lets significantly more reddish floor bleed through than
        // default alpha=0.74
        int clearTint =
                MacroCellAggregator.beerLambertWaterTint(0xFF3F76E4, 0xFFDC6030, 1, 0.40f, 0.85f);
        int defaultTint =
                MacroCellAggregator.beerLambertWaterTint(0xFF3F76E4, 0xFFDC6030, 1, 0.74f, 0.72f);
        assertTrue(
                ((clearTint >>> 16) & 0xFF) > ((defaultTint >>> 16) & 0xFF) + 15,
                "Lower baked sprite alpha (0.40) must transmit more seabed color than default 0.74");

        // 3. Modded opaque fluid stays in Stream 0 at LOD 1; modded untinted translucent fluid
        // stays untinted (white)
        int[] opaqueModCell = new int[8];
        int[] honeyCell = new int[8];
        Arrays.fill(opaqueModCell, customOpaqueFluidId);
        Arrays.fill(honeyCell, untintedHoneyId);
        MacroVoxelDownsampler.MacroCell opaqueFluid =
                MacroVoxelDownsampler.downsampleCell(
                        opaqueModCell, null, 2, 1, table, 0xFF45B040, 0xFF2D8A2E, 0xFF3F76E4);
        assertTrue(opaqueFluid.isFluid());
        assertFalse(
                opaqueFluid.isTranslucentFluid(),
                "Opaque modded fluid must not be marked translucent");
        assertFalse(opaqueFluid.topBiomeTinted());
        assertEquals(
                0xFFFFFFFF,
                opaqueFluid.topArgb(),
                "Opaque modded fluid must never receive blue water tint");

        MacroVoxelDownsampler.MacroCell honeyFluid =
                MacroVoxelDownsampler.downsampleCell(
                        honeyCell, null, 2, 2, table, 0xFF45B040, 0xFF2D8A2E, 0xFF3F76E4);
        assertTrue(honeyFluid.isFluid());
        assertTrue(honeyFluid.isTranslucentFluid());
        assertFalse(
                honeyFluid.topBiomeTinted(),
                "Untinted translucent modded fluid must not receive blue water tint");
        assertEquals(0xFFFFFFFF, honeyFluid.topArgb());
    }

    @Test
    void
            perFaceMacroLightingEncodesCanopyTorchAndUniformPlainInLod1To3WhileGreedyMergingUniformSky() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        int stoneId = 1;
        int leavesId = 2;
        int torchId = 3;
        int grassId = 4;
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF7A7A7A,
                0f,
                0f);
        b.set(
                leavesId,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                1,
                0.7f,
                11,
                11,
                0,
                0xFF55AA44,
                0f,
                0f);
        b.set(
                torchId,
                BlockStateFlagBit.EMISSIVE_RENDERING.mask(),
                14,
                0,
                0.3f,
                12,
                12,
                0,
                0xFFFFCC66,
                0f,
                0f);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                13,
                13,
                0,
                0xFF66BB44,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        // Scene A: Forest canopy overhang (sky=15 on canopy top y=12..13, stone floor at y=0..3
        // shaded sky=4, plus torch blk=14 on floor)
        int[] halo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 16; x++) {
                for (int y = -1; y <= 16; y++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    if (y <= 3) {
                        halo[idx] = stoneId;
                        light[idx] = (byte) 0x40;
                    } else if (y >= 10 && y <= 13 && x >= 2 && x <= 13 && z >= 2 && z <= 13) {
                        halo[idx] = leavesId;
                        light[idx] = (byte) ((y == 13) ? 0xF0 : 0x60);
                    } else {
                        boolean underCanopy = x >= 2 && x <= 13 && z >= 2 && z <= 13 && y < 10;
                        light[idx] = (byte) (underCanopy ? 0x40 : 0xF0);
                    }
                }
            }
        }
        // Place torch block + bright block-light pool at floor center (8, 4, 8)
        halo[VoxelSectionSnapshot.index(8, 4, 8)] = torchId;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                int iFloor = VoxelSectionSnapshot.index(8 + dx, 4, 8 + dz);
                int iSide = VoxelSectionSnapshot.index(8 + dx, 3, 8 + dz);
                light[iFloor] = (byte) 0x4E;
                if (dx == 0 && dz == 0) {
                    light[iSide] = (byte) 0x4E;
                }
            }
        }

        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        halo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        for (int lod : new int[] {1, 2, 3}) {
            MacroVoxelDownsampler.DownsampledSection sec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(
                            snap, lod, table, 0xFF66BB44, 0xFF55AA44, 0xFF3F76E4);
            int[] packed = sec.packedVoxelQuads();
            assertTrue(sec.quadCount() > 0);
            int minSky = 15, maxSky = 0, maxBlk = 0, maxPorosity = 0;
            for (int q = 0; q < sec.quadCount(); q++) {
                int w0 = packed[q * 2];
                int w1 = packed[q * 2 + 1];
                int sky = QuadData.unpackMacroSky4(w0);
                int blk = QuadData.unpackMacroBlk4(w0);
                int por = QuadData.unpackMacroPorosityAo2(w1);
                minSky = Math.min(minSky, sky);
                maxSky = Math.max(maxSky, sky);
                maxBlk = Math.max(maxBlk, blk);
                maxPorosity = Math.max(maxPorosity, por);
            }
            assertTrue(
                    maxSky > minSky,
                    "LOD "
                            + lod
                            + " canopy overhang must preserve distinct sky4 values between sunlit crown and shaded floor");
            assertTrue(
                    maxBlk >= 8,
                    "LOD " + lod + " must preserve high per-face torch block light blk4=" + maxBlk);
            assertTrue(
                    maxPorosity >= 1,
                    "LOD " + lod + " canopy must preserve non-zero word1[23:22] porosityAo2");
        }

        // Scene B: Uniform sunlit grass plain (uniform 0xF0) still greedy-merges into 1 UP quad
        int[] flatHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] flatLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    flatHalo[idx] = (y <= 7) ? grassId : 0;
                    flatLight[idx] = (byte) 0xF0;
                }
            }
        }
        VoxelSectionSnapshot flatSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        flatHalo,
                        flatLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection flatLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(flatSnap, 2, table, 0xFF66BB44);
        assertEquals(
                1,
                flatLod2.quadCount(),
                "Uniform 0xF0 grass plain at LOD 2 must still greedy-merge to 1 quad");
        assertEquals(15, QuadData.unpackMacroSky4(flatLod2.packedVoxelQuads()[0]));
        assertEquals(0, QuadData.unpackMacroBlk4(flatLod2.packedVoxelQuads()[0]));
    }

    @Test
    void unloadedNeighborBoundaryWallsReceiveSunlitFallbackWhileEnclosedCaveStaysDark() {
        int stoneId = 1;
        int waterId = 2;
        int grassId = 3;
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0xFF7D7D7D,
                0f,
                0f);
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0xBC3F76E4,
                0f,
                0f);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                30,
                30,
                0xFF45B040,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        // 1. Ocean + seabed + cliff rim bordering an UNLOADED +X (EAST, dir=0) neighbor:
        // neighbor halo x=16 has blockStateId=0 and packedLight=0x00 (unloaded!), while interior
        // has ocean/sky.
        int[] rimStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] rimLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 15; x++) {
                for (int y = -1; y <= 16; y++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    if (y < 8) {
                        rimStates[idx] = stoneId;
                        rimLight[idx] = 0x00;
                    } else if (y < 14) {
                        rimStates[idx] = (z >= 8) ? grassId : waterId;
                        rimLight[idx] =
                                (rimStates[idx] == waterId)
                                        ? (byte) (((15 - (14 - y)) & 0xF) << 4)
                                        : 0x00;
                    } else {
                        rimStates[idx] = 0;
                        rimLight[idx] = (byte) 0xF0;
                    }
                }
            }
        }
        int maskMissingEast = 0x3F & ~(1 << QuadDirection.EAST.dir());
        VoxelSectionSnapshot rimSnap =
                new VoxelSectionSnapshot(
                        10,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        maskMissingEast,
                        true,
                        rimStates,
                        rimLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection rimLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        rimSnap,
                        2,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);

        int dryEastQuads = 0;
        int submergedDeepEastQuads = 0;
        int submergedShallowEastQuads = 0;
        for (int q = 0; q < rimLod2.quadCount(); q++) {
            QuadData qd =
                    QuadData.unpack(
                            rimLod2.packedVoxelQuads()[q * 2],
                            rimLod2.packedVoxelQuads()[q * 2 + 1]);
            if (qd.direction() == QuadDirection.EAST) {
                int sky4 = QuadData.unpackMacroSky4(rimLod2.packedVoxelQuads()[q * 2]);
                if (qd.materialId() == 10 && qd.z() < 2) {
                    if (qd.y() == 0) {
                        submergedDeepEastQuads++;
                        assertTrue(
                                sky4 <= 2,
                                "Deep submerged seabed under ocean water at unloaded +X edge must stay dim (got sky4="
                                        + sky4
                                        + ")");
                    } else {
                        submergedShallowEastQuads++;
                        assertTrue(
                                sky4 <= 9,
                                "Shallow seabed directly under sky=9 water must not exceed actual underwater sky (got sky4="
                                        + sky4
                                        + ")");
                    }
                } else {
                    dryEastQuads++;
                    assertTrue(
                            sky4 >= 8,
                            "Unloaded +X dry outer rim cutaway must NEVER render pitch black (got sky4="
                                    + sky4
                                    + ")");
                }
            }
        }
        assertTrue(
                dryEastQuads > 0,
                "Unloaded +X outer rim must emit dry exterior EAST cutaway faces");
        assertTrue(
                submergedDeepEastQuads > 0,
                "Unloaded +X outer rim must emit deep submerged seabed EAST faces");
        assertTrue(
                submergedShallowEastQuads > 0,
                "Unloaded +X outer rim must emit shallow seabed EAST faces");

        // 2. Enclosed deep dark cave with all cardinal neighbors resident (mask=0x3F) and 0 sky
        // light must stay dark.
        int[] caveStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] zeroLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 16; x++) {
                for (int y = -1; y <= 16; y++) {
                    if (y < 4 || y >= 12) {
                        caveStates[VoxelSectionSnapshot.index(x, y, z)] = stoneId;
                    }
                }
            }
        }
        VoxelSectionSnapshot caveSnap =
                new VoxelSectionSnapshot(
                        0,
                        0,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        caveStates,
                        zeroLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection caveLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(caveSnap, 2, table, 0xFF45B040);
        assertTrue(caveLod2.quadCount() > 0);
        for (int q = 0; q < caveLod2.quadCount(); q++) {
            assertEquals(
                    0,
                    QuadData.unpackMacroSky4(caveLod2.packedVoxelQuads()[q * 2]),
                    "Resident deep enclosed dark cave must stay pitch dark (sky4 == 0)");
        }
    }

    @Test
    void submergedSeafloorAtLod2UnderTranslucentWaterIsRetainedWithoutCulling() {
        int stoneId = 1;
        int waterId = 2;
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        b.set(
                stoneId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0xFF7D7D7D,
                0f,
                0f);
        b.set(
                waterId,
                BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0xBC3F76E4,
                0f,
                0f);
        BlockStateDescriptorTable table = b.build();

        // Deep-ocean sy=2 section: solid stone seafloor y=-1..7, water filling y=8..16 (and sy=3
        // above).
        // When sy=3 renders translucent LOD 0/1 water while sy=2 drops to LOD 2, sy=2 must NOT cull
        // its seafloor!
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelSectionSnapshot.index(x, y, z);
                    if (y < 8) {
                        states[idx] = stoneId;
                    } else {
                        states[idx] = waterId;
                        light[idx] = (byte) 0xB0;
                    }
                }
            }
        }
        VoxelSectionSnapshot seafloorSnap =
                new VoxelSectionSnapshot(
                        0,
                        2,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection lod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        seafloorSnap,
                        2,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertTrue(
                hasQuadWithDir(lod2, QuadDirection.UP),
                "LOD 2 submerged seafloor section must retain UP seafloor quads beneath water (got quadCount="
                        + lod2.quadCount()
                        + ")");
    }

    @Test
    void tintedShortGrassOnGrassBlockDoesNotDoubleDarkenTopColor() {
        int grassId = 1;
        int shortGrassId = 2;
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        b.set(
                grassId,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                15,
                16,
                0xFF939293,
                0f,
                0f);
        // Matches real BakeDictionary.bin greyscale short_grass sprite luminance (0xcc939293, ~57%
        // luma).
        b.set(
                shortGrassId,
                BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.35f,
                60,
                60,
                0xCC939293,
                0.50f,
                0.70f);
        BlockStateDescriptorTable table = b.build();

        int grassTint = 0xFF79C05A; // R=121, G=192, B=90
        int[] grassCell = {
            grassId,
            grassId,
            grassId,
            grassId,
            shortGrassId,
            shortGrassId,
            shortGrassId,
            shortGrassId
        };
        MacroVoxelDownsampler.MacroCell floraCell =
                MacroCellAggregator.downsampleCell(
                        grassCell, null, 2, 1, table, grassTint, 0xFF59AE30, 0xFF3F76E4);
        assertTrue(floraCell.floraSplatted());
        int alpha = (floraCell.topArgb() >>> 24) & 0xFF;
        assertTrue(
                alpha >= 20 && alpha <= 191,
                "Flora coverage alpha must stay in [20..191], got " + alpha);
        int topG = (floraCell.topArgb() >>> 8) & 0xFF;
        int tintG = (grassTint >>> 8) & 0xFF;
        assertTrue(
                topG >= Math.round(tintG * 0.85f),
                "Biome-tinted short_grass on grass_block must stay in tint space without 0.57x double-darkening (topG="
                        + topG
                        + ", tintG="
                        + tintG
                        + ")");
    }

    @Test
    void cardinalFaceMat6AndFaceTintMask6IsolateAllSixFacesAtLod1() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        int multiFaceBlock = 1;
        b.set(
                multiFaceBlock,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                new int[] {101, 102, 103, 104, 105, 106},
                (1 << 0) | (1 << 2) | (1 << 4),
                0,
                0xFF88AA66,
                0f,
                0f,
                -1L);
        int eastFacade = 2;
        b.set(
                eastFacade,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                new int[] {201, 200, 200, 200, 200, 200},
                0,
                0,
                0xFFB0A090,
                0f,
                0f,
                -1L);
        int westFacade = 3;
        b.set(
                westFacade,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                new int[] {200, 202, 200, 200, 200, 200},
                1 << 1,
                0,
                0xFF60A040,
                0f,
                0f,
                -1L);
        int topRoof = 4;
        b.set(
                topRoof,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                new int[] {300, 300, 303, 300, 300, 300},
                0,
                0,
                0xFF555566,
                0f,
                0f,
                -1L);
        int bottomFloor = 5;
        b.set(
                bottomFloor,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                new int[] {300, 300, 300, 304, 300, 300},
                0,
                0,
                0xFF777777,
                0f,
                0f,
                -1L);
        int southFacade = 6;
        b.set(
                southFacade,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                new int[] {400, 400, 400, 400, 305, 400},
                1 << 4,
                0,
                0xFF50AA40,
                0f,
                0f,
                -1L);
        int northFacade = 7;
        b.set(
                northFacade,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                new int[] {400, 400, 400, 400, 400, 306},
                0,
                0,
                0xFF907060,
                0f,
                0f,
                -1L);
        BlockStateDescriptorTable table = b.build();

        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Cell A (2..3, 4..5, 2..3): uniform 2x2x2 anisotropic block with 6 distinct faceMat6 & 3
        // tinted faces.
        for (int y = 4; y < 6; y++) {
            for (int z = 2; z < 4; z++) {
                for (int x = 2; x < 4; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = multiFaceBlock;
                }
            }
        }
        VoxelSectionSnapshot snapA =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection secA =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapA,
                        1,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(6, secA.quadCount());
        int[] expectedMatsA = {101, 102, 103, 104, 105, 106};
        boolean[] expectedTintsA = {true, false, true, false, true, false};
        for (int q = 0; q < secA.quadCount(); q++) {
            QuadData qd =
                    QuadData.unpack(
                            secA.packedVoxelQuads()[q * 2], secA.packedVoxelQuads()[q * 2 + 1]);
            int d = qd.direction().dir();
            assertEquals(
                    expectedMatsA[d], qd.materialId(), "Anisotropic block dir=" + qd.direction());
            assertEquals(
                    expectedTintsA[d], qd.biomeTint(), "Anisotropic tint dir=" + qd.direction());
        }

        // Cell B (8..9, 4..5, 8..9): +X outermost=eastFacade(untinted), -X
        // outermost=westFacade(tinted).
        Arrays.fill(states, 0);
        for (int y = 4; y < 6; y++) {
            for (int z = 8; z < 10; z++) {
                states[VoxelSectionSnapshot.index(9, y, z)] = eastFacade;
                states[VoxelSectionSnapshot.index(8, y, z)] = westFacade;
            }
        }
        VoxelSectionSnapshot snapB =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection secB =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapB,
                        1,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        QuadData qEast = findFirstQuadByDir(secB, QuadDirection.EAST);
        QuadData qWest = findFirstQuadByDir(secB, QuadDirection.WEST);
        assertEquals(201, qEast.materialId(), "Outermost +X slice must select eastFacade mat");
        assertFalse(
                qEast.biomeTint(),
                "Untinted +X facade must stay untinted despite tinted -X facade");
        assertEquals(202, qWest.materialId(), "Outermost -X slice must select westFacade mat");
        assertTrue(qWest.biomeTint(), "Tinted -X facade must retain biomeTint");

        // Cell C (4..5, 4..5, 12..13): +Y=topRoof, -Y=bottomFloor.
        Arrays.fill(states, 0);
        for (int z = 12; z < 14; z++) {
            for (int x = 4; x < 6; x++) {
                states[VoxelSectionSnapshot.index(x, 5, z)] = topRoof;
                states[VoxelSectionSnapshot.index(x, 4, z)] = bottomFloor;
            }
        }
        VoxelSectionSnapshot snapC =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection secC =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapC,
                        1,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                303,
                findFirstQuadByDir(secC, QuadDirection.UP).materialId(),
                "Outermost +Y must select roof");
        assertEquals(
                304,
                findFirstQuadByDir(secC, QuadDirection.DOWN).materialId(),
                "Outermost -Y must select floor");

        // Cell D (12..13, 4..5, 12..13): +Z=southFacade(tinted), -Z=northFacade(untinted).
        Arrays.fill(states, 0);
        for (int y = 4; y < 6; y++) {
            for (int x = 12; x < 14; x++) {
                states[VoxelSectionSnapshot.index(x, y, 13)] = southFacade;
                states[VoxelSectionSnapshot.index(x, y, 12)] = northFacade;
            }
        }
        VoxelSectionSnapshot snapD =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection secD =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snapD,
                        1,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        QuadData qSouth = findFirstQuadByDir(secD, QuadDirection.SOUTH);
        QuadData qNorth = findFirstQuadByDir(secD, QuadDirection.NORTH);
        assertEquals(305, qSouth.materialId(), "Outermost +Z must select southFacade");
        assertTrue(qSouth.biomeTint(), "Tinted +Z facade must retain biomeTint");
        assertEquals(306, qNorth.materialId(), "Outermost -Z must select northFacade");
        assertFalse(qNorth.biomeTint(), "Untinted -Z facade must stay untinted");
    }

    @Test
    void sunlitSurfaceWithZeroInteriorFaceLightInheritsSectionMaxSkyNotZero() {
        BlockStateDescriptorTable.Builder db = new BlockStateDescriptorTable.Builder(8);
        db.set(
                1,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                new int[] {1, 1, 1, 1, 1, 1},
                0,
                0,
                0xFF808080,
                0f,
                0f,
                -1L);
        BlockStateDescriptorTable table = db.build();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, 0, z)] = 1;
            }
        }
        // Only top-halo section contains open-sky light=15; local cell neighbor light stayed 0.
        light[VoxelSectionSnapshot.index(0, 16, 0)] = (byte) 0xF0;
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap,
                        1,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                15,
                (sec.uniformLight() >>> 4) & 0xF,
                "Sunlit section with maxSkyLightWithTopHalo=15 must never pack uniformLight=0");

        VoxelSectionSnapshot darkDimSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        false,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection darkSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        darkDimSnap,
                        1,
                        table,
                        0xFF45B040,
                        0xFF45B040,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        assertEquals(
                0,
                (darkSec.uniformLight() >>> 4) & 0xF,
                "Dimension without authoritative sky light must remain sky=0");
    }

    private static QuadData findFirstQuadByDir(
            MacroVoxelDownsampler.DownsampledSection sec, QuadDirection dir) {
        for (int q = 0; q < sec.quadCount(); q++) {
            QuadData qd =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[q * 2], sec.packedVoxelQuads()[q * 2 + 1]);
            if (qd.direction() == dir) {
                return qd;
            }
        }
        throw new AssertionError("Missing quad for direction " + dir);
    }

    private static byte[] wrapRawAsValidArchive(byte[] raw) {
        byte[] out = new byte[VclodCodec.HEADER_BYTES + raw.length];
        VclodCodec.writeHeader(out, 0, 0L, 1, raw.length, VclodCodec.contentCrc32(raw));
        System.arraycopy(raw, 0, out, VclodCodec.HEADER_BYTES, raw.length);
        return out;
    }
}
