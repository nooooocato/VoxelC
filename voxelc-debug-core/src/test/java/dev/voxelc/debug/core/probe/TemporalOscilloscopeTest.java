package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("fast")
class TemporalOscilloscopeTest {

    private static final int W = 96;
    private static final int H = 64;
    private static final float FOV = 70.0f;

    @Test
    void probeSpecParsesFlatSchemaIgnoresUnknownKeysAndEnforcesBounds() {
        String json =
                """
                {
                  "schema": 1,
                  "frames": 32,
                  "yawDegPerFrame": 6.0,
                  "pitchDegPerFrame": -0.5,
                  "moveVecPerFrame": [0.0, 0.25, -1.0],
                  "triggerAtFrame": 8,
                  "triggerAction": "custom_stage2_reset",
                  "viewMode": "SHADED",
                  "settle": "none",
                  "oracles": ["abaFlicker", "rotationalHole", "flash", "steadyRef"],
                  "futureStage2ReprojWeight": 0.95,
                  "unknownNested": {"a": 1}
                }
                """;
        ProbeSpec spec = ProbeSpec.fromJson(json);
        assertEquals(1, spec.schema());
        assertEquals(32, spec.frames());
        assertEquals(6.0f, spec.yawDegPerFrame(), 1e-4f);
        assertEquals(-0.5f, spec.pitchDegPerFrame(), 1e-4f);
        assertEquals(0.25f, spec.moveY(), 1e-4f);
        assertEquals(8, spec.triggerAtFrame());
        assertEquals("custom_stage2_reset", spec.triggerAction());
        assertEquals("none", spec.settle());
        assertTrue(spec.hasOracle(ProbeSpec.ORACLE_ABA_FLICKER));
        assertTrue(spec.hasOracle(ProbeSpec.ORACLE_ROTATIONAL_HOLE));
        assertTrue(spec.hasOracle(ProbeSpec.ORACLE_FLASH));
        assertTrue(spec.hasOracle(ProbeSpec.ORACLE_STEADY_REF));

        assertThrows(IllegalArgumentException.class, () -> spec.validateDimensions(1920, 1080));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ProbeSpec.fromJson("{\"schema\":1,\"frames\":65}")
                                .validateDimensions(1280, 720));
        spec.validateDimensions(1280, 720);
    }

    @Test
    void abaFlickerFlagsOpaqueDepthDropoutAndIntraTickBlinkButZeroFpAcrossMcmetaTicks() {
        // 1. Depth dropout: solid wall in frames 0..4, 10x10 patch drops to z=0 on frame 2
        List<TemporalOscilloscope.FrameSample> dropoutFrames = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            ByteBuffer color = solidColor(W, H, 120, 140, 160);
            ByteBuffer depth = solidDepth(W, H, 0.5f);
            if (k == 2) {
                fillDepthRect(depth, W, 30, 20, 10, 10, 0.0f);
                fillColorRect(color, W, 30, 20, 10, 10, 200, 220, 255);
            }
            dropoutFrames.add(sample(k, 100L + k / 3, 0f, 0f, color, depth));
        }
        TemporalOscilloscope.Report rDrop =
                TemporalOscilloscope.evaluate(ProbeSpec.defaults(5), dropoutFrames, List.of());
        assertFalse(rDrop.passed());
        assertTrue(rDrop.abaFlickerCount() >= 100);
        assertTrue(rDrop.flaggedFrames().contains(2));

        // 2. Intra-tick A->B->A luma blink (same gameTick=200 on frames 1,2,3) -> MUST FAIL RED
        List<TemporalOscilloscope.FrameSample> blinkFrames = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            ByteBuffer color = solidColor(W, H, 100, 100, 100);
            ByteBuffer depth = solidDepth(W, H, 0.4f);
            if (k == 2) {
                fillColorRect(color, W, 20, 20, 10, 10, 200, 200, 200);
            }
            blinkFrames.add(sample(k, 200L, 0f, 0f, color, depth));
        }
        TemporalOscilloscope.Report rBlink =
                TemporalOscilloscope.evaluate(ProbeSpec.defaults(5), blinkFrames, List.of());
        assertFalse(rBlink.passed());
        assertTrue(rBlink.abaFlickerCount() >= 100);
        assertTrue(rBlink.flaggedFrames().contains(2));

        // 3. 20Hz .mcmeta animated water/lava patch (1600 px >> 64 px) oscillating across gameTicks
        // -> 0% FP
        List<TemporalOscilloscope.FrameSample> mcmetaFrames = new ArrayList<>();
        for (int k = 0; k < 6; k++) {
            int luma = (k % 2 == 0) ? 70 : 190;
            ByteBuffer color = solidColor(W, H, 110, 120, 130);
            fillColorRect(color, W, 10, 10, 40, 40, luma, luma, 220);
            ByteBuffer depth = solidDepth(W, H, 0.4f);
            mcmetaFrames.add(sample(k, 300L + k, 0f, 0f, color, depth));
        }
        TemporalOscilloscope.Report rMcmeta =
                TemporalOscilloscope.evaluate(ProbeSpec.defaults(6), mcmetaFrames, List.of());
        assertTrue(
                rMcmeta.passed(),
                "20Hz .mcmeta animation across gameTick boundaries must yield 0 FP");
        assertEquals(0, rMcmeta.abaFlickerCount());
        assertEquals(0, rMcmeta.flashCount());
    }

    @Test
    void rotationalHoleFlagsLeadingEdgeDisocclusionAndZeroFpOnJaggedMountainSkyline() {
        float yawStep = 6.0f; // 360 deg/s at 60Hz
        ProbeSpec spec =
                ProbeSpec.fromJson(
                        "{\"schema\":1,\"frames\":10,\"yawDegPerFrame\":6.0,\"oracles\":[\"rotationalHole\"]}");

        // 1. Clean jagged mountain skyline rotated across 10 frames -> 0% FP
        List<TemporalOscilloscope.FrameSample> mountain = new ArrayList<>();
        for (int k = 0; k < 10; k++) {
            float yaw = k * yawStep;
            ByteBuffer depth = renderSyntheticMountainDepth(W, H, yaw, 0.0f, FOV, -1, 0);
            ByteBuffer color = solidColor(W, H, 110, 130, 150);
            mountain.add(sample(k, 400L + k / 3, yaw, 0.0f, color, depth));
        }
        TemporalOscilloscope.Report rMountain =
                TemporalOscilloscope.evaluate(spec, mountain, List.of());
        assertTrue(
                rMountain.passed(),
                "Jagged mountain skyline must have 0 rotationalHole FP, got "
                        + rMountain.rotationalHoleCount());
        assertEquals(0, rMountain.rotationalHoleCount());

        // 2. Inject leading-edge hole (right edge x >= W - 16 blanked to z=0 on frame 3 only) ->
        // MUST FAIL RED
        List<TemporalOscilloscope.FrameSample> holeFrames = new ArrayList<>();
        for (int k = 0; k < 10; k++) {
            float yaw = k * yawStep;
            ByteBuffer depth =
                    renderSyntheticMountainDepth(W, H, yaw, 0.0f, FOV, k == 3 ? W - 14 : -1, 0);
            ByteBuffer color = solidColor(W, H, 110, 130, 150);
            holeFrames.add(sample(k, 500L + k / 3, yaw, 0.0f, color, depth));
        }
        TemporalOscilloscope.Report rHole =
                TemporalOscilloscope.evaluate(spec, holeFrames, List.of());
        assertFalse(rHole.passed(), "Leading-edge rotational hole on frame 3 must fail Red");
        assertTrue(rHole.rotationalHoleCount() >= 32);
        assertTrue(rHole.flaggedFrames().contains(3));

        // 3. Bottom-up GPU framebuffer with pitch=+14deg + rotating textured colors -> 0% FP on
        // both abaFlicker & rotationalHole
        ProbeSpec fullSweepSpec =
                ProbeSpec.fromJson(
                        "{\"schema\":1,\"frames\":8,\"yawDegPerFrame\":6.0,\"oracles\":[\"abaFlicker\",\"rotationalHole\",\"flash\"]}");
        List<TemporalOscilloscope.FrameSample> bottomUpSweep = new ArrayList<>();
        for (int k = 0; k < 8; k++) {
            float yaw = 35.0f + k * yawStep;
            ByteBuffer topDownDepth = renderSyntheticMountainDepth(W, H, yaw, 14.0f, FOV, -1, 0);
            ByteBuffer bottomUpDepth = flipRows(topDownDepth, W, H);
            ByteBuffer noisyColor = ByteBuffer.allocate(W * H * 4);
            for (int y = 0; y < H; y++) {
                for (int x = 0; x < W; x++) {
                    int stripe = (((x + k * 7) ^ y) & 1) == 0 ? 70 : 190;
                    noisyColor
                            .put((byte) stripe)
                            .put((byte) stripe)
                            .put((byte) 140)
                            .put((byte) 255);
                }
            }
            noisyColor.rewind();
            bottomUpSweep.add(
                    new TemporalOscilloscope.FrameSample(
                            k,
                            W,
                            H,
                            noisyColor,
                            0,
                            4,
                            bottomUpDepth,
                            0,
                            true,
                            new TemporalOscilloscope.FrameMeta(
                                    k, 500L, false, 0, yaw, 14.0f, FOV, 0, 118, 0, 0f, 0f)));
        }
        TemporalOscilloscope.Report rBottomUp =
                TemporalOscilloscope.evaluate(fullSweepSpec, bottomUpSweep, List.of());
        assertTrue(
                rBottomUp.passed(),
                "Bottom-up pitched yaw sweep over textured terrain must yield 0 FP: "
                        + rBottomUp.summary());
        assertEquals(0, rBottomUp.abaFlickerCount());
        assertEquals(0, rBottomUp.rotationalHoleCount());
    }

    private static ByteBuffer flipRows(ByteBuffer src, int w, int h) {
        ByteBuffer dst = ByteBuffer.allocate(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
        int rowBytes = w * 4;
        for (int y = 0; y < h; y++) {
            int srcOff = (h - 1 - y) * rowBytes;
            int dstOff = y * rowBytes;
            for (int i = 0; i < rowBytes; i++) {
                dst.put(dstOff + i, src.get(srcOff + i));
            }
        }
        dst.rewind();
        return dst;
    }

    @Test
    void flashOracleFlagsBlackNanAndSpikeFramesAndSteadyRefMeasuresConvergence() {
        ProbeSpec spec =
                ProbeSpec.fromJson(
                        "{\"schema\":1,\"frames\":5,\"oracles\":[\"flash\",\"steadyRef\"]}");
        // 1. Black flash on frame 2
        List<TemporalOscilloscope.FrameSample> black = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            ByteBuffer color = k == 2 ? solidColor(W, H, 0, 0, 0) : solidColor(W, H, 128, 128, 128);
            black.add(sample(k, 600L + k, 0f, 0f, color, solidDepth(W, H, 0.5f)));
        }
        TemporalOscilloscope.Report rBlack = TemporalOscilloscope.evaluate(spec, black, List.of());
        assertFalse(rBlack.passed());
        assertTrue(rBlack.flashCount() >= 1);
        assertTrue(rBlack.flaggedFrames().contains(2));

        // 2. NaN depth on frame 1
        List<TemporalOscilloscope.FrameSample> nanFrames = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            ByteBuffer depth = solidDepth(W, H, 0.5f);
            if (k == 1) {
                depth.putFloat(0, Float.NaN);
            }
            nanFrames.add(sample(k, 700L + k, 0f, 0f, solidColor(W, H, 128, 128, 128), depth));
        }
        TemporalOscilloscope.Report rNan =
                TemporalOscilloscope.evaluate(spec, nanFrames, List.of());
        assertFalse(rNan.passed());
        assertTrue(rNan.flaggedFrames().contains(1));

        // 3. Steady reference convergence & deterministic hash parity
        List<TemporalOscilloscope.FrameSample> converging = new ArrayList<>();
        ByteBuffer refColor = solidColor(W, H, 120, 130, 140);
        ByteBuffer refDepth = solidDepth(W, H, 0.5f);
        for (int k = 0; k < 5; k++) {
            ByteBuffer c = k < 2 ? solidColor(W, H, 20, 20, 20) : solidColor(W, H, 120, 130, 140);
            converging.add(sample(k, 800L + k, 0f, 0f, c, solidDepth(W, H, 0.5f)));
        }
        TemporalOscilloscope.FrameSample ref = sample(99, 899L, 0f, 0f, refColor, refDepth);
        TemporalOscilloscope.Report rConv1 =
                TemporalOscilloscope.evaluate(
                        ProbeSpec.fromJson(
                                "{\"schema\":1,\"frames\":5,\"oracles\":[\"steadyRef\"]}"),
                        converging,
                        List.of(ref));
        TemporalOscilloscope.Report rConv2 =
                TemporalOscilloscope.evaluate(
                        ProbeSpec.fromJson(
                                "{\"schema\":1,\"frames\":5,\"oracles\":[\"steadyRef\"]}"),
                        converging,
                        List.of(ref));
        assertTrue(rConv1.passed());
        assertEquals(2, rConv1.framesToConverge());
        assertEquals(rConv1.statsHash(), rConv2.statsHash());
        assertNotEquals("", rConv1.statsHash());
    }

    @Test
    void detectsSyntheticThreeFrameWholePageFlashAcrossStationaryYawSweepAndBackwardFlight() {
        ProbeSpec flashSpec =
                ProbeSpec.fromJson("{\"schema\":1,\"frames\":12,\"oracles\":[\"flash\"]}");

        // 1. Stationary 3-frame whole-page depth drop (~5.2% of 96x64 = 320 px on frames 4, 5, 6)
        // -> MUST FAIL!
        List<TemporalOscilloscope.FrameSample> statPageFlash = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            ByteBuffer color = solidColor(W, H, 100, 140, 120);
            ByteBuffer depth = solidDepth(W, H, 0.5f);
            if (k >= 4 && k <= 6) {
                // 20x16 = 320 px (~5.2% screen area, mean luma delta < 0.03 << 0.30)
                fillDepthRect(depth, W, 32, 20, 20, 16, 0.0f);
                fillColorRect(color, W, 32, 20, 20, 16, 170, 200, 240);
            }
            statPageFlash.add(sample(k, 900L + k, 0f, 0f, color, depth));
        }
        TemporalOscilloscope.Report rStat =
                TemporalOscilloscope.evaluate(flashSpec, statPageFlash, List.of());
        assertFalse(rStat.passed(), "3-frame whole-page depth flash must fail: " + rStat.summary());
        assertTrue(rStat.flashCount() >= 3, "Expected >=3 flash frames, got " + rStat.flashCount());
        assertTrue(
                rStat.flaggedFrames().containsAll(List.of(4, 5, 6)),
                "flagged=" + rStat.flaggedFrames());

        // 2. Stationary 3-frame localized luma-only page flash (~6.5% screen area, ΔmeanLuma ~0.03
        // << 0.30) -> MUST FAIL!
        List<TemporalOscilloscope.FrameSample> lumaPageFlash = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            ByteBuffer color = solidColor(W, H, 90, 110, 95);
            ByteBuffer depth = solidDepth(W, H, 0.5f);
            if (k >= 3 && k <= 5) {
                fillColorRect(color, W, 20, 20, 20, 20, 245, 245, 245);
            }
            lumaPageFlash.add(sample(k, 950L + k, 0f, 0f, color, depth));
        }
        TemporalOscilloscope.Report rLuma =
                TemporalOscilloscope.evaluate(flashSpec, lumaPageFlash, List.of());
        assertFalse(
                rLuma.passed(), "3-frame localized luma page flash must fail: " + rLuma.summary());
        assertTrue(rLuma.flashCount() >= 3, "Expected >=3 flash frames: " + rLuma.summary());
        assertTrue(
                rLuma.flaggedFrames().containsAll(List.of(3, 4, 5)),
                "flagged=" + rLuma.flaggedFrames());

        // 3. Live unfrozen yaw-sweep (6 deg/frame) with 3-frame world-space whole-page dropout on
        // frames 4, 5, 6 -> MUST FAIL!
        List<TemporalOscilloscope.FrameSample> yawPageFlash = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            float yaw = k * 4.0f;
            ByteBuffer depth = renderSyntheticMountainDepth(W, H, yaw, 10.0f, FOV, -1, 0);
            if (k >= 4 && k <= 6) {
                // Blank a central terrain page (~6% of screen) that stays visible in anchor frames
                // 3 and 7
                fillDepthRect(depth, W, 36, 36, 20, 20, 0.0f);
            }
            ByteBuffer color = solidColor(W, H, 100, 140, 120);
            yawPageFlash.add(sample(k, 1000L + k, yaw, 10.0f, color, depth));
        }
        TemporalOscilloscope.Report rYaw =
                TemporalOscilloscope.evaluate(flashSpec, yawPageFlash, List.of());
        assertFalse(
                rYaw.passed(),
                "3-frame whole-page flash during live unfrozen yaw sweep must fail: "
                        + rYaw.summary());
        assertTrue(
                rYaw.flashCount() >= 3,
                "Expected >=3 flash frames during yaw sweep: " + rYaw.summary());
        assertTrue(
                rYaw.flaggedFrames().containsAll(List.of(4, 5, 6)),
                "flagged=" + rYaw.flaggedFrames());

        // 4. Live translating backward-flight with 3-frame whole-page tile dropout on frames 4, 5,
        // 6 -> MUST FAIL!
        List<TemporalOscilloscope.FrameSample> flightPageFlash = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            ByteBuffer color = solidColor(W, H, 100, 140, 120);
            ByteBuffer depth = solidDepth(W, H, 0.5f);
            if (k >= 4 && k <= 6) {
                fillDepthRect(
                        depth, W, 24, 24, 24, 16, 0.0f); // 6 x 8x8 tiles = 384 px (~6.25% screen)
            }
            flightPageFlash.add(
                    new TemporalOscilloscope.FrameSample(
                            k,
                            W,
                            H,
                            color,
                            0,
                            depth,
                            0,
                            new TemporalOscilloscope.FrameMeta(
                                    k, 1100L + k, false, 12, 35.0f, 24.0f, FOV, 0.0, 140.0,
                                    -k * 1.25, 0f, 0f)));
        }
        TemporalOscilloscope.Report rFlight =
                TemporalOscilloscope.evaluate(flashSpec, flightPageFlash, List.of());
        assertFalse(
                rFlight.passed(),
                "3-frame whole-page flash during backward flight must fail: " + rFlight.summary());
        assertTrue(
                rFlight.flashCount() >= 3,
                "Expected >=3 flash frames during flight: " + rFlight.summary());
        assertTrue(
                rFlight.flaggedFrames().containsAll(List.of(4, 5, 6)),
                "flagged=" + rFlight.flaggedFrames());
    }

    private static TemporalOscilloscope.FrameSample sample(
            int k, long tick, float yaw, float pitch, ByteBuffer color, ByteBuffer depth) {
        return new TemporalOscilloscope.FrameSample(
                k,
                W,
                H,
                color,
                0,
                depth,
                0,
                new TemporalOscilloscope.FrameMeta(
                        k, tick, false, 0, yaw, pitch, FOV, 0, 80, 0, 0f, 0f));
    }

    private static ByteBuffer solidColor(int w, int h, int r, int g, int b) {
        ByteBuffer buf = ByteBuffer.allocate(w * h * 4);
        for (int i = 0; i < w * h; i++) {
            buf.put((byte) r).put((byte) g).put((byte) b).put((byte) 255);
        }
        buf.rewind();
        return buf;
    }

    private static ByteBuffer solidDepth(int w, int h, float z) {
        ByteBuffer buf = ByteBuffer.allocate(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < w * h; i++) {
            buf.putFloat(z);
        }
        buf.rewind();
        return buf;
    }

    private static void fillColorRect(
            ByteBuffer buf, int w, int rx, int ry, int rw, int rh, int r, int g, int b) {
        for (int y = ry; y < ry + rh; y++) {
            for (int x = rx; x < rx + rw; x++) {
                int off = (y * w + x) * 4;
                buf.put(off, (byte) r)
                        .put(off + 1, (byte) g)
                        .put(off + 2, (byte) b)
                        .put(off + 3, (byte) 255);
            }
        }
    }

    private static void fillDepthRect(
            ByteBuffer buf, int w, int rx, int ry, int rw, int rh, float z) {
        for (int y = ry; y < ry + rh; y++) {
            for (int x = rx; x < rx + rw; x++) {
                buf.putFloat((y * w + x) * 4, z);
            }
        }
    }

    /**
     * Ray-casts a procedural jagged mountain range skyline in exact Minecraft yaw/pitch camera
     * coordinates.
     */
    private static ByteBuffer renderSyntheticMountainDepth(
            int w,
            int h,
            float yawDeg,
            float pitchDeg,
            float fovDeg,
            int holeStartX,
            int holeStartY) {
        ByteBuffer buf = ByteBuffer.allocate(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double fx = -Math.sin(yaw) * Math.cos(pitch);
        double fy = -Math.sin(pitch);
        double fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = -Math.cos(yaw);
        double rz = -Math.sin(yaw);
        double ux = -fz * Math.sin(pitch) * 0.0 + (-rz * fy);
        // Exact cross(R, F):
        double upX = 0.0 * fz - rz * fy;
        double upY = rz * fx - rx * fz;
        double upZ = rx * fy - 0.0 * fx;
        double focal = (h * 0.5) / Math.tan(Math.toRadians(fovDeg) * 0.5);
        double cx = w * 0.5;
        double cy = h * 0.5;
        for (int y = 0; y < h; y++) {
            double yn = -(y + 0.5 - cy) / focal;
            for (int x = 0; x < w; x++) {
                double xn = (x + 0.5 - cx) / focal;
                double dx = fx + xn * rx + yn * upX;
                double dy = fy + yn * upY;
                double dz = fz + xn * rz + yn * upZ;
                double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                double az = Math.atan2(dx, dz);
                double elev = Math.asin(Math.max(-1.0, Math.min(1.0, dy / len)));
                // Jagged sawtooth + harmonic mountain skyline
                double ridge =
                        -0.05 + 0.22 * Math.abs(Math.sin(az * 7.0)) + 0.09 * Math.sin(az * 19.0);
                boolean hit = elev <= ridge;
                if (holeStartX >= 0 && x >= holeStartX && y >= holeStartY) {
                    hit = false;
                }
                buf.putFloat((y * w + x) * 4, hit ? 0.35f : 0.0f);
            }
        }
        buf.rewind();
        return buf;
    }
}
