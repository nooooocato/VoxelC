package dev.voxelc.debug.core.repro;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L3 real-GPU headless Vulkan replay test verifying {@link HeadlessReproRunner} replays a compacted
 * {@code SCRUBBED_CI} {@code .voxelc-repro} archive on a real Vulkan 1.2 + {@code
 * VK_LAYER_KHRONOS_validation} device with 0 VVL errors, 0 VMA leaks, and visible rasterized
 * output.
 */
@Tag("gpu")
final class HeadlessReproRunnerGpuTest {

    @TempDir Path tempDir;

    @Test
    void replaysScrubbedCiReproBundleHeadlessWithZeroVvlErrorsAndZeroVmaLeaks() throws Exception {
        int width = 64;
        int height = 64;

        // Build a camera looking along -Z at a 4x4 SOUTH-facing Stream 0 voxel quad at z = -4
        float[] vp = new float[16];
        float f = (float) (1.0 / Math.tan(Math.toRadians(35.0)));
        vp[0] = f;
        vp[5] = -f;
        vp[11] = -1.0f;
        vp[14] = 0.05f;

        // Generous frustum planes covering the forward hemisphere
        float[] planes = new float[24];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000.0f;
        }

        ByteBuffer uFrameBuf =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        FrameUniformsLayout.writeTo(
                FrameUniformsLayout.FrameUniforms.builder()
                        .camRelViewProj(vp)
                        .frustumPlanes(planes)
                        .cameraSection(0, 0, 0, 1)
                        .cameraFrac(2.0f, 2.0f, 4.0f, 256.0f)
                        .viewport(width, height)
                        .binningAndDebug(65536, 0, 0, 65536)
                        .hiZ(0, 1, width, height)
                        .build(),
                uFrameBuf,
                0);

        ByteBuffer uShadingBuf =
                ByteBuffer.allocate(ShadingUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ShadingUniformsLayout.writeTo(
                ShadingUniformsLayout.vanillaOverworldDefaults(), uShadingBuf, 0);

        ByteBuffer uSkyBuf =
                ByteBuffer.allocate(SkyAndCloudUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        SkyAndCloudUniformsLayout.writeTo(SkyAndCloudUniformsLayout.disabledDefaults(), uSkyBuf, 0);

        // Place a 4x4 SOUTH (+Z) quad at local (0, 0, 15) in section (0, 0, -1):
        // secOrigin = (0, 0, -16) - (2, 2, 4) = (-2, -2, -20); + local z=15 + SOUTH(+1) => camRel z
        // = -4.0!
        QuadData quad =
                new QuadData(0, 0, 15, 4, 4, QuadDirection.SOUTH, 3, 3, 3, 3, false, 1, false, 0);
        MaterialEntryLayout.MaterialEntry mat =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        MaterialEntryLayout.TINT_NONE,
                        0,
                        0,
                        PackedTextureHandle.blockAtlas(),
                        PackedTextureHandle.alphaNone(),
                        0);
        MaterialVariantLayout.MaterialVariant variant =
                new MaterialVariantLayout.MaterialVariant(
                        0f, 0f, 1f, 1f, 0, PackedTextureHandle.blockAtlas());

        byte[] lightGrid = new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION];
        Arrays.fill(lightGrid, (byte) 0xFF);
        int[] biomePalette = new int[256];
        Arrays.fill(biomePalette, 0xFFFFFFFF);
        byte[] atlas = new byte[16 * 16 * 4];
        Arrays.fill(atlas, (byte) 0xFF);

        ReproBundle.ReproBundleData bundle =
                ReproBundleCodec.compactAndBuild(
                        new ReproBundleCodec.RawCaptureInput(
                                "gpu_smoke_repro",
                                ReproBundle.TextureMode.SCRUBBED_CI,
                                ReproBundle.HiZInitMode.SINGLE_FRAME_HIZ0,
                                width,
                                height,
                                uFrameBuf.array(),
                                uShadingBuf.array(),
                                uSkyBuf.array(),
                                List.of(
                                        new ReproBundleCodec.RawSectionInput(
                                                5,
                                                0,
                                                0,
                                                -1,
                                                SectionMetaLayout.FLAG_ACTIVE,
                                                0,
                                                List.of(quad),
                                                List.of(),
                                                lightGrid,
                                                biomePalette)),
                                Map.of(1, mat),
                                Map.of(0, variant),
                                Map.of(),
                                List.of(),
                                atlas,
                                16,
                                16));

        Path archive = tempDir.resolve("gpu_smoke_repro.voxelc-repro");
        ReproBundleCodec.writeArchive(bundle, archive);

        HeadlessReproRunner.ReplayResult result =
                HeadlessReproRunner.replay(archive, SharedTestShaderCompiler.backend());
        assertTrue(result.ok(), "Headless repro replay failed: " + result.error());
        assertEquals(List.of(), result.vvlErrors(), "Headless repro must produce 0 VVL errors");
        assertEquals(
                0, result.vmaLeakedAllocations(), "Headless repro must leak 0 VMA allocations");
        assertTrue(
                result.nonSkyPixelCount() > 0,
                "Expected rasterized quad pixels in VIS_BUFFER, got nonSkyPixelCount="
                        + result.nonSkyPixelCount());
    }
}
