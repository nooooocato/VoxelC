package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.mixin.LevelRendererMixin;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.GreedyMesher;
import dev.voxelc.schema.meshing.SectionSnapshot;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;

/**
 * Headless TDD tests for Phase 2: post-FrameGraphBuilder.execute {@link LevelRendererMixin} hook
 * placement and baseline {@link MaterialTable} SSBO packing/upload.
 */
final class Phase2MaterialAndHookTest {

    @Test
    void levelRendererMixinSeparatesCameraCaptureAtHeadFromRenderAfterFrameGraphExecute() {
        Inject headInject = null;
        Inject afterExecuteInject = null;
        for (Method m : LevelRendererMixin.class.getDeclaredMethods()) {
            Inject inject = m.getAnnotation(Inject.class);
            if (inject == null || !Arrays.asList(inject.method()).contains("render")) {
                continue;
            }
            for (At at : inject.at()) {
                if ("HEAD".equals(at.value())) {
                    headInject = inject;
                } else if ("INVOKE".equals(at.value())
                        && at.target().contains("FrameGraphBuilder;execute(")
                        && at.shift() == At.Shift.AFTER) {
                    afterExecuteInject = inject;
                }
            }
        }
        assertNotNull(headInject, "LevelRendererMixin must capture camera state at render HEAD");
        assertNotNull(
                afterExecuteInject,
                "LevelRendererMixin must dispatch VoxelC frame AFTER FrameGraphBuilder.execute");
    }

    @Test
    void blockMaterialRegistryPopulatesAndUploadsMaterialPools() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int matId =
                registry.registerDirect(
                        MaterialEntryLayout.TINT_GRASS, 0.25f, 0.5f, 0.375f, 0.625f);
        assertEquals(1, matId);

        Map<ArenaPoolId, ByteBuffer> written = new EnumMap<>(ArenaPoolId.class);
        ArenaPoolBackend recordingBackend =
                new ArenaPoolBackend() {
                    @Override
                    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {}

                    @Override
                    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
                        ByteBuffer copy = ByteBuffer.allocate(src.remaining()).order(src.order());
                        copy.put(src.duplicate());
                        copy.flip();
                        written.put(pool, copy);
                    }

