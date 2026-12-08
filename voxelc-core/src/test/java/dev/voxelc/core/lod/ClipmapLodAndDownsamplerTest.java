package dev.voxelc.core.lod;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for Phase 4 ({@code FR-5}): 2D XZ cylindrical full-height {@link ClipmapLodManager},
 * optical non-bald {@link MacroVoxelDownsampler}, and pure-Java LZ4 {@link VclodCodec}.
 */
final class ClipmapLodAndDownsamplerTest {

    @Test
    void clipmapLodManagerCoversFullHeightDuringHighAltitudeFlightAndEnforcesTwoChunkHysteresis() {
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 128, ConfigKey.LAYER_SESSION);
        cfg.setInt(ConfigKey.CLIPMAP_MAX_LOD, 5, ConfigKey.LAYER_SESSION);

        ClipmapVolume3DManager vol3d = new ClipmapVolume3DManager((_, _, _, _, _, _, _, _, _) -> { });
        ClipmapLodManager mgr = new ClipmapLodManager();

        // High-altitude flight at Y = 500 blocks above Overworld terrain [-64..320]!
        mgr.updateFrame(cfg, 1440, 1.428148f, 0.0, 500.0, 0.0, -64, 320, vol3d);

        // 1. Ground directly below (sx=0, sy=4 [Y=64..80], sz=0) MUST stay covered (2D XZ cylindrical)!
        assertTrue(mgr.isWithinCylindricalCoverage(0, 4, 0, -4, 19),
                "2D XZ cylindrical coverage must never evict ground below Y=500 high-altitude flight");
        // 2. 3D Euclidean distance from Y=500 to Y=72 is ~428m -> ground shifts cleanly to LOD >= 1!
        int groundLod = mgr.selectSectionLod(0, 4, 0, -1);
        assertTrue(groundLod >= 1 && groundLod <= 5,
                "High-altitude ground must smoothly select LOD >= 1 via 3D distance, got " + groundLod);
        // 3. ClipmapVolume3D volCenterY[0] stays terrain-anchored (NOT centered at Y=500 empty sky)!
        assertTrue(vol3d.volumeCenterYBlocks(0) < 320,
                "Terrain-clamped ClipmapVolume3D must remain anchored to terrain during Y=500 flight");

        // 4. >= 2-chunk (32-block) hysteresis band prevents ring-boundary thrashing!
        float r0 = mgr.ringOuterRadiusBlocks(0);
        assertEquals(0, mgr.selectLodWithHysteresis(r0 + 16.0, 0),
                "Crossing R_0 by +16 blocks (< 32-block hysteresis) must stay at LOD 0");
        assertEquals(1, mgr.selectLodWithHysteresis(r0 + 33.0, 0),
                "Crossing R_0 + 32 blocks must coarsen to LOD 1");
        assertEquals(1, mgr.selectLodWithHysteresis(r0 - 16.0, 1),
                "Retreating inside R_0 by -16 blocks (< 32-block hysteresis) must stay at LOD 1");
        assertEquals(0, mgr.selectLodWithHysteresis(r0 - 33.0, 1),
                "Retreating below R_0 - 32 blocks must refine back to LOD 0");

