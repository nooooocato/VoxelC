package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 tests for {@link DualWatermarkPressureController}: {@code P_admit >= 0.85} pause
 * latch, strict dual-condition unlatch ({@code P_evict <= 0.75 && P_admit < 0.85}), net-new-only
 * {@code inflight} excluding COW replacements, {@code headroom / T_compile} paced readmission, and
 * {@code N+3} anti-bang-bang dynamics.
 */
final class DualWatermarkPressureControllerTest {

    private static ArenaPressureSnapshot snap(
            long frame,
            int residentSlots,
            int capSlots,
            int netNewInflightSlots,
            int quarantinePending,
            double compileEmaMs) {
        return new ArenaPressureSnapshot(
                frame,
                residentSlots * 100L,
                capSlots * 100L,
                residentSlots * 10L,
                capSlots * 10L,
                residentSlots,
                capSlots,
                residentSlots / 2,
                capSlots,
                residentSlots / 4,
                capSlots,
                netNewInflightSlots * 100L,
                netNewInflightSlots * 10L,
                netNewInflightSlots,
                quarantinePending,
                compileEmaMs);
    }

    @Test
    void latchesPauseAt85AndStrictlyRequiresBothEvict75AndAdmitBelow85ToUnlatch() {
        DualWatermarkPressureController ctrl = new DualWatermarkPressureController();

        // Below 0.85: not paused.
        DualWatermarkPressureController.ControlDirective d0 =
                ctrl.evaluate(snap(1L, 700, 1000, 100, 0, 2.0), 0);
        assertFalse(d0.admissionPaused());
        assertTrue(d0.allowRefinement());

        // Hit P_admit = 0.85: latches pause immediately.
        DualWatermarkPressureController.ControlDirective d1 =
                ctrl.evaluate(snap(2L, 780, 1000, 70, 0, 2.0), 0);
        assertTrue(d1.admissionPaused());
        assertTrue(d1.latchedThisFrame());
        assertEquals(0, d1.maxNewAdmissionSlots());
        assertFalse(d1.allowRefinement());
        assertTrue(
                d1.targetRetireSlots() > 0,
                "Paused controller must request coarsening when P_evict > 0.75");

        // P_admit drops below 0.85 (0.80), but P_evict is STILL 0.78 (> 0.75) -> MUST STAY PAUSED.
        DualWatermarkPressureController.ControlDirective d2 =
                ctrl.evaluate(snap(3L, 780, 1000, 20, 60, 2.0), 0);
        assertTrue(d2.admissionPaused(), "Must NOT unlatch while P_evict=0.78 > 0.75");
        assertFalse(d2.unlatchedThisFrame());

        // P_evict drops to 0.74 (<= 0.75), but net-new inflight keeps P_admit = 0.86 (>= 0.85) ->
        // MUST STAY PAUSED.
        DualWatermarkPressureController.ControlDirective d3 =
                ctrl.evaluate(snap(4L, 740, 1000, 120, 0, 2.0), 0);
        assertTrue(d3.admissionPaused(), "Must NOT unlatch while P_admit=0.86 >= 0.85");
        assertFalse(d3.unlatchedThisFrame());

        // Both P_evict <= 0.75 (0.74) AND P_admit < 0.85 (0.78) -> UNLATCHES CLEANLY.
        DualWatermarkPressureController.ControlDirective d4 =
                ctrl.evaluate(snap(5L, 740, 1000, 40, 0, 2.0), 0);
        assertFalse(d4.admissionPaused(), "Must unlatch once P_evict <= 0.75 && P_admit < 0.85");
        assertTrue(d4.unlatchedThisFrame());
        assertTrue(d4.maxNewAdmissionSlots() > 0);
    }

    @Test
    void netNewInflightStrictlyExcludesCowReplacements() {
        long k1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(1, 2, 3), ResidencyTier.L1_2M);
        long k2 = PackedNodeKey.withTier(PackedNodeKey.packLod0(2, 2, 3), ResidencyTier.L1_1M);
        long k3 = PackedNodeKey.withTier(PackedNodeKey.packLod0(3, 2, 3), ResidencyTier.SUPER);

        UploadTicket cowReplace1 = new UploadTicket(k1, 1, 0, false, false, true, 500, 50, 10L);
        UploadTicket cowReplace2 = new UploadTicket(k2, 1, 0, true, false, true, 900, 80, 10L);
        UploadTicket netNew = new UploadTicket(k3, 2, 2, false, false, false, 300, 20, 10L);