                    @Override
                    public void destroyAll() {}
                };

        registry.uploadTo(recordingBackend);

        ByteBuffer tableBuf = written.get(ArenaPoolId.MATERIAL_TABLE);
        ByteBuffer varBuf = written.get(ArenaPoolId.MATERIAL_VARIANTS);
        assertNotNull(tableBuf, "MATERIAL_TABLE pool must be written");
        assertNotNull(varBuf, "MATERIAL_VARIANTS pool must be written");
        assertEquals(2 * MaterialEntryLayout.BYTE_SIZE, tableBuf.remaining());
        assertEquals(2 * MaterialVariantLayout.BYTE_SIZE, varBuf.remaining());

        MaterialEntryLayout.MaterialEntry entry1 =
                MaterialEntryLayout.readFrom(tableBuf, MaterialEntryLayout.BYTE_SIZE);
        assertEquals(1, entry1.variantCount());
        assertEquals(1, entry1.variantOffset());
        assertEquals(MaterialEntryLayout.TINT_GRASS, entry1.tintType());
    }

    @Test
    void ensureReversedZProjectionConvertsForwardZToReversedZ() {
        Matrix4f forwardProj =
                new Matrix4f()
                        .setPerspective(
                                (float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256.0f, true);
        assertEquals(false, RenderpearlCameraExtractor.isReversedZProjection(forwardProj));

        Matrix4f reversedProj = RenderpearlCameraExtractor.ensureReversedZProjection(forwardProj);
        assertTrue(RenderpearlCameraExtractor.isReversedZProjection(reversedProj));

        Vector4f nearClip = new Vector4f(0f, 0f, -0.05f, 1f).mul(reversedProj);
        Vector4f farClip = new Vector4f(0f, 0f, -256.0f, 1f).mul(reversedProj);
        assertEquals(1.0f, nearClip.z / nearClip.w, 1e-4f);
        assertEquals(0.0f, farClip.z / farClip.w, 1e-4f);
    }

    @Test
    void vmaRegionArenaSupportsSectionSortOrderUpload() {
        ArenaPoolBackend noop =
                new ArenaPoolBackend() {
                    @Override
                    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {}

                    @Override
                    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {}

                    @Override
                    public void destroyAll() {}
                };
        try (VmaRegionArena arena = new VmaRegionArena(noop, 1024, 16)) {
            arena.uploadSection(
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(1, 4, -2), 1L, _ -> true, _ -> 0)
                            .voxelQuads(ByteBuffer.allocate(8), 1)
                            .generalQuads(ByteBuffer.allocate(0), 0)
                            .build());

            assertTrue(arena.isActive(0));
            assertEquals(1, arena.sectionX(0));
            assertEquals(4, arena.sectionY(0));
            assertEquals(-2, arena.sectionZ(0));

            List<Integer> uploadedSlots = new ArrayList<>();
            SectionSortOrder sort = new SectionSortOrder();
            boolean ran =
                    sort.updateAndUpload(
                            0x1234L,
                            0.0,
                            64.0,
                            0.0,
                            arena.activeSectionSlotBound(),
                            arena,
                            true,
                            (_, _, data) -> {
                                while (data.remaining() >= 4) {
                                    uploadedSlots.add(data.getInt());
                                }
                            });
            assertTrue(ran);
            assertEquals(List.of(0), uploadedSlots);
        }
    }

    @Test
    void renderpearlResolveBridgeDraws3Vertices1InstanceAtOffset0() throws Exception {
        String src =
                Files.readString(
                        Path.of(
                                "src/client/java/dev/voxelc/adapter/backend/vulkan/RenderpearlResolveBridge.java"));
        assertTrue(
                src.contains("pass.draw(3, 1, 0, 0);"),
                "RenderPass.draw forwards (vertexCount, instanceCount, firstVertex, firstInstance) to vkCmdDraw; must be (3, 1, 0, 0)");
    }

    @Test
    void blockMaterialRegistrySupportsMultipleD4VariantsAndOverlay() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int overlayId =
                registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0.25f, 0.25f, 0.5f, 0.5f);
        int grassSideId =
                registry.registerDirect(
                        MaterialEntryLayout.TINT_GRASS_SIDE,
                        overlayId,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.0f,
                                        0.0f,
                                        0.25f,
                                        0.25f,
                                        MaterialVariantLayout.packUvTransform(0, false, false),
                                        1),
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.0f,
                                        0.0f,
                                        0.25f,
                                        0.25f,
                                        MaterialVariantLayout.packUvTransform(1, false, false),
                                        1)));
        assertEquals(1, overlayId);
        assertEquals(2, grassSideId);

        Map<ArenaPoolId, ByteBuffer> written = new EnumMap<>(ArenaPoolId.class);
        registry.uploadTo(
                new ArenaPoolBackend() {
                    @Override
                    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {}

                    @Override
                    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
                        ByteBuffer copy = ByteBuffer.allocate(src.remaining()).order(src.order());
                        copy.put(src.duplicate());
                        copy.flip();
                        written.put(pool, copy);
                    }

                    @Override
                    public void destroyAll() {}
                });

        MaterialEntryLayout.MaterialEntry sideEntry =
                MaterialEntryLayout.readFrom(
                        written.get(ArenaPoolId.MATERIAL_TABLE), 2 * MaterialEntryLayout.BYTE_SIZE);
        assertEquals(MaterialEntryLayout.TINT_GRASS_SIDE, sideEntry.tintType());
        assertEquals(overlayId, sideEntry.overlayMatId());
        assertEquals(2, sideEntry.variantCount());
        assertEquals(
                0,
                sideEntry.flags() & MaterialEntryLayout.FLAG_EMISSIVE,
                "Multi-variant non-emissive blocks (grass/dirt/stone/sand) must never set FLAG_EMISSIVE");
    }

    @Test
    void subchunkExtractorPreservesLazyBiomePaletteMutations() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        var source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        if (x == 0 && y == 0 && z == 0) {
                            return SubchunkExtractor.BlockClassification.solid(0.2f);
                        }
                        return SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        palette[1] = 0xFF79C05A;
                        return new SectionSnapshot.FaceMaterial(1, 1, true);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };

        var extracted = SubchunkExtractor.extract(source, palette);
        var mesh = GreedyMesher.mesh(extracted.snapshot());
        assertEquals(6, mesh.quads().size());
        assertEquals(
                0xFF79C05A,
                extracted.snapshot().biomePalette()[1],
                "Snapshot must retain biome colors interned lazily during GreedyMesher.mesh()");
    }
}
