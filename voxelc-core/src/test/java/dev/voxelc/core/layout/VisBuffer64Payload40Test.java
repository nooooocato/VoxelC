package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Stage 1 Phase 1 tests for 40-bit {@link VisBuffer64} ({@code revZ24 + 22b ownerSlot + 16b
 * localIndex}), ABI vs runtime resident-section capacity decoupling (preventing 29.1 GiB VRAM /
 * heap OOM on 8 GB GPUs), subnormal depth sky-alias guard, {@code RasterQuad.edgeCornerBits[31:24]}
 * hi8 storage, and {@code FrameUniforms.activeSectionSlotCap}.
 */
final class VisBuffer64Payload40Test {

    @Test
    void abiMaxOwnerSlotsDecoupledFromStage1RuntimeCapPrevents8GbOom() {
        assertEquals(1 << 22, PrimId.ABI_MAX_OWNER_SLOTS);
        assertEquals((1 << 22) - 1, PrimId.ABI_MAX_OWNER_SLOT);
        assertEquals(16_384, ConfigKey.MAX_RESIDENT_SECTIONS.defaultInt());
        assertEquals(16_384, FrameUniformsLayout.MAX_RESIDENT_SECTIONS);

        // Simulate 8 GiB desktop GPU (GTX 1070 GP104)
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        AdaptiveParameterSolver.SolvedParameters solved =
                AdaptiveParameterSolver.solve(gtx1070, 1920, 1080);
        assertEquals(
                PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS,
                solved.maxResidentSections(),
                "Arena V3 8 GiB GPU unlocks 262,144 resident sections while staying far below 4,194,304 ABI cap");

        VmaBufferFactory.ArenaCapacityConfig decoupled =
                AdaptiveParameterSolver.solveArenaCapacityConfig(gtx1070);
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> pools =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(decoupled);
        long totalArenaBytes =
                pools.values().stream().mapToLong(VmaBufferFactory.PoolSpec::byteSize).sum();
        assertTrue(
                totalArenaBytes + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES
                        <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES,
                "8 GiB GPU decoupled Arena V3 + 24 MiB ClipmapVolume3D must stay <= 1.8 GiB, got "
                        + totalArenaBytes);

        ViewportSizing sizing =
                ViewportSizing.compute(1920, 1080, solved.maxSetupQuads(), 2_097_152);
        assertEquals((1L + 16_384L) * 4L, sizing.occludedSectionListBytes());
        assertEquals(16_384L * 4L, sizing.sectionOrderBytes());
        assertEquals(
                262_144L * 8L,
                sizing.occludedQuadsBytes(),
                "uOccludedQuads widened to uint2 (8B/entry = 2 MiB)");
    }

    @Test
    void payload40RoundTripsHighOwnerSlotsAbove65535AndDynamicStream() {
        int highSlot = PrimId.ABI_MAX_OWNER_SLOT; // 4,194,303 (> 65,535 -> hi8 low 6 bits = 0x3F)
        long voxel40 = PrimId.packStaticVoxel40(highSlot, 65_535);
        assertEquals(PrimId.STREAM_STATIC_VOXEL_8B, PrimId.streamType40(voxel40));
        assertEquals(highSlot, PrimId.ownerSlot40(voxel40));
        assertEquals(65_535, PrimId.localIndex40(voxel40));
        assertEquals(0x3F, PrimId.payloadHi8(voxel40));
        assertEquals(0xFFFF_FFFF, PrimId.payloadLo32(voxel40));
        assertEquals(
                voxel40,
                PrimId.fromLo32Hi8(PrimId.payloadLo32(voxel40), PrimId.payloadHi8(voxel40)));

        long general40 = PrimId.packStaticGeneral40(100_000, 1_234);
        assertEquals(PrimId.STREAM_STATIC_GENERAL_80B, PrimId.streamType40(general40));
        assertEquals(100_000, PrimId.ownerSlot40(general40));
        assertEquals(1_234, PrimId.localIndex40(general40));
        assertEquals((1 << 6) | (100_000 >>> 16), PrimId.payloadHi8(general40));

        long dyn40 = PrimId.packDynamic40(0x1234_5678);
        assertEquals(PrimId.STREAM_DYNAMIC_GENERAL_80B, PrimId.streamType40(dyn40));
        assertEquals(0x1234_5678, PrimId.dynamicIndex40(dyn40));
        assertEquals(0x80, PrimId.payloadHi8(dyn40));
        assertTrue(PrimId.isDynamic40(dyn40));
        assertFalse(PrimId.isEmpty40(dyn40));

        assertEquals(0xFF_FFFF_FFFFL, PrimId.EMPTY_VIS_PAYLOAD_40);
        assertTrue(PrimId.isEmpty40(PrimId.EMPTY_VIS_PAYLOAD_40));

        assertThrows(
                IllegalArgumentException.class,
                () -> PrimId.packStaticVoxel40(PrimId.ABI_MAX_OWNER_SLOTS, 0));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticGeneral40(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticVoxel40(0, 65_536));
    }