        List<UploadTicket> batch = List.of(cowReplace1, cowReplace2, netNew);
        assertEquals(1, DualWatermarkPressureController.countNetNewInflightSlots(batch));
        assertEquals(300L, DualWatermarkPressureController.sumNetNewInflightVoxelQuads(batch));
        assertEquals(20L, DualWatermarkPressureController.sumNetNewInflightGeneralQuads(batch));
    }

    @Test
    void pacesReadmissionByHeadroomOverCompileTimeEmaToPreventStampede() {
        DualWatermarkPressureController ctrl = new DualWatermarkPressureController();

        // 700 resident out of 1000 -> 150 slots of headroom to the 0.85 admission ceiling.
        DualWatermarkPressureController.ControlDirective fastCompile =
                ctrl.evaluate(snap(1L, 700, 1000, 0, 0, 1.5), 0);
        DualWatermarkPressureController.ControlDirective slowCompile =
                ctrl.evaluate(snap(2L, 700, 1000, 0, 0, 12.0), 0);

        assertTrue(
                fastCompile.maxNewAdmissionSlots() > slowCompile.maxNewAdmissionSlots(),
                "Higher T_compile EMA must reduce per-frame paced readmission budget: fast="
                        + fastCompile.maxNewAdmissionSlots()
                        + " slow="
                        + slowCompile.maxNewAdmissionSlots());
        assertTrue(
                slowCompile.maxNewAdmissionSlots() < 150,
                "Paced readmission must never dump 100% of headroom in one burst");
        assertTrue(
                slowCompile.maxNewAdmissionSlots() >= 1,
                "Paced readmission must still make forward progress when headroom exists");
    }

    @Test
    void quarantineAwareCoarseningPreventsOvershootAndBangBangUnderNPlus3Delay() {
        DualWatermarkPressureController ctrl = new DualWatermarkPressureController();

        // Trigger pause at P_evict = 0.86 (860/1000).
        DualWatermarkPressureController.ControlDirective t0 =
                ctrl.evaluate(snap(10L, 860, 1000, 0, 0, 2.0), 0);
        assertTrue(t0.admissionPaused());
        int retiredAtT0 = t0.targetRetireSlots();
        assertTrue(
                retiredAtT0 >= 110 && retiredAtT0 <= 160,
                "Should target retiring roughly 860 - 720 = 140 slots, got " + retiredAtT0);

        // Frames t+1 and t+2: those retiredAtT0 slots are still in N+3 quarantine (not yet freed
        // from resident).
        DualWatermarkPressureController.ControlDirective t1 =
                ctrl.evaluate(snap(11L, 860, 1000, 0, retiredAtT0, 2.0), 0);
        DualWatermarkPressureController.ControlDirective t2 =
                ctrl.evaluate(snap(12L, 860, 1000, 0, retiredAtT0, 2.0), 0);
        assertEquals(
                0,
                t1.targetRetireSlots(),
                "Must account for pending N+3 quarantine instead of over-retiring on t+1");
        assertEquals(
                0,
                t2.targetRetireSlots(),
                "Must account for pending N+3 quarantine instead of over-retiring on t+2");

        // Frame t+3: quarantine drains -> resident drops cleanly to 860 - retiredAtT0 <= 750 ->
        // unlatches!
        DualWatermarkPressureController.ControlDirective t3 =
                ctrl.evaluate(snap(13L, 860 - retiredAtT0, 1000, 0, 0, 2.0), 0);
        assertFalse(t3.admissionPaused());
        assertTrue(t3.unlatchedThisFrame());
        assertEquals(
                0, ctrl.bangBangCycleCount(), "Clean N+3 drain must record 0 bang-bang cycles");
    }

    @Test
    void refinementDeadbandPreventsProactiveCoarsenLimitCycleWhenDemandExceeds78Percent() {
        DualWatermarkPressureController ctrl = new DualWatermarkPressureController();
        int resident = 700;
        int cap = 1_000;
        int[] qRing = new int[3];
        int proactiveTriggers = 0;
        int quiescentStreak = 0;

        for (long f = 1L; f <= 80L; f++) {
            int slot = (int) (f % 3L);
            resident -= qRing[slot];
            qRing[slot] = 0;
            int qPending = qRing[0] + qRing[1] + qRing[2];
            DualWatermarkPressureController.ControlDirective dir =
                    ctrl.evaluate(snap(f, resident, cap, 0, qPending, 1.0), 0);

            if (dir.targetRetireSlots() > 0) {
                proactiveTriggers++;
                qRing[slot] = Math.min(dir.targetRetireSlots(), resident - qPending);
                quiescentStreak = 0;
            } else if (dir.allowRefinement()) {
                // Stationary scene wants >80% capacity: keep refining whenever allowed.
                resident += Math.min(20, dir.maxNewAdmissionSlots());
                quiescentStreak = 0;
            } else {
                quiescentStreak++;
            }
        }
        assertTrue(
                proactiveTriggers <= 1,
                "Refinement deadband must prevent perpetual refine<->proactive-coarsen oscillation; triggers="
                        + proactiveTriggers
                        + " resident="
                        + resident);
        assertTrue(
                quiescentStreak >= 20,
                "Controller must reach steady quiescent deadband with allowRefinement==false & targetRetireSlots==0; streak="
                        + quiescentStreak
                        + " resident="
                        + resident);

        // Once camera-driven eviction drops utilization to <= 0.72, refinement must smoothly
        // re-enable.
        DualWatermarkPressureController.ControlDirective afterDrop =
                ctrl.evaluate(snap(90L, 720, cap, 0, 0, 1.0), 0);
        assertTrue(
                afterDrop.allowRefinement(),
                "Dropping P_evict to <= 0.72 must smoothly re-enable allowRefinement");

        // Spike past 0.78 (e.g. urgent root burst) must latch proactiveRefinementDamped even if
        // coarsen overshoots to 0.74.
        DualWatermarkPressureController.ControlDirective spike =
                ctrl.evaluate(snap(91L, 800, cap, 0, 0, 1.0), 0);
        assertTrue(spike.targetRetireSlots() > 0);
        assertFalse(spike.allowRefinement());
        DualWatermarkPressureController.ControlDirective slightOvershoot =
                ctrl.evaluate(snap(94L, 740, cap, 0, 0, 1.0), 0);
        assertFalse(
                slightOvershoot.allowRefinement(),
                "Post-proactive-coarsen hysteresis must keep refinement damped at 0.74 until P_evict <= 0.72");
        DualWatermarkPressureController.ControlDirective cooled =
                ctrl.evaluate(snap(95L, 720, cap, 0, 0, 1.0), 0);
        assertTrue(
                cooled.allowRefinement(),
                "Once P_evict <= 0.72, post-proactive-coarsen damping must release cleanly");
    }
}
