package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-first L0 integration tests for {@link NestedMonotoneResidencyController},
 * {@link PyramidResidencyCache}, {@link CutSetMaskSolver}, and {@link ColumnEmptyMaskTable}:
 * 1-slice nested monotone parent retention, 0 B coarsening, {@code L0 > L1f(1m) > L1(2m)}
 * precedence, {@code 64b+} {@code l0CpuEmptyMask} ghost suppression, RD-edge {@code DERIVED}
 * Clip-Derived Child synthesis, forced {@code FAILED_CAPACITY} 0-B rollback, and tier-bit hygiene.
 */
final class NestedMonotoneControlPlaneTest {

    /** Deterministic pure-JDK in-memory HorizonArenaPort with N+3 quarantine and optional capacity injection. */
    static final class TestArenaPort implements HorizonArenaPort {
        final int capacitySlots;
        final Map<Long, Boolean> residentActiveByKey = new HashMap<>(); // true = ACTIVE, false = DORMANT_HIDDEN
        final Deque<long[]> quarantine = new ArrayDeque<>(); // [retireFrame, key]
        long lastFrame;
        long worldEpoch;
        boolean failNextUploadCapacity;
        int totalUploadCount;
        int totalCoarsenUploadCount;

        TestArenaPort(int capacitySlots) {
            this.capacitySlots = capacitySlots;
        }

        @Override
        public ApplyResult applyDelta(CutSetDelta delta) {
            int uploaded = 0;
            int hidden = 0;
            int unhidden = 0;
            int retired = 0;
            int failed = 0;
            for (long k : delta.unhideKeys()) {
                if (residentActiveByKey.containsKey(k)) {
                    residentActiveByKey.put(k, Boolean.TRUE);
                    unhidden++;
                }
            }
            for (long k : delta.retireKeys()) {
                if (residentActiveByKey.remove(k) != null) {
                    quarantine.addLast(new long[]{delta.frameIndex() + 3L, k});
                    retired++;
                }
            }
            boolean isCoarsenOnly = delta.unhideCount() > 0 && delta.uploads().isEmpty();
            for (UploadTicket ticket : delta.uploads()) {
                long k = ticket.tieredNodeKey();
                boolean replaces = ticket.replacesExistingSlot() && residentActiveByKey.containsKey(k);
                int totalOccupied = residentActiveByKey.size() + quarantine.size();
                if (failNextUploadCapacity || (!replaces && totalOccupied >= capacitySlots)) {
                    failed++;
                    continue;
                }
                residentActiveByKey.put(k, Boolean.TRUE);
                uploaded++;
                totalUploadCount++;
                if (isCoarsenOnly) {
                    totalCoarsenUploadCount++;
                }
            }
            for (long k : delta.hideKeys()) {
                if (residentActiveByKey.containsKey(k)) {
                    residentActiveByKey.put(k, Boolean.FALSE);
                    hidden++;
                }
            }
            failNextUploadCapacity = false;
            return new ApplyResult(uploaded, hidden, unhidden, retired, failed);
        }

        @Override
        public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
            lastFrame = frameIndex;
            int res = residentActiveByKey.size() + quarantine.size();
            return new ArenaPressureSnapshot(
                    frameIndex,
                    res * 64L, capacitySlots * 64L,
                    res * 8L, capacitySlots * 8L,
                    res, capacitySlots,
                    res / 2, capacitySlots,
                    res / 4, capacitySlots,
                    0L, 0L, 0,
                    quarantine.size(),
                    1.5);
        }

        @Override
        public int drainQuarantine(long completedFrameIndex) {
            int freed = 0;
            while (!quarantine.isEmpty() && quarantine.peekFirst()[0] <= completedFrameIndex) {
                quarantine.removeFirst();
                freed++;
            }
            return freed;
        }

