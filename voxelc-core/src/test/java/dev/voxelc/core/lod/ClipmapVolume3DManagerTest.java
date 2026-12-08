package dev.voxelc.core.lod;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies FR-3/FR-5 {@link ClipmapVolume3DManager}: 24 MiB 6-cascade {@code R8G8B8A8_UNORM}
 * sizing, Far-Lands {@code ±30,000,000} integer toroidal wrap precision ({@code < 1e-5}),
 * terrain-anchored {@code volCenterY[k]} clamping at {@code Y=400..1000}, 1-texel cleared guard
 * band within {@code <= 48 KB/frame}, and 1-cascade/frame amortized sun-angle relight.
 */
final class ClipmapVolume3DManagerTest {

    private record SliceUpload(int cascade, int x, int y, int z, int w, int h, int d, boolean clearOnly, int bytes) { }

    @Test
    void farLandsWrapPrecisionAtPlusMinus30MillionHasJitterUnder1eMinus5() {
        int[] farCoords = {30_000_000, -30_000_000, 29_999_984, -29_999_999, 16_777_216, -16_777_216};
        for (int k = 0; k < ClipmapVolume3DManager.CASCADE_COUNT; k++) {
            int scale = 1 << k;
            for (int baseBlock : farCoords) {
                int originVoxel = Math.floorDiv(baseBlock, scale);
                for (int deltaVoxel = -3; deltaVoxel <= 3; deltaVoxel++) {
                    int worldVoxel = originVoxel + deltaVoxel;
                    int texel = ClipmapVolume3DManager.toroidalWrapXz(worldVoxel);
                    assertTrue(texel >= 0 && texel < ClipmapVolume3DManager.DIM_XZ);

                    float uvA = ClipmapVolume3DManager.computeToroidalUvXz(originVoxel, deltaVoxel, 0.25f);
                    float uvExpected = ((Math.floorMod(worldVoxel, ClipmapVolume3DManager.DIM_XZ)) + 0.25f)
                            / (float) ClipmapVolume3DManager.DIM_XZ;
                    float jitter = Math.abs(uvA - uvExpected);
                    assertTrue(jitter < 1.0e-5f,
                            "Far-Lands UV jitter at block=" + baseBlock + " k=" + k + " was " + jitter);
                }
            }
        }
    }

    @Test
    void clampsVolCenterYToTerrainBoundsDuringY400AndY1000HighAltitudeFlight() {
        List<SliceUpload> uploads = new ArrayList<>();
        ClipmapVolume3DManager mgr = new ClipmapVolume3DManager((c, x, y, z, w, h, d, clearOnly, data) ->
                uploads.add(new SliceUpload(c, x, y, z, w, h, d, clearOnly, data != null ? data.remaining() : w * h * d * 4)));

        assertEquals(24L * 1024L * 1024L, ClipmapVolume3DManager.TOTAL_VRAM_BYTES);

        // Overworld terrain [-64, 320]; camera flying high at Y = 420 and Y = 1000
        mgr.updateCamera(0, 420, 0, -64, 320);
        for (int k = 0; k < ClipmapVolume3DManager.CASCADE_COUNT; k++) {
            int spanY = ClipmapVolume3DManager.DIM_Y << k;
            int centerY = mgr.volumeCenterYBlocks(k);
            int half = spanY / 2;
            if (320 - (-64) <= spanY) {
                assertEquals(128, centerY, "Cascade " + k + " covering full world must center on terrain midpoint");
            } else {
                assertTrue(centerY <= 320 - half,
                        "Cascade " + k + " volCenterY=" + centerY + " must not float into empty sky above Y=320");
                assertTrue(centerY >= -64 + half,
                        "Cascade " + k + " volCenterY=" + centerY + " must stay above bedrock floor");
            }
        }

        mgr.updateCamera(0, 1000, 0, -64, 320);
        assertEquals(288, mgr.volumeCenterYBlocks(0), "Cascade 0 (64m span) must stay clamped at 320 - 32 = 288");
        assertEquals(256, mgr.volumeCenterYBlocks(1), "Cascade 1 (128m span) must stay clamped at 320 - 64 = 256");
    }

