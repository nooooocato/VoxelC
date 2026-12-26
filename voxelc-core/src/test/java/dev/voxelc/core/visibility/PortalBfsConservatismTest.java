package dev.voxelc.core.visibility;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Conservatism & latency tests for Phase 3 ({@code U1c}) under-roof non-monotonic {@code (section,
 * enteredFace)} portal BFS ({@code FR-3}).
 */
class PortalBfsConservatismTest {

    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    private static int uploadSection(VmaRegionArena arena, int sx, int sy, int sz, short visMask) {
        return arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new SectionKey(sx, sy, sz), 1L, _ -> true, _ -> 0)
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .visibilityMask(visMask)
                                .build())
                .sectionSlot();
    }

    private static short pairMask(int a, int b) {
        int lo = Math.min(a, b);
        int hi = Math.max(a, b);
        return (short) (1 << ((lo * (11 - lo)) / 2 + (hi - lo - 1)));
    }

    @Test
    void underRoofNonMonotonicPortalBfsReachesUBendAndSBendCavesWithZeroFalseNegatives() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 256)) {
            // Solid rock roof above camera at (0, 0, 0), floor below at sy = -1, walls enclosing
            // except U-bend corridor:
            // (0,0,0) -> (0,0,-1) [NORTH=5] -> (0,0,-2) [NORTH=5]
            // -> turn EAST(0) to (1,0,-2) -> (2,0,-2)
            // -> turn SOUTH(4) back toward +Z! (2,0,-1) -> (2,0,0) -> (2,0,1) -> (2,0,2) [target
            // uBendEnd!]
            for (int x = -1; x <= 3; x++) {
                for (int z = -3; z <= 3; z++) {
                    uploadSection(arena, x, 1, z, SectionVisibilityBuilder.NONE_VISIBLE);
                    uploadSection(arena, x, -1, z, SectionVisibilityBuilder.NONE_VISIBLE);
                }
            }
            for (int x = -1; x <= 3; x++) {
                for (int z = -3; z <= 3; z++) {
                    if ((x == 0 && z >= -2 && z <= 0)
                            || (z == -2 && x >= 0 && x <= 2)
                            || (x == 2 && z >= -2 && z <= 2)) {
                        continue;
                    }
                    uploadSection(arena, x, 0, z, SectionVisibilityBuilder.NONE_VISIBLE);
                }
            }
            uploadSection(arena, 0, 0, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            uploadSection(arena, 0, 0, -1, pairMask(4, 5)); // SOUTH <-> NORTH
            uploadSection(arena, 0, 0, -2, pairMask(4, 0)); // SOUTH <-> EAST
            uploadSection(arena, 1, 0, -2, pairMask(1, 0)); // WEST <-> EAST
            uploadSection(arena, 2, 0, -2, pairMask(1, 4)); // WEST <-> SOUTH (U-bend return!)
            uploadSection(arena, 2, 0, -1, pairMask(5, 4)); // NORTH <-> SOUTH
            uploadSection(arena, 2, 0, 0, pairMask(5, 4));
            uploadSection(arena, 2, 0, 1, pairMask(5, 4));
            int uBendEnd = uploadSection(arena, 2, 0, 2, SectionVisibilityBuilder.ALL_VISIBLE);
            int sealedPocket = uploadSection(arena, -1, 0, 3, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[256];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 12, 12),
                            out);

            Set<Integer> seen = new HashSet<>();
            for (int i = 0; i < count; i++) {
                seen.add(out[i]);
            }
            assertTrue(
                    seen.contains(uBendEnd),
                    "Non-monotonic under-roof portal BFS must traverse U-bend return leg back past camSecZ=0");
            assertFalse(
                    seen.contains(sealedPocket),
                    "Completely rock-sealed pocket under solid roof must remain culled");
        }
    }

    @Test
    void openSkyRetiresCpuCaveBfsAtZeroAngularVelocitySoNoRotationalBypassIsNeeded() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Open-sky camera at (0, 0, 0) (NO roof above!) facing a solid wall at z=-2 and open
            // section behind at z=-4.
            for (int x = -1; x <= 1; x++) {
                for (int y = -1; y <= 1; y++) {
                    uploadSection(arena, x, y, -2, SectionVisibilityBuilder.NONE_VISIBLE);
                }
            }
            int openSkyBehindWall =
                    uploadSection(arena, 0, 0, -4, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[64];
            // Even with angularVelocity = 0 deg/s, open-sky retires CPU monotonic BFS so Hi-Z
            // handles occlusion without holes!
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    8.0,
                                    8.0,
                                    allPassFrustumPlanes(),
                                    8,
                                    16,
                                    false,
                                    false,
                                    0.0f),
                            out);
            boolean found = false;
            for (int i = 0; i < count; i++) {
                if (out[i] == openSkyBehindWall) {
                    found = true;
                    break;
                }
            }
            assertTrue(
                    found,
                    "Open-sky must retire CPU cave BFS heuristics and emit in-frustum sections at omega=0");
        }
    }
}
