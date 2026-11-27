package dev.voxelc.adapter.render;

import dev.voxelc.adapter.mixin.LevelRendererMixin;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless TDD tests for Phase 2: post-FrameGraphBuilder.execute {@link LevelRendererMixin}
 * hook placement and baseline {@link MaterialTable} SSBO packing/upload.
 */
final class Phase2MaterialAndHookTest {

    @Test
    void levelRendererMixinSeparatesCameraCaptureAtHeadFromRenderAfterFrameGraphExecute() {
        Inject headInject = null;
        Inject afterExecuteInject = null;
        for (Method m : LevelRendererMixin.class.getDeclaredMethods()) {
            Inject inject = m.getAnnotation(Inject.class);
            if (inject == null || !java.util.Arrays.asList(inject.method()).contains("render")) {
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
        assertNotNull(afterExecuteInject,
                "LevelRendererMixin must dispatch VoxelC frame AFTER FrameGraphBuilder.execute");
    }

    @Test
    void baselineMaterialTablePopulatesAll256EntriesAndUploadsToMaterialPools() throws Exception {
        Method uploadMethod = VoxelCGpuBridge.class.getDeclaredMethod(
                "uploadBaselineMaterialTable", ArenaPoolBackend.class);
        uploadMethod.setAccessible(true);

        Map<ArenaPoolId, ByteBuffer> written = new EnumMap<>(ArenaPoolId.class);
        ArenaPoolBackend recordingBackend = new ArenaPoolBackend() {
            @Override
            public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
            }

            @Override
            public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
                ByteBuffer copy = ByteBuffer.allocate(src.remaining()).order(src.order());
                copy.put(src.duplicate());
                copy.flip();
                written.put(pool, copy);
            }

            @Override
            public void destroyAll() {
            }
        };

        uploadMethod.invoke(null, recordingBackend);

        ByteBuffer tableBuf = written.get(ArenaPoolId.MATERIAL_TABLE);
        ByteBuffer varBuf = written.get(ArenaPoolId.MATERIAL_VARIANTS);
        assertNotNull(tableBuf, "MATERIAL_TABLE pool must be written");
        assertNotNull(varBuf, "MATERIAL_VARIANTS pool must be written");
        assertEquals(256 * MaterialEntryLayout.BYTE_SIZE, tableBuf.remaining());
        assertEquals(256 * MaterialVariantLayout.BYTE_SIZE, varBuf.remaining());

        MaterialEntryLayout.MaterialEntry entry1 =
                MaterialEntryLayout.readFrom(tableBuf, MaterialEntryLayout.BYTE_SIZE);
        assertEquals(1, entry1.variantCount());
        assertTrue(entry1.variantOffset() >= 1);
    }

    @Test
    void vmaRegionArenaSupportsSectionSortOrderUpload() {
        ArenaPoolBackend noop = new ArenaPoolBackend() {
            @Override
            public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
            }

            @Override
            public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
            }

            @Override
            public void destroyAll() {
            }
        };
        try (VmaRegionArena arena = new VmaRegionArena(noop, 1024, 16)) {
            arena.uploadSection(
                    new VmaRegionArena.SectionKey(1, 4, -2),
                    ByteBuffer.allocate(8), 1,
                    ByteBuffer.allocate(0), 0,
                    null, null, null, false, 1L, _ -> true, _ -> 0);

            assertTrue(arena.isActive(0));
            assertEquals(1, arena.sectionX(0));
            assertEquals(4, arena.sectionY(0));
            assertEquals(-2, arena.sectionZ(0));

            List<Integer> uploadedSlots = new ArrayList<>();
            SectionSortOrder sort = new SectionSortOrder();
            boolean ran = sort.updateAndUpload(
                    0x1234L, 0.0, 64.0, 0.0,
                    arena.activeSectionSlotBound(), arena, true,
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
        String src = Files.readString(Path.of(
                "src/client/java/dev/voxelc/adapter/backend/RenderpearlResolveBridge.java"));
        assertTrue(src.contains("pass.draw(3, 1, 0, 0);"),
                "RenderPass.draw forwards (vertexCount, instanceCount, firstVertex, firstInstance) to vkCmdDraw; must be (3, 1, 0, 0)");
    }
}
