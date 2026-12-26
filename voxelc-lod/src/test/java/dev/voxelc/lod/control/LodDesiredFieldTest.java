package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 unit and property tests for {@link LodDesiredField}: baseline-FOV sprint invariance
 * ({@code 70 deg <-> 80.5 deg}), concave-clamped {@code (delta_xz, delta_y)} SSE, narrow view-cone
 * Spyglass zoom ({@code <= 4,096} slots), and {@code 360 deg} rotational invariance outside the
 * zoom cone.
 */
final class LodDesiredFieldTest {

    @Test
    void sprintFovTogglingProducesZeroRingAndTileChurn() {
        LodDesiredField.CameraFieldInput walk =
                LodDesiredField.CameraFieldInput.standard(
                        128.0, 80.0, -64.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 12, 128, false, 1.0f,
                        4);
        LodDesiredField.CameraFieldInput sprint =
                LodDesiredField.CameraFieldInput.standard(
                        128.0, 80.0, -64.0, 1.0, 0.0, 0.0, 70.0f, 80.5f, 1440, 12, 128, false, 1.0f,
                        4);

        LodDesiredField.BaselineRingRadii walkRadii = LodDesiredField.solveBaselineRingRadii(walk);
        LodDesiredField.BaselineRingRadii sprintRadii =
                LodDesiredField.solveBaselineRingRadii(sprint);
        assertEquals(
                walkRadii,
                sprintRadii,
                "Baseline ring radii must not change when sprint FOV toggles 70 <-> 80.5 deg");

        int churnCount = 0;
        for (int shift = 0; shift <= 4; shift++) {
            for (int nx = -8; nx <= 8; nx++) {
                for (int nz = -8; nz <= 8; nz++) {
                    long key = PackedNodeKey.pack(shift, nx, nz, 4 >> shift);
                    LodDesiredField.DesiredNodeResult a =
                            LodDesiredField.evaluateNode(walk, key, 16, 24);
                    LodDesiredField.DesiredNodeResult b =
                            LodDesiredField.evaluateNode(sprint, key, 16, 24);
                    if (a.desiredLod() != b.desiredLod()
                            || a.fine1mDesired() != b.fine1mDesired()) {
                        churnCount++;
                    }
                    assertEquals(a.ssePx(), b.ssePx(), 1e-9);
                }
            }
        }
        assertEquals(
                0,
                churnCount,
                "70 deg <-> 80.5 deg sprint FOV toggling must cause strictly 0 ring-tile churn");
    }

    @Test
    void concaveDeltaClampRefinesCliffsWhileBoundingExtremeSpires() {
        int flatU8 = VclodV5Codec.encodeDeltaMeters(0.0f);
        int hillU8 = VclodV5Codec.encodeDeltaMeters(2.0f);
        int cliffU8 = VclodV5Codec.encodeDeltaMeters(8.0f);
        int spireU8 = VclodV5Codec.encodeDeltaMeters(VclodV5Codec.MAX_DELTA_METERS);

        double flat = LodDesiredField.concaveClampDeltaU8(flatU8, flatU8);
        double hill = LodDesiredField.concaveClampDeltaU8(hillU8, hillU8);
        double cliff = LodDesiredField.concaveClampDeltaU8(cliffU8, cliffU8);
        double spire = LodDesiredField.concaveClampDeltaU8(spireU8, spireU8);

        assertEquals(0.0, flat, 1e-9);
        assertTrue(hill > flat, "Moderate terrain error must exceed flat error");
        assertTrue(cliff > hill, "Steep cliffs must have higher effective error than gentle hills");
        assertTrue(spire >= cliff, "Clamped curve must remain monotonic");
        assertTrue(
                spire <= LodDesiredField.DEFAULT_CONCAVE_CAP_METERS + 1e-9,
                "Concave clamp must bound extreme spire error to prevent runaway slot blowup");

        // Verify strict concavity (diminishing marginal gain per meter).
        double slopeLow = (hill - flat) / 2.0;
        double slopeMid = (cliff - hill) / 6.0;
        double slopeHigh = (spire - cliff) / (VclodV5Codec.MAX_DELTA_METERS - 8.0);
        assertTrue(
                slopeLow > slopeMid && slopeMid > slopeHigh,
                "Clamp must be strictly concave: low="
                        + slopeLow
                        + " mid="
                        + slopeMid
                        + " high="
                        + slopeHigh);

        // Steep cliff at intermediate distance refines finer than flat terrain at the same
        // distance.
        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 64.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 12, 128, false, 1.0f, 4);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        int testNx = (int) Math.round((radii.r2Blocks() * 1.15) / 64.0);
        long nodeKey = PackedNodeKey.pack(2, testNx, 0, 1);