    @Test
    void enforcesClearedGuardBandAnd48KbPerFrameDirtyUploadBudget() {
        List<SliceUpload> uploads = new ArrayList<>();
        ClipmapVolume3DManager mgr = new ClipmapVolume3DManager((c, x, y, z, w, h, d, clearOnly, data) ->
                uploads.add(new SliceUpload(c, x, y, z, w, h, d, clearOnly, data != null ? data.remaining() : w * h * d * 4)));

        mgr.updateCamera(0, 64, 0, -64, 320);
        uploads.clear();

        // Shift camera east by 16 blocks (1 section) -> exposes 16 texels on cascade 0 + 1-texel guard band
        mgr.updateCamera(16, 64, 0, -64, 320);
        assertTrue(mgr.pendingDirtySliceCount() > 0, "Shifting camera must enqueue dirty toroidal slices + guard band");

        int flushedBytes = mgr.flushDirtySlicesWithinBudget(ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
        assertTrue(flushedBytes > 0 && flushedBytes <= ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME,
                "Dirty slice flush must stay <= 48 KB/frame, got " + flushedBytes);
        assertTrue(uploads.stream().anyMatch(SliceUpload::clearOnly),
                "At least one cleared guard-band slice must be emitted to prevent toroidal wrap bleed");
    }

    @Test
    void amortizesSunAngleRelightOneCascadePerFrameWhenDeltaExceedsTwoDegrees() {
        ClipmapVolume3DManager mgr = new ClipmapVolume3DManager((_, _, _, _, _, _, _, _, _) -> { });
        mgr.updateCamera(0, 64, 0, -64, 320);

        // Initial seed angle
        assertFalse(mgr.notifySunAngleRadians(0.50f));
        // Small delta (1 deg < 2 deg threshold) -> no relight triggered
        assertFalse(mgr.notifySunAngleRadians(0.50f + (float) Math.toRadians(1.0)));
        assertEquals(0, mgr.pendingSunRelightCascadeCount());

        // Delta > 2 deg -> queues all 6 cascades, stepped 1 cascade per frame
        assertTrue(mgr.notifySunAngleRadians(0.50f + (float) Math.toRadians(3.0)));
        assertEquals(ClipmapVolume3DManager.CASCADE_COUNT, mgr.pendingSunRelightCascadeCount());

        for (int expectedCascade = 0; expectedCascade < ClipmapVolume3DManager.CASCADE_COUNT; expectedCascade++) {
            int relit = mgr.stepAmortizedSunRelight(0.95f, 0.8f, 0.9f, 1.0f);
            assertEquals(expectedCascade, relit);
        }
        assertEquals(0, mgr.pendingSunRelightCascadeCount());
        assertEquals(-1, mgr.stepAmortizedSunRelight(0.95f, 0.8f, 0.9f, 1.0f));
    }

    @Test
    void wrapSeamCrossingAndVerticalMovementStayStrictlyInBoundsWithFullTransverseCoverage() {
        List<SliceUpload> uploads = new ArrayList<>();
        ClipmapVolume3DManager mgr = new ClipmapVolume3DManager((c, x, y, z, w, h, d, clearOnly, data) ->
                uploads.add(new SliceUpload(c, x, y, z, w, h, d, clearOnly, data != null ? data.remaining() : w * h * d * 4)));

        // Start right before the toroidal wrap seam (127 -> 0 -> 1 -> 2)
        mgr.updateCamera(62, 64, 62, -64, 320);
        // Drain initial guard slices
        while (mgr.pendingDirtySliceCount() > 0) {
            int bytes = mgr.flushDirtySlicesWithinBudget(ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
            assertTrue(bytes > 0 && bytes <= ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
        }
        uploads.clear();

        // Cross wrap seam in X and Z simultaneously by 4 blocks
        mgr.updateCamera(66, 64, 66, -64, 320);
        while (mgr.pendingDirtySliceCount() > 0) {
            int bytes = mgr.flushDirtySlicesWithinBudget(ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
            assertTrue(bytes > 0 && bytes <= ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
        }
        assertFalse(uploads.isEmpty());
        for (SliceUpload u : uploads) {
            assertTrue(u.x() >= 0 && u.w() > 0 && u.x() + u.w() <= ClipmapVolume3DManager.DIM_XZ,
                    "X slice OOB across wrap seam: " + u);
            assertTrue(u.y() >= 0 && u.h() > 0 && u.y() + u.h() <= ClipmapVolume3DManager.DIM_Y,
                    "Y slice OOB: " + u);
            assertTrue(u.z() >= 0 && u.d() > 0 && u.z() + u.d() <= ClipmapVolume3DManager.DIM_XZ,
                    "Z slice OOB across wrap seam: " + u);
        }
        // Verify full DIM_XZ transverse coverage on both X and Z guard/delta slices
        assertTrue(uploads.stream().anyMatch(u -> u.d() == ClipmapVolume3DManager.DIM_XZ),
                "X slices must span full DIM_XZ (128) in Z");
        assertTrue(uploads.stream().anyMatch(u -> u.w() == ClipmapVolume3DManager.DIM_XZ),
                "Z slices must span full DIM_XZ (128) in X");

        // Verify pure vertical-only camera travel (dy != 0, dx == dz == 0) enqueues bounded Y-slab slices
        uploads.clear();
        mgr.updateCamera(66, 72, 66, -64, 320);
        assertTrue(mgr.pendingDirtySliceCount() > 0, "Vertical-only camera movement must enqueue Y-slab dirty slices");
        while (mgr.pendingDirtySliceCount() > 0) {
            int bytes = mgr.flushDirtySlicesWithinBudget(ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
            assertTrue(bytes > 0 && bytes <= ClipmapVolume3DManager.MAX_UPLOAD_BYTES_PER_FRAME);
        }
        assertTrue(uploads.stream().anyMatch(u -> u.w() == ClipmapVolume3DManager.DIM_XZ && u.h() == 1));
    }
}