    @Test
    void visBuffer64RevZ24PreservesOrderingAndGuardsSubnormalSkyAlias() {
        long highSlotPayload = PrimId.packStaticGeneral40(3_000_000, 42_000);
        long lowSlotPayload = PrimId.packStaticVoxel40(10, 7);

        long farVis = VisBuffer64.pack(0.25f, highSlotPayload);
        long nearVis = VisBuffer64.pack(0.75f, lowSlotPayload);
        long maxVis = VisBuffer64.pack(1.0f, highSlotPayload);

        assertFalse(VisBuffer64.isSkyVis(farVis));
        assertEquals(0.25f, VisBuffer64.unpackRevZ(farVis), 1e-6f);
        assertEquals(highSlotPayload, VisBuffer64.unpackPayload40(farVis));
        assertEquals(PrimId.payloadHi8(highSlotPayload), VisBuffer64.unpackPayloadHi8(farVis));
        assertEquals(PrimId.payloadLo32(highSlotPayload), VisBuffer64.unpackPayloadLo32(farVis));
        assertEquals(1.0f, VisBuffer64.unpackRevZ(maxVis), 0.0f);

        assertTrue(VisBuffer64.compareUnsigned(VisBuffer64.EMPTY_VIS_ENTRY, farVis) < 0);
        assertTrue(VisBuffer64.compareUnsigned(farVis, nearVis) < 0);
        assertTrue(VisBuffer64.compareUnsigned(nearVis, maxVis) < 0);

        // Equal depth tie-breaks on full 40-bit payload (hi8 first, then lo32)
        long tieLow = VisBuffer64.pack(0.5f, lowSlotPayload);
        long tieHigh = VisBuffer64.pack(0.5f, highSlotPayload);
        assertTrue(VisBuffer64.compareUnsigned(tieLow, tieHigh) < 0);
        assertEquals(tieHigh, VisBuffer64.maxUnsigned(tieLow, tieHigh));

        // Subnormal sky-alias guard: float bits 1..63 shift down to revZ24 == 0 -> must map to
        // EMPTY_VIS_ENTRY
        float subnormalZero = Float.intBitsToFloat(63);
        assertTrue(subnormalZero > 0.0f);
        assertEquals(0, VisBuffer64.quantizeRevZ24(subnormalZero));
        long subnormalPacked = VisBuffer64.pack(subnormalZero, highSlotPayload);
        assertEquals(VisBuffer64.EMPTY_VIS_ENTRY, subnormalPacked);
        assertTrue(VisBuffer64.isSkyVis(subnormalPacked));

        // Smallest non-zero revZ24 (float bits == 64 -> revZ24 == 1) must NOT alias sky
        float smallestNonSky = Float.intBitsToFloat(64);
        assertEquals(1, VisBuffer64.quantizeRevZ24(smallestNonSky));
        long nonSkyPacked = VisBuffer64.pack(smallestNonSky, highSlotPayload);
        assertFalse(VisBuffer64.isSkyVis(nonSkyPacked));
        assertEquals(highSlotPayload, VisBuffer64.unpackPayload40(nonSkyPacked));
    }

    @Test
    void rasterQuadEdgeCornerBitsPacksHi8WithoutClobberingCornerMasks() {
        int packed = RasterQuadLayout.packEdgeCornerBits(1, 2, 3, 0, 2, 0x7B);
        assertEquals(1, RasterQuadLayout.unpackEdgeCornerBits(packed, 0));
        assertEquals(2, RasterQuadLayout.unpackEdgeCornerBits(packed, 1));
        assertEquals(3, RasterQuadLayout.unpackEdgeCornerBits(packed, 2));
        assertEquals(0, RasterQuadLayout.unpackEdgeCornerBits(packed, 3));
        assertEquals(2, RasterQuadLayout.unpackEdgeCornerBits(packed, 4));
        assertEquals(0x7B, RasterQuadLayout.unpackPayloadHi8(packed));
    }

    @Test
    void frameUniformsPacksActiveSectionSlotCapInsideTuningParamsXWithoutGrowing272B() {
        FrameUniformsLayout.FrameUniforms uniforms =
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(new float[16])
                        .frustumPlanes(new float[24])
                        .cameraSection(0, 0, 0, 128)
                        .cameraFrac(0.0f, 0.0f, 0.0f, 128.0f)
                        .viewport(1280, 720)
                        .microThresholds(16, 8)
                        .activeSectionSlotCap(65_536)
                        .build();

        ByteBuffer buf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(uniforms, buf, 0);
        FrameUniformsLayout.FrameUniforms decoded = FrameUniformsLayout.readFrom(buf, 0);

        assertEquals(336, FrameUniformsLayout.BYTE_SIZE);
        assertEquals(16, decoded.microMaxPixels());
        assertEquals(8, decoded.microCutoutMaxPixels());
        assertEquals(65_536, decoded.activeSectionSlotCap());
        assertEquals(65_536, decoded.effectiveActiveSectionSlotCap());
    }
}
