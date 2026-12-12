package dev.voxelc.core.lod;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.SuperNodeCollapse;
import dev.voxelc.core.streaming.NodeKey;
import dev.voxelc.core.streaming.SectionSourceKind;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0/L1 tests for Track {@code U3} Phase 1 Task 1:
 * {@code SectionMeta.lodAndFlags[10:8]} {@code nodeShift}, proportional {@code LOD 4} {@code topDrop4},
 * {@code quad_setup*} super-node extent, {@code 4×4×4} 64-tree {@code nodeFullOpaque8} collapse,
 * Restricted Octree atomic swaps, and {@code liveDetailFactor} {@code LOD >= 1} wind gate.
 */
final class SuperNodeLayoutTest {

    private static SectionUploadPayload makePayload(
            int sx, int sy, int sz, int nodeShift, int lodLevel, int quadCount, long frameIndex) {
        ByteBuffer quads = ByteBuffer.allocate(quadCount * QuadData.BYTE_SIZE);
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        _ -> true,
                        k -> Math.abs(k.sx()) + Math.abs(k.sz()))
                .voxelQuads(quads, quadCount)
                .lodLevel(lodLevel)
                .nodeShift(nodeShift)
                .build();
    }

    @Test
    void sectionMetaLayoutEncodesNodeShiftBits10To8AndVmaRegionArenaWritesAlignedOrigin() {
        for (int shift = 0; shift <= SectionMetaLayout.MAX_NODE_SHIFT; shift++) {
            int flags = SectionMetaLayout.packLodAndFlags(
                    Math.min(shift, 4), true, true, true, true, shift == 4, shift);
            assertEquals(Math.min(shift, 4), SectionMetaLayout.unpackLod(flags));
            assertEquals(shift, SectionMetaLayout.unpackNodeShift(flags));
            assertEquals(16 << shift, SectionMetaLayout.sectionExtentMeters(flags));
            assertTrue(SectionMetaLayout.isActive(flags));
            assertTrue(SectionMetaLayout.hasTranslucent(flags));
            assertTrue(SectionMetaLayout.hasStream1Bounds(flags));
            assertTrue(SectionMetaLayout.hasUniformLight(flags));
            assertEquals(shift == 4, SectionMetaLayout.isContinuationSlice(flags));
        }
        assertThrows(IllegalArgumentException.class,
                () -> SectionMetaLayout.packLodAndFlags(4, true, false, false, false, false, 5));

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4096, 64)) {
            // Unaligned interior coordinate (17, 1, 33) at nodeShift=4 (256m = 16 sections) must align to (16, 0, 32).
            var res = arena.uploadSection(makePayload(17, 1, 33, 4, 4, 3, 10L));
            assertNotNull(res);
            SectionMetaLayout.SectionMeta meta = arena.sectionMetaAtSlot(res.sectionSlot());
            assertNotNull(meta);
            assertEquals(4, SectionMetaLayout.unpackLod(meta.lodAndFlags()));
            assertEquals(4, SectionMetaLayout.unpackNodeShift(meta.lodAndFlags()));
            assertEquals(256, SectionMetaLayout.sectionExtentMeters(meta.lodAndFlags()));
            assertEquals(16, meta.sectionX());
            assertEquals(0, meta.sectionY());
            assertEquals(32, meta.sectionZ());
        }

        CompiledLodPolicyTable u3 = CompiledLodPolicyTable.u3Default();
        assertEquals(4, u3.maxActiveLod());
        for (int lod = 0; lod <= 4; lod++) {
            assertTrue(u3.isActive(lod), "LOD " + lod + " must be active in u3Default()");
            assertEquals(lod, u3.tier(lod).nodeShift());
            assertEquals(16 << lod, u3.tier(lod).nodeExtentMeters());
        }
        assertEquals(8192.0f, u3.tierMaxRadiusBlocks(4), 1e-3f);
    }

    @Test
    void nodeFullOpaque8CollapsesBuriedSolidAndEmpty64mAnd256mSuperNodesWhileKeepingExposedBoundariesWatertight() {
        // Empty sky 4x4x4 super-node -> EMPTY_AIR (0 GPU slots, 0B disk)
        assertEquals(SuperNodeCollapse.CollapseKind.EMPTY_AIR,
                SuperNodeCollapse.classify4x4x4Collapse(0L, 0L, new byte[6]));

        // Full 4x4x4 solid super-node (64m or 256m) surrounded on all 6 faces by abutting opaque octants -> BURIED_SOLID
        byte[] exactAbuttingNeighbors = {
                (byte) 0x55, // +X neighbor's -X face
                (byte) 0xAA, // -X neighbor's +X face
                (byte) 0x0F, // +Y neighbor's -Y face
                (byte) 0xF0, // -Y neighbor's +Y face
                (byte) 0x33, // +Z neighbor's -Z face
                (byte) 0xCC  // -Z neighbor's +Z face
        };
        assertEquals((byte) 0xFF, SuperNodeCollapse.fold4x4x4OpaqueMask(-1L));
        assertEquals(0, SuperNodeCollapse.computeExposedBoundaryFaceMask6(exactAbuttingNeighbors));
        assertEquals(SuperNodeCollapse.CollapseKind.BURIED_SOLID,
                SuperNodeCollapse.classify4x4x4Collapse(-1L, -1L, exactAbuttingNeighbors));

        // Dropping even ONE abutting octant bit on any face MUST prevent buried-solid collapse (watertight!)
        for (int dir = 0; dir < 6; dir++) {
            byte[] partial = exactAbuttingNeighbors.clone();
            int req = SuperNodeCollapse.oppositeFaceOctantMask(dir);
            int lowestBit = Integer.lowestOneBit(req);
            partial[dir] = (byte) (req & ~lowestBit);
            assertEquals(1 << dir, SuperNodeCollapse.computeExposedBoundaryFaceMask6(partial),
                    "Face " + dir + " must stay exposed when neighbor misses 1 abutting octant");
            assertEquals(SuperNodeCollapse.CollapseKind.EXPOSED_SURFACE,
                    SuperNodeCollapse.classify4x4x4Collapse(-1L, -1L, partial),
                    "Exposed boundary face " + dir + " must NOT collapse to 0 GPU slots");
        }

        // 2x2x2 recursive folding: bit q = 1 iff all 8 child octants are 0xFF
        byte[] children = {
                (byte) 0xFF, (byte) 0xFE, (byte) 0xFF, (byte) 0x00,
                (byte) 0xFF, (byte) 0x7F, (byte) 0xFF, (byte) 0xFF
        };
        assertEquals((byte) 0b1101_0101, SuperNodeCollapse.fold2x2x2OpaqueMask(children));
        assertEquals(SuperNodeCollapse.CollapseKind.EXPOSED_SURFACE,
                SuperNodeCollapse.classify2x2x2Collapse(0xFF, children, exactAbuttingNeighbors));
        assertEquals(SuperNodeCollapse.CollapseKind.EMPTY_AIR,
                SuperNodeCollapse.classify2x2x2Collapse(0, new byte[8], exactAbuttingNeighbors));
    }

    @Test
    void residencyTableAtomicNodeSwapPreventsOverlapAndWakesBuriedSolidTombstones() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        WorldSectionResidencyTable table = new WorldSectionResidencyTable();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4096, 64)) {
            long parentKey = NodeKey.pack(2, 0, 0, 0); // 64m LOD 2 super-node
            var parentRes = arena.uploadSection(makePayload(0, 0, 0, 2, 2, 4, 1L));
            assertNotNull(parentRes);
            table.applyNodeSwapCommit(
                    null,
                    new long[]{parentKey},
                    new byte[]{2},
                    new SectionSourceKind[]{SectionSourceKind.VCLOD_CACHE},
                    new byte[]{0x3F},
                    new byte[]{(byte) 0xFF},
                    new int[]{WorldSectionResidencyTable.GPU_HORIZON_SLOTS});
            assertTrue(table.hasGpuSlot(parentKey));
            assertEquals((byte) 0xFF, table.readNeighborNodeFullOpaque8(parentKey));

            // Install an adjacent collapsed buried-solid super-node at (+1, 0, 0) with 0 GPU slots & nodeFullOpaque8 = 0xFF.
            long buriedKey = NodeKey.neighbor(parentKey, 1, 0, 0);
            table.applyNodeSwapCommit(
                    null,
                    new long[]{buriedKey},
                    new byte[]{2},
                    new SectionSourceKind[]{SectionSourceKind.EMPTY_TOMBSTONE},
                    new byte[]{0},
                    new byte[]{(byte) 0xFF},
                    new int[]{0});
            assertFalse(table.hasGpuSlot(buriedKey), "Buried-solid super-node must occupy 0 GPU slots");
            assertEquals(WorldSectionResidencyTable.STATE_EMPTY, table.stateOf(buriedKey));
            assertEquals((byte) 0xFF, table.readNeighborNodeFullOpaque8(buriedKey));

            // Subdivide parent into 8 nodeShift=1 children via commitNodeSwap + applyNodeSwapCommit (0 overlap!)
            long[] childKeys = new long[8];
            SectionUploadPayload[] childPayloads = new SectionUploadPayload[8];
            byte[] childLods = new byte[8];
            SectionSourceKind[] childSources = new SectionSourceKind[8];
            byte[] childVis = new byte[8];
            byte[] childOpaque = new byte[8];
            int[] childGpuMasks = new int[8];
            for (int oct = 0; oct < 8; oct++) {
                long ck = NodeKey.child(parentKey, oct);
                childKeys[oct] = ck;
                childPayloads[oct] = makePayload(
                        PackedNodeKey.originSectionX(ck),
                        PackedNodeKey.originSectionY(ck),
                        PackedNodeKey.originSectionZ(ck),
                        1, 1, 2, 2L);
                childLods[oct] = 1;
                childSources[oct] = SectionSourceKind.VCLOD_CACHE;
                childVis[oct] = 0x3F;
                childOpaque[oct] = (byte) 0xFF;
                childGpuMasks[oct] = WorldSectionResidencyTable.GPU_HORIZON_SLOTS;
            }
            VmaRegionArena.SwapResult swap = arena.commitNodeSwap(2L, new long[]{parentKey}, childPayloads);
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, swap.status());
            table.applyNodeSwapCommit(
                    new long[]{parentKey}, childKeys, childLods, childSources, childVis, childOpaque, childGpuMasks);

            assertFalse(table.hasGpuSlot(parentKey), "Parent must retire atomically on child swap");
            for (long ck : childKeys) {
                assertTrue(table.hasGpuSlot(ck));
                assertFalse(table.hasResidentAncestorOrDescendant(ck),
                        "No resident parent+child overlap permitted");
                assertTrue(table.isRestrictedOctreeBalanced(ck),
                        "Shift-1 child adjacent to shift-2 buried/resident node satisfies 2:1 balance");
            }

            // If buriedKey's neighbor at shift=2 opens up (loses opacity bit), buriedKey MUST wake up to DIRTY!
            long openerKey = NodeKey.neighbor(buriedKey, 1, 0, 0);
            table.applyNodeSwapCommit(
                    null, new long[]{openerKey}, new byte[]{2},
                    new SectionSourceKind[]{SectionSourceKind.VCLOD_CACHE},
                    new byte[]{0x3F}, new byte[]{(byte) 0xFF},
                    new int[]{WorldSectionResidencyTable.GPU_HORIZON_SLOTS});
            long gen = table.generationOf(openerKey);
            assertTrue(table.publishNodeFullOpaque8(openerKey, table.worldEpoch(), gen, (byte) 0x00));
            assertEquals(WorldSectionResidencyTable.STATE_DIRTY, table.stateOf(buriedKey),
                    "Collapsed buried-solid node must wake to STATE_DIRTY when a neighbor loses opacity");
        }
    }

    @Test
    @Tag("contract")
    void superNodeExtentProportionalTopDrop4AndLiveDetailFactorGateCompileAndMatchContract() throws IOException {
        Path shaders = Path.of("src/main/resources/assets/voxelc/shaders");
        String v2Types = Files.readString(shaders.resolve("common/v2_types.slang"), StandardCharsets.UTF_8);
        String quadSetup = Files.readString(shaders.resolve("passes/quad_setup.slang"), StandardCharsets.UTF_8);
        String quadSetupGeneral = Files.readString(shaders.resolve("passes/quad_setup_general.slang"), StandardCharsets.UTF_8);
        String blitVoxel = Files.readString(shaders.resolve("passes/blit_voxel.slang"), StandardCharsets.UTF_8);
        String chainLod = Files.readString(shaders.resolve("common/chain_lod.slang"), StandardCharsets.UTF_8);
        String voxelcApi = Files.readString(shaders.resolve("api/voxelc_api.slang"), StandardCharsets.UTF_8);

        assertTrue(v2Types.contains("getSectionNodeShift("), "v2_types.slang must define getSectionNodeShift");
        assertTrue(v2Types.contains("float(d << (max(cellShift, 4u) - 4u))"),
                "v2_types.slang evalQuadTopDropMeters must scale proportionally for cellShift >= 4");
        assertTrue(quadSetup.contains("getSectionNodeShift(meta)")
                        && quadSetup.contains("float(16u << nodeShift)"),
                "quad_setup.slang must compute sectionExtent = float(16u << nodeShift)");
        assertTrue(quadSetup.contains("evalQuadTopDropMeters(q, sectionLod)"),
                "quad_setup.slang must pass cellShift/sectionLod to evalQuadTopDropMeters");
        assertTrue(quadSetupGeneral.contains("getSectionNodeShift(meta)")
                        && quadSetupGeneral.contains("float(16u << nodeShift)"),
                "quad_setup_general.slang must compute sectionExtent = float(16u << nodeShift)");
        assertTrue(quadSetupGeneral.contains("g_SecMinDistEff"),
                "quad_setup_general.slang must preserve sign-bit g_SecMinDistEff gate");
        assertFalse(blitVoxel.contains("getSectionNodeShift"),
                "blit_voxel.slang must require zero nodeShift math (+0 VGPR)");
        assertTrue(chainLod.contains("sectionLod > 0u") && voxelcApi.contains("uint sectionLod = 0u"),
                "Stage-3 vertex-wind liveDetailFactor must strictly gate to 0.0 for LOD >= 1");

        String probe = """
                import api.voxelc_api;
                import common.v2_types;
                [[vk::binding(0, 1)]] StructuredBuffer<SectionMeta> uMetas;
                [[vk::binding(1, 1)]] StructuredBuffer<QuadData> uQuads;
                [[vk::binding(2, 1)]] RWStructuredBuffer<float4> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let m = uMetas[0];
                    let q = uQuads[0];
                    let shift = getSectionNodeShift(m);
                    let ext = float(16u << shift);
                    let drop4 = evalQuadTopDropMeters(q, 4u);
                    let windLod0 = voxelcEvalLiveDetailFactor(32.0, 96.0, 0u);
                    let windLod1 = voxelcEvalLiveDetailFactor(32.0, 96.0, 1u);
                    uOut[0] = float4(ext, drop4, windLod0, windLod1);
                }
                """;
        ShaderCompilerBackend compiler = SharedTestShaderCompiler.backend();
        CompiledArtifact compiled = compiler.compile(CompileRequest.inline(
                "super_node_u3_probe", probe, "probeMain",
                ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
    }
}
