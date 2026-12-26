package dev.voxelc.core.visibility;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.AllocationAssertions;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Integration audit verifying that {@link SectionVisibilityTraverser#traverse} with {@link
 * RenderDebugFilter#ALL} allocates 0 heap bytes in steady state.
 */
@Tag("integration")
final class RenderDebugFilterZeroAllocIntegrationTest {

    @Test
    void traverseWithRenderDebugFilterAllAllocatesZeroHeapBytes() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            for (int z = -20; z <= -2; z += 2) {
                arena.uploadSection(
                        SectionUploadPayload.builder(new SectionKey(0, 0, z), 1L, _ -> true, _ -> 0)
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                .lodLevel(Math.abs(z) >= 16 ? 1 : 0)
                                .fine1mCells(Math.abs(z) == 16)
                                .build());
            }
            float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
            for (int i = 0; i < 6; i++) {
                planes[i * 4 + 3] = 1_000_000.0f;
            }
            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            CameraView view =
                    CameraView.of(
                            8.0, 8.0, 8.0, planes, 12, 128, false, RenderDebugFilter.ALL, 0.0f);
            int[] outSlots = new int[128];
            int[] sink = new int[1];

            AllocationAssertions.assertZeroAllocations(
                    2_000,
                    1_000,
                    () -> sink[0] = traverser.traverse(arena, view, outSlots),
                    "SectionVisibilityTraverser.traverse(RenderDebugFilter.ALL)");
            assertTrue(sink[0] > 0);
        }
    }
}