        @Override
        public void resetForEpoch(long newWorldEpoch) {
            this.worldEpoch = newWorldEpoch;
            residentActiveByKey.clear();
            quarantine.clear();
        }
    }

    /** Synthetic data source asserting every queried key is strictly tier-stripped canonical 55-bit. */
    static final class StrictCanonicalDataSource implements PyramidDataSource {
        final Set<Long> nativeL1_1m = new HashSet<>();
        final Set<Long> nativeL1_2m = new HashSet<>();
        final Set<Long> missingNativeL1 = new HashSet<>();
        final Map<Long, VclodV5Codec.PageNodeEntry> parentEntries = new HashMap<>();
        int unstrippedQueryCount;
        int surfaceSecY = 4;

        private void assertStripped(long key) {
            if (PackedNodeKey.tier(key) != 0) {
                unstrippedQueryCount++;
            }
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            assertStripped(canonicalNodeKey);
            if (!hasNonEmptyTerrainInBounds(canonicalNodeKey)) {
                return false;
            }
            if (tier == ResidencyTier.SUPER) {
                return true;
            }
            if (tier == ResidencyTier.L1_1M) {
                return nativeL1_1m.contains(canonicalNodeKey);
            }
            if (tier == ResidencyTier.L1_2M) {
                return !missingNativeL1.contains(canonicalNodeKey)
                        && (nativeL1_2m.isEmpty() || nativeL1_2m.contains(canonicalNodeKey));
            }
            return false;
        }

        @Override
        public int deltaXzU8(long canonicalNodeKey) {
            assertStripped(canonicalNodeKey);
            return 8;
        }

        @Override
        public int deltaYU8(long canonicalNodeKey) {
            assertStripped(canonicalNodeKey);
            return 8;
        }

        @Override
        public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
            assertStripped(canonicalNodeKey);
            return 48;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            assertStripped(canonicalNodeKey);
            return 4;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            assertStripped(canonicalParentKey);
            return parentEntries.computeIfAbsent(canonicalParentKey, k -> {
                int shift = PackedNodeKey.nodeShift(k);
                int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
                int w1 = QuadData.packWord1Raw(12, false, false, 6, 0, 1);
                return new VclodV5Codec.PageNodeEntry(
                        k, (byte) Math.max(2, shift), (byte) 0x0F, (byte) 0xF0, (short) 0x7FFF,
                        (short) (surfaceSecY * 16), (short) (surfaceSecY * 16 + 16),
                        new int[]{w0, w1}, new int[0], new int[]{0xFF55AA33},
                        new byte[0], false, 8, 8);
            });
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            assertStripped(canonicalNodeKey);
            int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
            int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
            return surfaceSecY >= sy0 && surfaceSecY < sy1;
        }
    }

    @Test
    void columnEmptyMaskTableSupportsMoreThan64VerticalSections() {
        ColumnEmptyMaskTable table = new ColumnEmptyMaskTable();
        int minSecY = -32;
        long[] known = {0xFFFF_FFFF_FFFF_FFFFL, 0x0000_0000_0000_00FFL}; // 72 vertical sections
        long[] empty = {1L << 4, 1L << 6}; // sy = -28 and sy = 38 are CPU-empty
        table.setColumnMasks(3, -5, minSecY, known, empty);

        assertTrue(table.isColumnLiveLoaded(3, -5));
        assertTrue(table.isL0Known(3, -28, -5));
        assertTrue(table.isL0Empty(3, -28, -5));
        assertFalse(table.isL0Occupied(3, -28, -5));

        assertTrue(table.isL0Known(3, 38, -5));
        assertTrue(table.isL0Empty(3, 38, -5));
        assertFalse(table.isL0Occupied(3, 38, -5));

        assertTrue(table.isL0Known(3, 37, -5));
        assertFalse(table.isL0Empty(3, 37, -5));
        assertTrue(table.isL0Occupied(3, 37, -5));

        assertFalse(table.isL0Known(3, 40, -5));
    }

    @Test
    void nestedMonotoneRefineCoarsenIsZeroByteAndSuppressesL0AndEmptyMask() {
        TestArenaPort arena = new TestArenaPort(4096);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        StrictCanonicalDataSource data = new StrictCanonicalDataSource();
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // Start camera near (8, 72, 8) with RD = 2, horizon = 16c, maxLod = 2 (64m roots) for crisp verification.
        LodDesiredField.CameraFieldInput nearCam = new LodDesiredField.CameraFieldInput(
                8.0, 72.0, 8.0, 1.0, 0.0, 0.0,
                70.0f, 70.0f, 1440, 1.5f, 2, 16, false, 1.0f, 12.0f, 2, 4, 4, true);

        // Mark section (0, 4, 0) as live L0 occupied and (1, 4, 0) as mined/demolished L0 CPU-empty.
        l0Mask.setSectionState(0, 4, 0, true, false);
        l0Mask.setSectionState(1, 4, 0, true, true);
        // Mark section (2, 4, 0) as lacking native L1_2M -> must trigger DERIVED Clip-Derived Child!
        long derivedSecKey = PackedNodeKey.packLod0(2, 4, 0);
        data.missingNativeL1.add(derivedSecKey);
        // Mark section (3, 4, 0) as having native L1_1M!
        long fineSecKey = PackedNodeKey.packLod0(3, 4, 0);
        data.nativeL1_1m.add(fineSecKey);

        int totalDerivedSynthesized = 0;
        for (long f = 1; f <= 20; f++) {
            NestedMonotoneResidencyController.StepResult step = controller.stepFrame(f, nearCam, l0Mask, data);
            totalDerivedSynthesized += step.derivedChildrenSynthesized();
            PyramidResidencyCache.InvariantAudit audit = controller.cache().auditInvariants(l0Mask, data);
            assertTrue(audit.isClean(), "Frame " + f + " violated monotone invariants: " + audit);
        }

        assertEquals(0, data.unstrippedQueryCount, "All disk/data lookups must strip PackedNodeKey tier bits [56:55]");
        assertTrue(totalDerivedSynthesized > 0, "Missing non-L0 sibling at RD edge must synthesize DERIVED child");
        assertTrue(controller.cache().isDerivedChild(PackedNodeKey.withTier(derivedSecKey, ResidencyTier.L1_2M)),
                "Synthesized sibling must be flagged derivedChild=true in PyramidResidencyCache");
        assertFalse(controller.cache().collectPersistableCanonicalKeys().contains(derivedSecKey),
                "DERIVED child must NEVER appear in persistable disk keys");

        // Verify L0 occupied (0,4,0) and mined L0 empty (1,4,0) have ZERO active horizon nodes!
        assertTrue(controller.cache().inspectActiveNodesInColumn(0, 0).isEmpty(),
                "L0_LIVE occupied column must suppress underlying L1/SUPER proxies");
        assertTrue(controller.cache().inspectActiveNodesInColumn(1, 0).isEmpty(),
                "Mined l0CpuEmptyMask section must suppress underlying L1/SUPER proxies (0 ghost buildings)");

        // Verify parent LOD 2 (0,0,1) stayed DORMANT_HIDDEN in arena while children are active!
        long parentLod2 = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 0, 1), ResidencyTier.SUPER);
        PyramidResidencyCache.NodeSnapshot parentSnap = controller.cache().inspectNode(parentLod2);
        assertEquals(PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, parentSnap.state(),
                "Parent must stay resident DORMANT_HIDDEN while children are active");

        // Now move camera far away (850 m > r1=685.5 m, inside 64c=1024 m horizon) and clear L0 so coarsening occurs with 0 B upload!
        l0Mask.clear();
        LodDesiredField.CameraFieldInput farCam = new LodDesiredField.CameraFieldInput(
                850.0, 72.0, 8.0, 1.0, 0.0, 0.0,
                70.0f, 70.0f, 1440, 1.5f, 2, 64, false, 1.0f, 12.0f, 2, 4, 4, true);

        boolean observedZeroByteCoarsenUnhide = false;
        for (long f = 21; f <= 30; f++) {
            NestedMonotoneResidencyController.StepResult step = controller.stepFrame(f, farCam, l0Mask, data);
            if (step.emittedDelta().unhideCount() > 0) {
                for (long uk : step.emittedDelta().unhideKeys()) {
                    if (uk == parentLod2) {
                        observedZeroByteCoarsenUnhide = true;
                    }
                }
            }
            PyramidResidencyCache.InvariantAudit audit = controller.cache().auditInvariants(l0Mask, data);
            assertTrue(audit.isClean(), "Coarsen frame " + f + " violated monotone invariants: " + audit);
        }
        assertTrue(observedZeroByteCoarsenUnhide, "Coarsening must unhide already-resident parent LOD 2 with 0 B allocation");
        assertEquals(PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().inspectNode(parentLod2).state());

        // Verify forced FAILED_CAPACITY during refinement executes clean 0-B rollback leaving 0 holes / 0 overlaps.
        arena.failNextUploadCapacity = true;
        NestedMonotoneResidencyController.StepResult failedStep = controller.stepFrame(31L, nearCam, l0Mask, data);
        PyramidResidencyCache.InvariantAudit postFailAudit = controller.cache().auditInvariants(l0Mask, data);
        assertTrue(postFailAudit.isClean(), "Forced FAILED_CAPACITY must leave 0 holes and 0 overlaps: " + postFailAudit);
        assertTrue(failedStep.capacityRollbackExecuted() || failedStep.applyResult().failedCapacityCount() == 0);

        // Verify streaming freeze pauses mutations cleanly.
        controller.setStreamingFrozen(true);
        NestedMonotoneResidencyController.StepResult frozenStep = controller.stepFrame(32L, nearCam, l0Mask, data);
        assertTrue(frozenStep.emittedDelta().isEmpty(), "Frozen controller must emit empty CutSetDelta");
    }
}
