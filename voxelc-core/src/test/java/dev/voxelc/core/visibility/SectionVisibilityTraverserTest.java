package dev.voxelc.core.visibility;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Unit tests for FR-4.2 {@link SectionVisibilityTraverser} zero-allocation synchronous CPU BFS with
 * cave culling, front-to-back Manhattan ordering, near-camera inclusion, LOD/far bypass, and sparse
 * world-coordinate addressing.
 */
class SectionVisibilityTraverserTest {

    /** Frustum planes that accept every section in all directions (for pure graph tests). */
    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4] = 0.0f;
            planes[i * 4 + 1] = 0.0f;
            planes[i * 4 + 2] = 0.0f;
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    private static float[] lookingNorthFrustumPlanes() {
        float[] planes = allPassFrustumPlanes();
        // Plane 0: -z >= 0 (accepts sections at or north of camera, rejects sections strictly south
        // of camera)
        planes[0] = 0.0f;
        planes[1] = 0.0f;
        planes[2] = -1.0f;
        planes[3] = 0.0f;
        return planes;
    }

    private static int uploadSection(VmaRegionArena arena, int sx, int sy, int sz, short visMask) {
        return uploadSection(arena, sx, sy, sz, visMask, 0);
    }

    private static int uploadSection(
            VmaRegionArena arena, int sx, int sy, int sz, short visMask, int lodLevel) {
        return arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new SectionKey(sx, sy, sz), 1L, _ -> true, _ -> 0)
                                .voxelQuads(ByteBuffer.allocate(0), 0)
                                .generalQuads(ByteBuffer.allocate(0), 0)
                                .visibilityMask(visMask)
                                .lodLevel(lodLevel)
                                .build())
                .sectionSlot();
    }

    @Test
    void cullsSealedUndergroundCaveBehindSolidBarrier() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            // Camera at (0, 2, 0). Build a 5x5 solid ceiling layer at sy=1 (NONE_VISIBLE)
            // sealing off a cave section at (0, -1, 0) from above.
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    uploadSection(arena, x, 1, z, SectionVisibilityBuilder.NONE_VISIBLE);
                    // Side walls at sy=0 and sy=-1 around perimeter to fully seal the cave
                    if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                        uploadSection(arena, x, 0, z, SectionVisibilityBuilder.NONE_VISIBLE);
                        uploadSection(arena, x, -1, z, SectionVisibilityBuilder.NONE_VISIBLE);
                    }
                }
            }
            // Also seal the bottom at sy=-2
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    uploadSection(arena, x, -2, z, SectionVisibilityBuilder.NONE_VISIBLE);
                }
            }
            int caveSlot = uploadSection(arena, 0, -1, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            int surfaceSlot = uploadSection(arena, 0, 2, -2, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[128];
            // Open-sky camera at Y = 40 delegates occlusion to GPU Hi-Z (retiring open-sky CPU cave
            // BFS).
            int openSkyCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 40.0, 8.0, allPassFrustumPlanes(), 16, 16),
                            outSlots);
            assertTrue(
                    indexOf(outSlots, openSkyCount, surfaceSlot) >= 0,
                    "Open surface section must be visible");

            // Under solid roof (camera at sy=0 under sy=1 ceiling), CPU portal BFS culls sealed
            // caves (caveSlot at -1? No, place sealed cave inside rock at (2, 0, 2) vs camera at
            // (0, 0, 1)):
            // Camera at (0, 0, 0) under sy=1 NONE_VISIBLE roof sees open tunnel (0, 0, 0) while
            // sealed (2, -1, 0) behind rock stays culled.
            int sealedByRock = uploadSection(arena, 3, -1, 3, SectionVisibilityBuilder.ALL_VISIBLE);
            int underRoofCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 16, 16),
                            outSlots);
            assertFalse(
                    indexOf(outSlots, underRoofCount, sealedByRock) >= 0,
                    "Completely rock-sealed pocket under solid roof must be culled");
        }
    }

    @Test
    void outputsFrontToBackManhattanOrderAndUnconditionallyIncludesNearCameraNeighbors() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Camera section is completely solid (NONE_VISIBLE), simulating spectator inside rock
            int camSlot = uploadSection(arena, 0, 0, 0, SectionVisibilityBuilder.NONE_VISIBLE);
            int nearSlot = uploadSection(arena, 0, 0, -1, SectionVisibilityBuilder.ALL_VISIBLE);
            int midSlot = uploadSection(arena, 0, 0, -3, SectionVisibilityBuilder.ALL_VISIBLE);
            int farSlot = uploadSection(arena, 0, 0, -6, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 16, 16),
                            outSlots);

            int idxCam = indexOf(outSlots, count, camSlot);
            int idxNear = indexOf(outSlots, count, nearSlot);
            int idxMid = indexOf(outSlots, count, midSlot);
            int idxFar = indexOf(outSlots, count, farSlot);

            assertTrue(idxCam >= 0, "Camera's own section must always be emitted");
            assertTrue(idxNear >= 0, "dist <= 1 neighbor must always be emitted unconditionally");
            assertTrue(idxMid >= 0 && idxFar >= 0, "In-frustum sections ahead must be emitted");
            assertTrue(
                    idxCam < idxNear && idxNear < idxMid && idxMid < idxFar,
                    "Output must be strictly front-to-back ordered");
        }
    }

    @Test
    void bypassesCaveBfsForFarLodSectionsBeyondBfsMaxDistanceAndHandlesLargeCoordinates() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int baseX = 2048;
            int baseZ = -3072;
            // Near section at dist 2 (within bfsMaxDistance=8)
            int nearSlot =
                    uploadSection(arena, baseX, 4, baseZ - 2, SectionVisibilityBuilder.ALL_VISIBLE);
            // Far LOD section at dist 40 (beyond bfsMaxDistance=8, within maxFrustumDistance=64)
            int farLodSlot =
                    uploadSection(
                            arena, baseX, 4, baseZ - 40, SectionVisibilityBuilder.ALL_VISIBLE);
            // Behind-camera far section at dist +40 (outside north-looking frustum)
            int behindFarSlot =
                    uploadSection(
                            arena, baseX, 4, baseZ + 40, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    baseX * 16.0 + 8.0,
                                    4 * 16.0 + 8.0,
                                    baseZ * 16.0 + 8.0,
                                    lookingNorthFrustumPlanes(),
                                    8,
                                    64),
                            outSlots);

            assertTrue(
                    indexOf(outSlots, count, nearSlot) >= 0,
                    "Near section at large coords must be emitted");
            assertTrue(
                    indexOf(outSlots, count, farLodSlot) >= 0,
                    "Far/LOD section beyond bfsMaxDistance must bypass cave BFS into frustum output");
            assertEquals(
                    -1,
                    indexOf(outSlots, count, behindFarSlot),
                    "Out-of-frustum far section must not be emitted");
            assertTrue(
                    indexOf(outSlots, count, nearSlot) < indexOf(outSlots, count, farLodSlot),
                    "Near BFS sections must precede far/LOD bypass sections");
        }
    }

    @Test
    void tracksResidentYBoundsAcrossUploadEvictAndReset() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 32)) {
            uploadSection(arena, 0, -2, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            uploadSection(arena, 1, -2, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            uploadSection(arena, 0, 5, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            uploadSection(arena, 0, 11, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            assertEquals(-2, arena.minResidentY());
            assertEquals(11, arena.maxResidentY());

            // Evicting one of two sections at minResidentY keeps minResidentY == -2 (O(1) histogram
            // hit).
            arena.evictSection(new SectionKey(0, -2, 0));
            assertEquals(-2, arena.minResidentY());
            // Evicting the remaining section at -2 advances minResidentY to 5.
            arena.evictSection(new SectionKey(1, -2, 0));
            assertEquals(5, arena.minResidentY());

            arena.evictSection(new SectionKey(0, 11, 0));
            assertEquals(5, arena.minResidentY());
            assertEquals(5, arena.maxResidentY());

            // Extreme legal L0 section Y endpoints (-128 and +127) stay exact across upload and
            // eviction.
            uploadSection(arena, 0, -128, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            uploadSection(arena, 0, 127, 0, SectionVisibilityBuilder.ALL_VISIBLE);
            assertEquals(-128, arena.minResidentY());
            assertEquals(127, arena.maxResidentY());
            arena.evictSection(new SectionKey(0, -128, 0));
            arena.evictSection(new SectionKey(0, 127, 0));
            assertEquals(5, arena.minResidentY());
            assertEquals(5, arena.maxResidentY());

            arena.reset();
            assertEquals(Integer.MAX_VALUE, arena.minResidentY());
            assertEquals(Integer.MIN_VALUE, arena.maxResidentY());
        }
    }

    @Test
    void missingSectionVisitorPhysicallyRemovedAndMaskFarLodRingsMasksLodOnePlusForF10Diff() {
        for (Class<?> nested : SectionVisibilityTraverser.class.getDeclaredClasses()) {
            assertFalse(
                    "MissingSectionVisitor".equals(nested.getSimpleName()),
                    "Reactive MissingSectionVisitor must be physically deleted in FR-4");
        }
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int nearLod0 = uploadSection(arena, 0, 0, -2, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int aerialGroundLod1 =
                    uploadSection(arena, 0, -4, -3, SectionVisibilityBuilder.ALL_VISIBLE, 1);
            int farRingLod3 =
                    uploadSection(arena, 0, 0, -24, SectionVisibilityBuilder.ALL_VISIBLE, 3);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];

            // Normal mode (maskFarLodRings = false): emits LOD 0 + high-altitude LOD 1 + far LOD 3.
            CameraView normalView =
                    CameraView.of(8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 12, 64, false, false);
            int normalCount = traverser.traverse(arena, normalView, outSlots);
            assertTrue(indexOf(outSlots, normalCount, nearLod0) >= 0);
            assertTrue(
                    indexOf(outSlots, normalCount, aerialGroundLod1) >= 0,
                    "Aerial/ground LOD >= 1 section within BFS radius must still be emitted");
            assertTrue(
                    indexOf(outSlots, normalCount, farRingLod3) >= 0,
                    "Far Clipmap LOD 3 ring must be emitted in normal mode");

            // F10 Diff View (maskFarLodRings = true): masks ALL LOD >= 1 Clipmap rings cleanly.
            CameraView f10DiffView =
                    CameraView.of(8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 12, 64, false, true);
            int diffCount = traverser.traverse(arena, f10DiffView, outSlots);
            assertTrue(
                    indexOf(outSlots, diffCount, nearLod0) >= 0,
                    "LOD 0 must remain visible in F10 Diff View");
            assertEquals(
                    -1,
                    indexOf(outSlots, diffCount, aerialGroundLod1),
                    "F10 Diff View must mask LOD 1 section");
            assertEquals(
                    -1,
                    indexOf(outSlots, diffCount, farRingLod3),
                    "F10 Diff View must mask far LOD 3 ring");
        }
    }

    @Test
    void octantMonotonicityDoesNotPoisonAllVisibleCanopySectionsOnDetour() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Canopy section at (0, 0, -2) is ALL_VISIBLE; lower canopy at (-1, -1, -3) and (1, 1,
            // -3)
            // must both remain reachable from the camera at (0, 0, 0) without path-history dirMask
            // poisoning.
            int midCanopy = uploadSection(arena, 0, 0, -2, SectionVisibilityBuilder.ALL_VISIBLE);
            int westLowerCanopy =
                    uploadSection(arena, -1, -1, -3, SectionVisibilityBuilder.ALL_VISIBLE);
            int eastUpperCanopy =
                    uploadSection(arena, 1, 1, -3, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 6, 6),
                            outSlots);

            assertTrue(indexOf(outSlots, count, midCanopy) >= 0);
            assertTrue(
                    indexOf(outSlots, count, westLowerCanopy) >= 0,
                    "West-lower canopy must not be culled by path-dependent dirMask poisoning");
            assertTrue(
                    indexOf(outSlots, count, eastUpperCanopy) >= 0,
                    "East-upper canopy must not be culled by path-dependent dirMask poisoning");
        }
    }

    @Test
    void bypassCaveCullingEmitsSealedUndergroundCavesWhileStillFrustumCullingBehindCamera() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Solid opaque rock shell around camera at (0, 0, 0), sealing an underground cave at
            // (0, 0, -4).
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        uploadSection(arena, dx, dy, dz, SectionVisibilityBuilder.NONE_VISIBLE);
                    }
                }
            }
            int sealedCave = uploadSection(arena, 0, 0, -4, SectionVisibilityBuilder.ALL_VISIBLE);
            int behindCamera = uploadSection(arena, 0, 0, 5, SectionVisibilityBuilder.ALL_VISIBLE);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];

            // Normal mode (bypassCaveCulling = false): sealed cave is culled.
            int normalCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 8, 8, false, false),
                            outSlots);
            assertEquals(
                    -1,
                    indexOf(outSlots, normalCount, sealedCave),
                    "Normal mode must keep culling sealed caves behind solid rock");

            // Camera-inside-solid bypass (bypassCaveCulling = true): sealed cave is emitted,
            // behind-camera culled.
            int bypassCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 8, 8, true, false),
                            outSlots);
            assertTrue(
                    indexOf(outSlots, bypassCount, sealedCave) >= 0,
                    "Camera-inside-solid bypass must emit full underground cave network in frustum");
            assertEquals(
                    -1,
                    indexOf(outSlots, bypassCount, behindCamera),
                    "Bypass mode must still frustum-cull sections behind the camera");
        }
    }

    @Test
    void zeroQuadOpaqueOccludersBlockCavesWithoutConsumingGpuSectionSlots() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Record a solid 0-quad rock shell around camera using recordEmptySection (0 GPU
            // slots!).
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        arena.recordEmptySection(
                                new SectionKey(dx, dy, dz), SectionVisibilityBuilder.NONE_VISIBLE);
                    }
                }
            }
            assertEquals(
                    0,
                    arena.residentCount(),
                    "0-quad opaque occluders must consume zero GPU sectionSlots");
            assertEquals(26, arena.opaqueEmptyCount());

            int sealedCave = uploadSection(arena, 0, 0, -4, SectionVisibilityBuilder.ALL_VISIBLE);
            assertEquals(
                    1,
                    arena.residentCount(),
                    "Only the renderable cave section should consume a GPU slot");

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, lookingNorthFrustumPlanes(), 8, 8),
                            outSlots);
            assertEquals(
                    -1,
                    indexOf(outSlots, count, sealedCave),
                    "CPU-only 0-quad opaque occluders must still cull sealed caves behind them");
        }
    }

    @Test
    void highAltitudeOpenSkyFastPathAndFastRotationKeepSealedSubterraneanCavesCulled() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    uploadSection(arena, x, 1, z, SectionVisibilityBuilder.NONE_VISIBLE);
                    uploadSection(arena, x, -2, z, SectionVisibilityBuilder.NONE_VISIBLE);
                    if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                        uploadSection(arena, x, 0, z, SectionVisibilityBuilder.NONE_VISIBLE);
                        uploadSection(arena, x, -1, z, SectionVisibilityBuilder.NONE_VISIBLE);
                    }
                }
            }
            int caveSlot = uploadSection(arena, 0, -1, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int surfaceSlot =
                    uploadSection(arena, 0, 2, -1, SectionVisibilityBuilder.ALL_VISIBLE, 0);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[128];

            // Camera hovering high in open sky at Y = 280 (camSecY = 17 >> resMaxY = 2), even while
            // rotating fast (180 deg/s)!
            CameraView highSkyFastTurn =
                    CameraView.of(
                            8.0, 280.0, 8.0, allPassFrustumPlanes(), 16, 64, false, false, 180.0f);
            int count = traverser.traverse(arena, highSkyFastTurn, outSlots);
            assertTrue(
                    indexOf(outSlots, count, surfaceSlot) >= 0,
                    "High-altitude open-sky fast path must emit visible terrain surface");
            // Under-roof camera OUTSIDE the sealed 5x5x4 rock box at (0, -1, 5) still culls sealed
            // interior caveSlot at (0, -1, 0)!
            uploadSection(arena, 0, 0, 5, SectionVisibilityBuilder.NONE_VISIBLE, 0);
            int underRoofCount =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    -16.0,
                                    88.0,
                                    allPassFrustumPlanes(),
                                    16,
                                    64,
                                    false,
                                    false,
                                    180.0f),
                            outSlots);
            assertEquals(
                    -1,
                    indexOf(outSlots, underRoofCount, caveSlot),
                    "Under-roof camera must keep sealed subterranean caves culled even during rapid rotation");
        }
    }

    @Test
    void
            localWindowBfsUses37x24x37WorkingSetNeverOverflowsAtY400AndKeepsUndergroundCaveOcclusionOnFastTurn() {
        // (c) Verify 37x24x37 L1/L2 local-window working set constants (32,856 cells).
        assertEquals(37, SectionVisibilityTraverser.WINDOW_DIM_XZ);
        assertEquals(24, SectionVisibilityTraverser.WINDOW_DIM_Y);
        assertEquals(37 * 24 * 37, SectionVisibilityTraverser.WINDOW_CELLS);
        SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
        assertTrue(
                traverser.localWindowWorkingSetBytes() <= 320 * 1024,
                "37x24x37 working set must stay within ~32 KB mask + 128 KB slot window + 128 KB queue");

        // (a) Open-sky Y = 240..400 never overflows queue or skips chebXz <= 18 near terrain.
        RecordingArenaPoolBackend backendA = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backendA, 1024, 512)) {
            int[] nearTerrain = new int[19];
            for (int r = 0; r <= 18; r++) {
                nearTerrain[r] =
                        uploadSection(arena, r, 4, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            }
            int[] outSlots = new int[512];
            for (double y : new double[] {240.0, 320.0, 400.0}) {
                int count =
                        traverser.traverse(
                                arena,
                                CameraView.of(8.0, y, 8.0, allPassFrustumPlanes(), 18, 64),
                                outSlots);
                for (int r = 0; r <= 18; r++) {
                    assertTrue(
                            indexOf(outSlots, count, nearTerrain[r]) >= 0,
                            "Open-sky Y=" + y + " must emit near terrain at chebXz=" + r);
                }
            }
        }

        // (b) Underground Y = -30 (camSecY = -2) under solid rock roof keeps cave occlusion active
        // during rapid 90-deg turn!
        RecordingArenaPoolBackend backendB = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backendB, 1024, 256)) {
            // Solid rock roof at sy = -1 above camera at (0, -2, 0), and solid wall at z = -2
            // blocking cave at (0, -2, -5).
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    uploadSection(arena, x, -1, z, SectionVisibilityBuilder.NONE_VISIBLE, 0);
                    uploadSection(arena, x, -3, z, SectionVisibilityBuilder.NONE_VISIBLE, 0);
                    if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                        uploadSection(arena, x, -2, z, SectionVisibilityBuilder.NONE_VISIBLE, 0);
                    }
                }
            }
            int sealedUndergroundCave =
                    uploadSection(arena, 0, -2, -5, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int[] outSlots = new int[256];
            CameraView fastTurnUnderground =
                    CameraView.of(
                            8.0, -30.0, 8.0, allPassFrustumPlanes(), 18, 64, false, false, 360.0f);
            int count = traverser.traverse(arena, fastTurnUnderground, outSlots);
            assertEquals(
                    -1,
                    indexOf(outSlots, count, sealedUndergroundCave),
                    "Underground Y=-30 cave occlusion must stay active during rapid 90-deg turn");
        }
    }

    @Test
    void incrementalDeltaPatchMatchesFullRebuildAcrossMutationsAndCameraShifts() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 256)) {
            int s1 = uploadSection(arena, 2, 0, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int s2 = uploadSection(arena, 4, 0, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            SectionVisibilityTraverser incremental = new SectionVisibilityTraverser();
            int[] incOut = new int[128];
            int[] refOut = new int[128];

            // Warm cache at (0,0,0), then upload, evict, and shift camera by +1 cell
            // simultaneously.
            int c0 =
                    incremental.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 18, 64),
                            incOut);
            assertTrue(indexOf(incOut, c0, s1) >= 0 && indexOf(incOut, c0, s2) >= 0);

            int s3 = uploadSection(arena, 5, 0, 1, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            arena.evictSection(new SectionKey(2, 0, 0));
            CameraView shifted = CameraView.of(24.0, 8.0, 8.0, allPassFrustumPlanes(), 18, 64);
            int incCount = incremental.traverse(arena, shifted, incOut);
            int refCount = new SectionVisibilityTraverser().traverse(arena, shifted, refOut);

            Set<Integer> incSet = new HashSet<>();
            for (int i = 0; i < incCount; i++) incSet.add(incOut[i]);
            Set<Integer> refSet = new HashSet<>();
            for (int i = 0; i < refCount; i++) refSet.add(refOut[i]);
            assertEquals(
                    refSet,
                    incSet,
                    "Incremental delta patch + camera shift must match fresh rebuild");
            assertTrue(incSet.contains(s2) && incSet.contains(s3) && !incSet.contains(s1));
        }
    }

    @Test
    void splitPocketSectionReachedFromSecondFaceReEnqueuesAndEmitsBehindBranch() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Split-pocket visibility mask at (0, 0, -2):
            // pocket A connects SOUTH(4) <-> WEST(1) only; pocket B connects UP(2) <-> NORTH(5)
            // only.
            // Surround (0, 0, -3) on side/top/bottom so the ONLY monotone path into (0, 0, -3) goes
            // through (0, 0, -2) entered from UP(2) via (0, 1, -2), AFTER (0, 0, -2) was first
            // popped via SOUTH(4)!
            short splitMask = (short) ((1 << pairIndex(4, 1)) | (1 << pairIndex(2, 5)));
            uploadSection(arena, 0, 0, -2, splitMask, 0);
            uploadSection(arena, 1, 0, -3, SectionVisibilityBuilder.NONE_VISIBLE, 0);
            uploadSection(arena, -1, 0, -3, SectionVisibilityBuilder.NONE_VISIBLE, 0);
            uploadSection(arena, 0, 1, -3, SectionVisibilityBuilder.NONE_VISIBLE, 0);
            uploadSection(arena, 0, -1, -3, SectionVisibilityBuilder.NONE_VISIBLE, 0);
            int targetBehind =
                    uploadSection(arena, 0, 0, -3, SectionVisibilityBuilder.ALL_VISIBLE, 0);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[64];
            // Camera at (0, 1, 0) [camSecY=1, camSecZ=0]:
            // BFS reaches (0,0,-2) via (0,0,-1)->SOUTH(4) at distance 3 (popped first without
            // seeing NORTH),
            // AND via (0,1,-2)->UP(2) -> must re-enqueue (0,0,-2) and emit (0,0,-3) via NORTH(5)!
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 24.0, 8.0, allPassFrustumPlanes(), 8, 8),
                            out);
            assertTrue(
                    indexOf(out, count, targetBehind) >= 0,
                    "Split-pocket section reached via a new face after popping must re-enqueue and emit (0,0,-3)");
        }
    }

    @Test
    void highAltitudeFastRotationNeverCullsOuterRdLod0GroundBeyondBfsCap() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int outerGround =
                    uploadSection(arena, 10, 3, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int highMountainPeak =
                    uploadSection(arena, 1, 12, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[64];
            // Camera at Y=175 (camSecY=10, below highMountainPeak so !cameraAboveTerrain),
            // bfsCap=8,
            // turning rapidly at 120 deg/s: outerGround at cheb=10 (> bfsCap=8), sy=3 (<
            // camSecY-2=8) MUST stay visible!
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    175.0,
                                    8.0,
                                    allPassFrustumPlanes(),
                                    8,
                                    16,
                                    false,
                                    false,
                                    120.0f),
                            out);
            assertTrue(indexOf(out, count, highMountainPeak) >= 0);
            assertTrue(
                    indexOf(out, count, outerGround) >= 0,
                    "Fast rotation (>45 deg/s) at high altitude must NEVER cull LOD 0 ground beyond bfsCap");
        }
    }

    @Test
    void superNodeStraddlingHorizonEdgeStaysVisibleAndNeverCorruptsSlotWindow() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            int lod0Center = uploadSection(arena, 0, 0, 0, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int lod0Neighbor =
                    uploadSection(arena, 0, 0, -1, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            // Upload a LOD 4 super-node (nodeShift=4, extent=16 chunks) sharing origin (0,0,0) and
            // a straddling LOD 4 super-node at origin (-40, 0, 0) spanning [-40 .. -25] with
            // maxFrustumDist=30.
            int overlappingSuperSlot =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(0, 0, 0), 1L, _ -> true, _ -> 0)
                                            .nodeShift(4)
                                            .lodLevel(4)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.NONE_VISIBLE)
                                            .build())
                            .sectionSlot();
            int straddlingSuperSlot =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(-40, 0, 0),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 25)
                                            .nodeShift(4)
                                            .lodLevel(4)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .build())
                            .sectionSlot();

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[128];
            int count =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 8, 30),
                            out);

            assertTrue(
                    indexOf(out, count, lod0Center) >= 0,
                    "LOD 0 at (0,0,0) must not be clobbered in slotWindow by nodeShift=4 super-node");
            assertTrue(indexOf(out, count, lod0Neighbor) >= 0);
            assertTrue(indexOf(out, count, overlappingSuperSlot) >= 0);
            assertTrue(
                    indexOf(out, count, straddlingSuperSlot) >= 0,
                    "LOD 4 super-node spanning [-40..-25] has nearest chunk at dist 25 <= 30 and must stay visible");
        }
    }

    @Test
    void bulkEmitsFullyInsideLodSuperNodesAndPreservesLod1SkirtParityAgainstFrustumCuller() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 2048, 256)) {
            // Bottom frustum plane: y >= -2.0 (sections entirely below y = -2.0 are culled;
            // a LOD 1 section at sy = 0 has top y=16, bottom y=0 -> skirt reaches y=-4.0,
            // while a LOD 1 section at sy = -1 has top y=0, bottom y=-16 -> crosses y=-2.0;
            // test upper plane y <= 14.0 vs downward skirt on plane y <= -1.0:
            // Plane: -y - 1.0 >= 0 (accepts y <= -1.0, i.e., rejects a normal 16m cube at sy=0
            // [0..16],
            // EXCEPT a LOD 1 section at sy=0 whose 4m downward skirt extends to y = -4.0 <= -1.0!).
            float[] planes = allPassFrustumPlanes();
            // Plane 0: -z >= 0 (north only)
            planes[0] = 0.0f;
            planes[1] = 0.0f;
            planes[2] = -1.0f;
            planes[3] = 0.0f;
            // Plane 1: -y - (1 + BFS_FRUSTUM_INFLATION_METERS) >= 0 -> after 16m safety inflation,
            // effective plane is -y - 1.0 >= 0 (y <= -1.0 relative to camY = 0.0).
            planes[4] = 0.0f;
            planes[5] = -1.0f;
            planes[6] = 0.0f;
            planes[7] = -(1.0f + SectionVisibilityTraverser.BFS_FRUSTUM_INFLATION_METERS);

            // 1. Straddling region (0, 0, -4) [x=0..15, y=0..15, z=-64..-49]:
            //    LOD 0 at (0, 0, -4): [0..16] in Y -> strictly above y=-1 -> MUST BE CULLED!
            //    LOD 1 at (1, 0, -4): [0..16] with 4m skirt -> [-4..16] crosses y=-1 -> MUST BE
            // EMITTED!
            //    LOD 1 at (2, 1, -4): [16..32] with 4m skirt -> [12..32] > -1 -> MUST BE CULLED!
            int lod0AbovePlane =
                    uploadSection(arena, 0, 0, -4, SectionVisibilityBuilder.ALL_VISIBLE, 0);
            int lod1SkirtVisible =
                    uploadSection(arena, 1, 0, -4, SectionVisibilityBuilder.ALL_VISIBLE, 1);
            int lod1SkirtCulled =
                    uploadSection(arena, 2, 1, -4, SectionVisibilityBuilder.ALL_VISIBLE, 1);

            // 2. Fully-inside LOD 2..4 super-node region well inside both planes (y = -8..-5 ->
            // [-128..-64], z = -48..-32):
            int lod2Inside =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(0, -8, -32),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 32)
                                            .nodeShift(2)
                                            .lodLevel(2)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .build())
                            .sectionSlot();
            int lod4Inside =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(0, -16, -64),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 48)
                                            .nodeShift(4)
                                            .lodLevel(4)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .build())
                            .sectionSlot();
            // Behind-camera LOD 4 super-node at z = +32..+47 -> MUST BE CULLED!
            int lod4Behind =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(0, -16, 32),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 32)
                                            .nodeShift(4)
                                            .lodLevel(4)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .build())
                            .sectionSlot();

            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[256];
            // Camera at (8.0, 0.0, 8.0) -> camRelY = y - 0.0.
            int count = traverser.traverse(arena, CameraView.of(8.0, 0.0, 8.0, planes, 8, 96), out);

            assertEquals(
                    -1,
                    indexOf(out, count, lod0AbovePlane),
                    "LOD 0 section [0..16] strictly above plane y<=-1 must be culled");
            assertTrue(
                    indexOf(out, count, lod1SkirtVisible) >= 0,
                    "LOD 1 section [0..16] with 4m downward skirt [-4..16] intersecting y<=-1 must stay visible");
            assertEquals(
                    -1,
                    indexOf(out, count, lod1SkirtCulled),
                    "LOD 1 section [16..32] even with 4m skirt [12..32] above y<=-1 must be culled");
            assertTrue(
                    indexOf(out, count, lod2Inside) >= 0,
                    "Fully-inside LOD 2 super-node must be emitted via bulk fast-path");
            assertTrue(
                    indexOf(out, count, lod4Inside) >= 0,
                    "Fully-inside LOD 4 super-node must be emitted via bulk fast-path");
            assertEquals(
                    -1,
                    indexOf(out, count, lod4Behind),
                    "Behind-camera LOD 4 super-node must remain culled");
        }
    }

    @Test
    void straddlingMixedShiftBucketAndEvictedSuperNodeResetMaxShiftCleanly() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4096, 512)) {
            float[] planes = allPassFrustumPlanes();
            // Plane 0: -z >= 0 (north); Plane 1: x - 32 >= 0 after 16m inflation -> culls dx=0..1
            // ([0..32)), keeps dx>=2.
            planes[0] = 0.0f;
            planes[1] = 0.0f;
            planes[2] = -1.0f;
            planes[3] = 0.0f;
            planes[4] = 1.0f;
            planes[5] = 0.0f;
            planes[6] = 0.0f;
            planes[7] = -(32.0f + SectionVisibilityTraverser.BFS_FRUSTUM_INFLATION_METERS);

            // Populate > 64 shift-0 slots in region (0, -3) [x=0..7, z=-24..-17] plus one LOD 2
            // super-node.
            int eastVisibleLod0 = -1;
            int westCulledLod0 = -1;
            for (int sy = 0; sy < 3; sy++) {
                for (int dz = 0; dz < 4; dz++) {
                    for (int dx = 0; dx < 8; dx++) {
                        int sl =
                                uploadSection(
                                        arena,
                                        dx,
                                        sy,
                                        -24 + dz,
                                        SectionVisibilityBuilder.ALL_VISIBLE,
                                        0);
                        if (dx == 6 && sy == 0 && dz == 0) eastVisibleLod0 = sl;
                        if (dx == 0 && sy == 0 && dz == 0) westCulledLod0 = sl;
                    }
                }
            }
            int lod2East =
                    arena.uploadSection(
                                    SectionUploadPayload.builder(
                                                    new SectionKey(4, 0, -24),
                                                    1L,
                                                    _ -> true,
                                                    _ -> 20)
                                            .nodeShift(2)
                                            .lodLevel(2)
                                            .residencyTier(
                                                    dev.voxelc.schema.layout.ResidencyTier.SUPER)
                                            .voxelQuads(ByteBuffer.allocate(0), 0)
                                            .generalQuads(ByteBuffer.allocate(0), 0)
                                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                                            .build())
                            .sectionSlot();

            // Straddling mixed-shift bucket must emit east slots and cull west (x < 16m relative to
            // camX=0).
            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] out = new int[512];
            int c1 = traverser.traverse(arena, CameraView.of(0.0, 8.0, 0.0, planes, 8, 64), out);
            assertTrue(indexOf(out, c1, eastVisibleLod0) >= 0);
            assertTrue(indexOf(out, c1, lod2East) >= 0);
            assertEquals(-1, indexOf(out, c1, westCulledLod0));
            assertEquals(2, arena.regionBucketsArray()[0].maxNodeShift);

            // Evicting the sole shift>0 super-node from a >64-slot bucket must reset maxNodeShift
            // back to 0 in O(1)!
            long lod2Key =
                    dev.voxelc.schema.layout.PackedNodeKey.withTier(
                            dev.voxelc.schema.layout.PackedNodeKey.fromSection(2, 4, 0, -24),
                            dev.voxelc.schema.layout.ResidencyTier.SUPER);
            assertTrue(arena.evictNode(lod2Key));
            assertEquals(
                    0,
                    arena.regionBucketsArray()[0].maxNodeShift,
                    "Evicting last shift>0 node from >64-slot bucket must reset maxNodeShift to 0");
            int c2 = traverser.traverse(arena, CameraView.of(0.0, 8.0, 0.0, planes, 8, 64), out);
            assertTrue(indexOf(out, c2, eastVisibleLod0) >= 0);
            assertEquals(-1, indexOf(out, c2, westCulledLod0));
        }
    }

    private static int pairIndex(int f1, int f2) {
        int lo = Math.min(f1, f2);
        int hi = Math.max(f1, f2);
        return (lo * (11 - lo)) / 2 + (hi - lo - 1);
    }

    private static int indexOf(int[] arr, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }
}