        int fadePacked = ClipmapLodManager.packTransitionFade(0.125f, 0.25f, true);
        assertTrue(SectionMetaLayout.isFadeIn(fadePacked));
        assertTrue(SectionMetaLayout.unpackFadePhase8(fadePacked) >= 120);
    }

    @Test
    void macroVoxelDownsamplerPreservesCanopiesTrunksFloraSplatNightVillagesAndGrassSideComposite() {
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

        b.set(stoneId, BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(), 0, 0, 1.0f, 10, 0, 0xFF808080, 0f, 0f);
        b.set(grassId, BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0, 0, 1.0f, 11, 12, 0xFF7A5A3A, 0f, 0f);
        b.set(leavesId, BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0, 1, 0.72f, 20, 0, 0xFFFFFFFF, 0f, 0f);
        b.set(trunkId, BlockStateFlagBit.VERTICAL_COLUMN.mask(), 0, 0, 1.0f, 21, 0, 0xFF6B4F2E, 0f, 0f);
        b.set(wheatId, BlockStateFlagBit.SURFACE_FLORA.mask(), 0, 2, 0.45f, 22, 0, 0xFFE6C83A, 0.85f, 0.5f);
        b.set(torchId, BlockStateFlagBit.CUTOUT.mask(), 14, 0, 0.15f, 23, 0, 0xFFFFCC44, 0.4f, 0.2f);
        b.set(glassId, BlockStateFlagBit.GLASS_SHELL.mask(), 0, 0, 0.25f, 24, 0, 0xFF99CCFF, 0f, 0f);
        b.set(portalId, BlockStateFlagBit.PORTAL_EMISSIVE.mask(), 11, 0, 0.65f, 25, 0, 0xFFAA33FF, 0f, 0f);
        b.set(chestBeId, BlockStateFlagBit.STATIC_BE_PROXY.mask(), 0, 0, 0.8f, 26, 0, 0xFFA56B2A, 0f, 0f);
        BlockStateDescriptorTable table = b.build();

        int n = 4; // LOD 2 (4x4x4 = 64 voxels)
        int[] states = new int[n * n * n];
        int[] above = new int[n * n];

        // 1. Anisotropic Beer-Lambert canopy survival: 20% sparse foliage voxels still survive non-bald!
        Arrays.fill(states, 0);
        for (int z = 0; z < n; z++) {
            for (int x = 0; x < n; x++) {
                if (((x + z) & 1) == 0) {
                    states[z * n + x] = leavesId; // 8/64 = 12.5% volume, 50% top cover -> survives Beer-Lambert!
                }
            }
        }
        MacroVoxelDownsampler.MacroCell canopyCell =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFF3FA035);
        assertTrue(canopyCell.solid(), "Beer-Lambert canopy must survive instead of balding at LOD 2");
        assertEquals(20, canopyCell.materialId());
        assertTrue(canopyCell.porosityAo() >= 1 && canopyCell.porosityAo() <= 3);

        // 2. Vertical continuity (>= N/2): 1x1 tree trunk column survives in 4x4x4 cell!
        Arrays.fill(states, 0);
        states[(0 * n + 1) * n + 1] = trunkId;
        states[(1 * n + 1) * n + 1] = trunkId;
        states[(2 * n + 1) * n + 1] = trunkId; // 3/4 >= 2 -> survives!
        MacroVoxelDownsampler.MacroCell trunkCell =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFF3FA035);
        assertTrue(trunkCell.solid(), "Vertical trunk column (>= N/2) must survive downsampling");
        assertEquals(21, trunkCell.materialId());

        // 3. Wheat field +Y surface-flora top-splat + dual-layer grass-side biome composite + night torch radiance!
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
        assertTrue(wheatGround.floraSplatted(), "Wheat atop grass must set floraSplatted for +Y FLAG_FLORA_SPLAT");
        assertEquals(12, wheatGround.sideMaterialId(), "Grass-side overlay must route side face to overlayMaterialId");
        assertEquals(14, wheatGround.emittedLight(), "Night-village torch lightEmission >= 4 must be preserved");
        assertTrue(((wheatGround.topArgb() >>> 16) & 0xFF) > ((0xFF7A5A3A >>> 16) & 0xFF),
                "Golden wheat top-splat must brighten red/green channel toward wheat albedo");

        // 4. Special proxies: portal & >64m static BE proxy survive cleanly
        Arrays.fill(states, 0);
        states[0] = portalId;
        MacroVoxelDownsampler.MacroCell portalCell =
                MacroVoxelDownsampler.downsampleCell(states, null, n, 2, table, 0xFFFFFFFF);
        assertTrue(portalCell.solid());
        assertEquals(25, portalCell.materialId());
        assertTrue(portalCell.emittedLight() >= 11);

        // 5. Emitted macro quads carry QuadData.FLAG_FLORA_SPLAT on +Y face!
        MacroVoxelDownsampler.MacroCell[] grid = new MacroVoxelDownsampler.MacroCell[4096];
        grid[(4 << 8) | (4 << 4) | 4] = wheatGround;
        MacroVoxelDownsampler.DownsampledSection sec = MacroVoxelDownsampler.emitMacroQuads(2, grid);
        assertEquals(6, sec.quadCount());
        boolean sawTopFloraSplat = false;
        for (int i = 0; i < sec.quadCount(); i++) {
            int w0 = sec.packedVoxelQuads()[i * 2];
            int w1 = sec.packedVoxelQuads()[i * 2 + 1];
            QuadData decoded = QuadData.unpack(w0, w1);
            if (decoded.direction() == dev.voxelc.core.layout.QuadDirection.UP && decoded.floraSplat()) {
                sawTopFloraSplat = true;
            }
        }
        assertTrue(sawTopFloraSplat, "+Y quad of flora-splatted macro cell must carry QuadData.FLAG_FLORA_SPLAT");
    }

    @Test
    void vclodLz4CodecRoundTripsCompressesAndRejectsCorruption() {
        int[] repeatedQuads = new int[512];
        for (int i = 0; i < repeatedQuads.length; i++) {
            repeatedQuads[i] = 0x10203000 | (i & 7);
        }
        int[] palette = {0xFFFFFFFF, 0xFF45B040, 0xFFE6C83A};
        long keyA = ChunkResidencyTable.packSectionPos(12, 4, -8);
        long keyB = ChunkResidencyTable.packSectionPos(13, 4, -8);
        List<VclodCodec.RegionEntry> input = List.of(
                new VclodCodec.RegionEntry(keyA, (byte) 2, (short) 0x7FFF, (byte) 0xF0, repeatedQuads, palette),
                new VclodCodec.RegionEntry(keyB, (byte) 3, (short) 0x00FF, (byte) 0xF4, repeatedQuads, palette));

        byte[] archive = VclodCodec.encodeRegion(input);
        int rawEstimate = input.get(0).rawByteEstimate() + input.get(1).rawByteEstimate();
        assertTrue(archive.length < rawEstimate / 2,
                "LZ4 compression must shrink repetitive voxel quad streams by >50% (" + archive.length + " vs " + rawEstimate + ")");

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
    }
}