        LodDesiredField.DesiredNodeResult flatRes =
                LodDesiredField.evaluateNode(cam, nodeKey, flatU8, flatU8);
        LodDesiredField.DesiredNodeResult cliffRes =
                LodDesiredField.evaluateNode(cam, nodeKey, cliffU8, cliffU8);
        LodDesiredField.DesiredNodeResult spireRes =
                LodDesiredField.evaluateNode(cam, nodeKey, spireU8, spireU8);
        assertTrue(cliffRes.ssePx() > flatRes.ssePx(), "Cliff SSE must exceed flat SSE");
        assertTrue(
                cliffRes.desiredLod() <= flatRes.desiredLod(),
                "Cliff must request equal or finer LOD");
        // Extreme spire far outside horizon must not pull LOD all the way to 1.
        long veryFarKey = PackedNodeKey.pack(4, 7, 0, 0);
        LodDesiredField.DesiredNodeResult farSpire =
                LodDesiredField.evaluateNode(cam, veryFarKey, spireU8, spireU8);
        assertTrue(
                farSpire.desiredLod() >= 3,
                "Concave clamp must prevent distant lone spire from demanding LOD 1/2");
    }

    @Test
    void narrowZoomConeRefinesInsideConeAndPreserves360InvarianceOutsideCone() {
        LodDesiredField.CameraFieldInput noZoom =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 64.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 12, 128, false, 1.0f, 4);
        LodDesiredField.CameraFieldInput zoomEast =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 64.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 12, 128, true, 8.0f, 4);

        // Node directly east (+X, inside narrow spyglass cone) at ~900 m.
        long eastFar = PackedNodeKey.pack(3, 7, 0, 0);
        // Node directly west (-X, outside cone) at same distance.
        long westFar = PackedNodeKey.pack(3, -8, 0, 0);
        // Node directly north (-Z, outside cone) at same distance.
        long northFar = PackedNodeKey.pack(3, 0, -8, 0);

        LodDesiredField.DesiredNodeResult eastNoZoom =
                LodDesiredField.evaluateNode(noZoom, eastFar, 8, 8);
        LodDesiredField.DesiredNodeResult eastZoom =
                LodDesiredField.evaluateNode(zoomEast, eastFar, 8, 8);
        LodDesiredField.DesiredNodeResult westNoZoom =
                LodDesiredField.evaluateNode(noZoom, westFar, 8, 8);
        LodDesiredField.DesiredNodeResult westZoom =
                LodDesiredField.evaluateNode(zoomEast, westFar, 8, 8);
        LodDesiredField.DesiredNodeResult northZoom =
                LodDesiredField.evaluateNode(zoomEast, northFar, 8, 8);

        assertTrue(eastZoom.zoomBoosted(), "Node along zoom look ray must be marked zoomBoosted");
        assertTrue(
                eastZoom.desiredLod() < eastNoZoom.desiredLod(),
                "Zoom cone must demand finer LOD inside cone: zoom="
                        + eastZoom.desiredLod()
                        + " base="
                        + eastNoZoom.desiredLod());
        assertFalse(westZoom.zoomBoosted(), "Node behind camera must not be zoomBoosted");
        assertFalse(northZoom.zoomBoosted(), "Node 90 deg off-axis must not be zoomBoosted");
        assertEquals(
                westNoZoom.desiredLod(),
                westZoom.desiredLod(),
                "Outside-cone node must keep baseline LOD");
        assertEquals(
                westNoZoom.ssePx(),
                westZoom.ssePx(),
                1e-9,
                "Outside-cone SSE must be invariant under zoom");

        // Verify strict 360-degree rotational invariance when zoom is inactive.
        LodDesiredField.CameraFieldInput yaw0 =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 64.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 12, 128, false, 1.0f, 4);
        LodDesiredField.CameraFieldInput yaw137 =
                LodDesiredField.CameraFieldInput.standard(
                        0.0,
                        64.0,
                        0.0,
                        Math.cos(2.39),
                        -0.35,
                        Math.sin(2.39),
                        70.0f,
                        70.0f,
                        1440,
                        12,
                        128,
                        false,
                        1.0f,
                        4);
        for (int nx = -4; nx <= 4; nx++) {
            for (int nz = -4; nz <= 4; nz++) {
                long k = PackedNodeKey.pack(2, nx, nz, 1);
                assertEquals(
                        LodDesiredField.evaluateNode(yaw0, k, 12, 12).desiredLod(),
                        LodDesiredField.evaluateNode(yaw137, k, 12, 12).desiredLod(),
                        "Baseline desired LOD must be 360-degree rotationally invariant");
            }
        }
    }

    @Test
    void baselineRingRadiiRespectResolutionVanillaRdFloorHysteresisAndSmall480pWindow() {
        int[] rds = {12, 16, 32};
        float[] fovs = {70.0f, 90.0f};
        int[] heights = {720, 1080, 1440, 2160};
        for (int rd : rds) {
            double rdBlocks = rd * 16.0;
            for (float fov : fovs) {
                LodDesiredField.BaselineRingRadii r720 =
                        LodDesiredField.solveBaselineRingRadii(
                                LodDesiredField.CameraFieldInput.standard(
                                        0, 64, 0, 1, 0, 0, fov, fov, 720, rd, 256, false, 1.0f, 4));
                LodDesiredField.BaselineRingRadii r4k =
                        LodDesiredField.solveBaselineRingRadii(
                                LodDesiredField.CameraFieldInput.standard(
                                        0, 64, 0, 1, 0, 0, fov, fov, 2160, rd, 256, false, 1.0f,
                                        4));
                assertTrue(r4k.r1Blocks() >= r720.r1Blocks(), "4K R1 must be >= 720p R1");
                assertTrue(r4k.r2Blocks() >= r720.r2Blocks(), "4K R2 must be >= 720p R2");
                assertTrue(r4k.r3Blocks() >= r720.r3Blocks(), "4K R3 must be >= 720p R3");
            }
            for (int h : heights) {
                LodDesiredField.BaselineRingRadii r =
                        LodDesiredField.solveBaselineRingRadii(
                                LodDesiredField.CameraFieldInput.standard(
                                        0, 64, 0, 1, 0, 0, 70.0f, 70.0f, h, rd, 256, false, 1.0f,
                                        4));
                assertTrue(r.r0Blocks() >= rdBlocks, "R0 must enforce vanilla RD floor");
                assertTrue(
                        r.r1Blocks() >= r.r0Blocks() + 64.0 - 1e-6,
                        "R1 must maintain hysteresis above R0");
                assertTrue(
                        r.r2Blocks() >= r.r1Blocks() + 128.0 - 1e-6,
                        "R2 must maintain hysteresis above R1");
                assertTrue(
                        r.r3Blocks() >= r.r2Blocks() + 256.0 - 1e-6,
                        "R3 must maintain hysteresis above R2");
                assertEquals(256.0 * 16.0, r.rMaxBlocks(), 1e-6);
            }
        }

        // Small 480p window at RD=12 must enforce the 720p minimum effective viewport height floor
        // so
        // LOD 1..3 rings stay well-spaced instead of bunching up against L0.
        LodDesiredField.CameraFieldInput cam480 =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 128.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 480, 12, 128, false, 1.0f, 4);
        LodDesiredField.CameraFieldInput cam720 =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 128.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 12, 128, false, 1.0f, 4);
        LodDesiredField.BaselineRingRadii r480 = LodDesiredField.solveBaselineRingRadii(cam480);
        LodDesiredField.BaselineRingRadii r720Ref = LodDesiredField.solveBaselineRingRadii(cam720);
        assertEquals(
                r720Ref,
                r480,
                "480p small window must inherit the 720p minimum effective focal height floor");
        assertTrue(
                r480.r1Blocks() >= r480.r0Blocks() + 96.0 - 1e-6,
                "480p RD=12 must preserve >= 6-chunk (96m) LOD 1 ring outside R0");
        assertTrue(
                r480.r2Blocks() >= r480.r1Blocks() + 192.0 - 1e-6,
                "480p RD=12 must preserve >= 12-chunk (192m) LOD 2 ring outside R1");
        long valleyKey = PackedNodeKey.packLod0(14, 4, 0);
        assertEquals(
                1,
                LodDesiredField.evaluateNode(cam480, valleyKey, 0, 0).desiredLod(),
                "High-altitude valley outside R0 must select LOD 1 instead of jumping straight to LOD 2");

        // Explicit 512c horizon expands rMaxBlocks cleanly.
        LodDesiredField.BaselineRingRadii r512 =
                LodDesiredField.solveBaselineRingRadii(
                        LodDesiredField.CameraFieldInput.standard(
                                0, 64, 0, 1, 0, 0, 70.0f, 70.0f, 1440, 12, 512, false, 1.0f, 4));
        assertEquals(512.0 * 16.0, r512.rMaxBlocks(), 1e-6);
    }

    @Test
    void clipmapLodScaleClampsToQuarterThroughFourXAndScalesEffectiveErrorMonotonically() {
        LodDesiredField.CameraFieldInput base =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 64.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 12, 512, false, 1.0f, 4);
        assertEquals(1.0f, base.clipmapLodScale(), 1e-6f);

        LodDesiredField.CameraFieldInput clampedLow = base.withClipmapLodScale(0.05f);
        LodDesiredField.CameraFieldInput clampedHigh = base.withClipmapLodScale(99.0f);
        LodDesiredField.CameraFieldInput nanScale = base.withClipmapLodScale(Float.NaN);
        assertEquals(0.25f, clampedLow.clipmapLodScale(), 1e-6f);
        assertEquals(4.0f, clampedHigh.clipmapLodScale(), 1e-6f);
        assertEquals(1.0f, nanScale.clipmapLodScale(), 1e-6f);

        assertEquals(1.5 / 0.5, LodDesiredField.effectiveErrorPx(1.5f, 0.5f), 1e-9);
        assertEquals(1.5 / 2.0, LodDesiredField.effectiveErrorPx(1.5f, 2.0f), 1e-9);

        LodDesiredField.BaselineRingRadii rHalf =
                LodDesiredField.solveBaselineRingRadii(base.withClipmapLodScale(0.5f));
        LodDesiredField.BaselineRingRadii rOne = LodDesiredField.solveBaselineRingRadii(base);
        LodDesiredField.BaselineRingRadii rDouble =
                LodDesiredField.solveBaselineRingRadii(base.withClipmapLodScale(2.0f));
        assertTrue(
                rHalf.r1Blocks() < rOne.r1Blocks() && rOne.r1Blocks() < rDouble.r1Blocks(),
                "clipmapLodScale must scale R1 monotonically: 0.5x="
                        + rHalf.r1Blocks()
                        + " 1.0x="
                        + rOne.r1Blocks()
                        + " 2.0x="
                        + rDouble.r1Blocks());
        assertTrue(
                rHalf.r2Blocks() < rOne.r2Blocks() && rOne.r2Blocks() < rDouble.r2Blocks(),
                "clipmapLodScale must scale R2 monotonically");
        assertTrue(
                rHalf.r3Blocks() < rOne.r3Blocks() && rOne.r3Blocks() < rDouble.r3Blocks(),
                "clipmapLodScale must scale R3 monotonically");
    }
}
