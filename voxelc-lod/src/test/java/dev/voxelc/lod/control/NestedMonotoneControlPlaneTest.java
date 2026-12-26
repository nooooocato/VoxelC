package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

/**
 * Red-first L0 integration tests for {@link NestedMonotoneResidencyController}, {@link
 * PyramidResidencyCache}, {@link CutSetMaskSolver}, and {@link ColumnEmptyMaskTable}: 1-slice
 * nested monotone parent retention, 0 B coarsening, {@code L0 > L1f(1m) > L1(2m)} precedence,
 * {@code 64b+} {@code l0CpuEmptyMask} ghost suppression, RD-edge {@code DERIVED} Clip-Derived Child
 * synthesis, forced {@code FAILED_CAPACITY} 0-B rollback, and tier-bit hygiene.
 */
final class NestedMonotoneControlPlaneTest {

    /**
     * Deterministic pure-JDK in-memory HorizonArenaPort with N+3 quarantine and optional capacity
     * injection.
     */
    static final class TestArenaPort implements HorizonArenaPort {
        final int capacitySlots;
        final Map<Long, Boolean> residentActiveByKey =
                new HashMap<>(); // true = ACTIVE, false = DORMANT_HIDDEN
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
                    quarantine.addLast(new long[] {delta.frameIndex() + 3L, k});
                    retired++;
                }
            }
            boolean isCoarsenOnly = delta.unhideCount() > 0 && delta.uploads().isEmpty();
            for (UploadTicket ticket : delta.uploads()) {
                long k = ticket.tieredNodeKey();
                boolean replaces =
                        ticket.replacesExistingSlot() && residentActiveByKey.containsKey(k);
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
                    res * 64L,
                    capacitySlots * 64L,
                    res * 8L,
                    capacitySlots * 8L,
                    res,
                    capacitySlots,
                    res / 2,
                    capacitySlots,
                    res / 4,
                    capacitySlots,
                    0L,
                    0L,
                    0,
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

    /**
     * Synthetic data source asserting every queried key is strictly tier-stripped canonical 55-bit.
     */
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
            return parentEntries.computeIfAbsent(
                    canonicalParentKey,
                    k -> {
                        int shift = PackedNodeKey.nodeShift(k);
                        int w0 =
                                QuadData.packWord0Raw(
                                        0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
                        int w1 = QuadData.packWord1Raw(12, false, false, 6, 0, 1);
                        return new VclodV5Codec.PageNodeEntry(
                                k,
                                (byte) Math.max(2, shift),
                                (byte) 0x0F,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) (surfaceSecY * 16),
                                (short) (surfaceSecY * 16 + 16),
                                new int[] {w0, w1},
                                new int[0],
                                new int[] {0xFF55AA33},
                                new byte[0],
                                false,
                                8,
                                8);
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

        // Start camera near (8, 72, 8) with RD = 2, horizon = 16c, maxLod = 2 (64m roots) for crisp
        // verification.
        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 1.5f, 2, 16, false, 1.0f,
                        12.0f, 2, 4, 4, true);

        // Mark section (0, 4, 0) as live L0 occupied and (1, 4, 0) as mined/demolished L0
        // CPU-empty.
        l0Mask.setSectionState(0, 4, 0, true, false);
        l0Mask.setSectionState(1, 4, 0, true, true);
        // Mark section (2, 4, 0) as lacking native L1_2M -> must trigger DERIVED Clip-Derived
        // Child!
        long derivedSecKey = PackedNodeKey.packLod0(2, 4, 0);
        data.missingNativeL1.add(derivedSecKey);
        // Mark section (3, 4, 0) as having native L1_1M!
        long fineSecKey = PackedNodeKey.packLod0(3, 4, 0);
        data.nativeL1_1m.add(fineSecKey);

        int totalDerivedSynthesized = 0;
        for (long f = 1; f <= 20; f++) {
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(f, nearCam, l0Mask, data);
            totalDerivedSynthesized += step.derivedChildrenSynthesized();
            PyramidResidencyCache.InvariantAudit audit =
                    controller.cache().auditInvariants(l0Mask, data);
            assertTrue(audit.isClean(), "Frame " + f + " violated monotone invariants: " + audit);
        }

        assertEquals(
                0,
                data.unstrippedQueryCount,
                "All disk/data lookups must strip PackedNodeKey tier bits [56:55]");
        assertTrue(
                totalDerivedSynthesized > 0,
                "Missing non-L0 sibling at RD edge must synthesize DERIVED child");
        assertTrue(
                controller
                        .cache()
                        .isDerivedChild(PackedNodeKey.withTier(derivedSecKey, ResidencyTier.L1_2M)),
                "Synthesized sibling must be flagged derivedChild=true in PyramidResidencyCache");
        assertFalse(
                controller.cache().collectPersistableCanonicalKeys().contains(derivedSecKey),
                "DERIVED child must NEVER appear in persistable disk keys");

        // Verify L0 occupied (0,4,0) and mined L0 empty (1,4,0) have ZERO active horizon nodes!
        assertTrue(
                controller.cache().inspectActiveNodesInColumn(0, 0).isEmpty(),
                "L0_LIVE occupied column must suppress underlying L1/SUPER proxies");
        assertTrue(
                controller.cache().inspectActiveNodesInColumn(1, 0).isEmpty(),
                "Mined l0CpuEmptyMask section must suppress underlying L1/SUPER proxies (0 ghost buildings)");

        // Verify parent LOD 2 (0,0,1) stayed DORMANT_HIDDEN in arena while children are active!
        long parentLod2 =
                PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 0, 1), ResidencyTier.SUPER);
        PyramidResidencyCache.NodeSnapshot parentSnap = controller.cache().inspectNode(parentLod2);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                parentSnap.state(),
                "Parent must stay resident DORMANT_HIDDEN while children are active");

        // Now move camera far away (850 m > r1=685.5 m, inside 64c=1024 m horizon) and clear L0 so
        // coarsening occurs with 0 B upload!
        l0Mask.clear();
        LodDesiredField.CameraFieldInput farCam =
                new LodDesiredField.CameraFieldInput(
                        850.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1440, 1.5f, 2, 64, false,
                        1.0f, 12.0f, 2, 4, 4, true);

        boolean observedZeroByteCoarsenUnhide = false;
        for (long f = 21; f <= 30; f++) {
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(f, farCam, l0Mask, data);
            if (step.emittedDelta().unhideCount() > 0) {
                for (long uk : step.emittedDelta().unhideKeys()) {
                    if (uk == parentLod2) {
                        observedZeroByteCoarsenUnhide = true;
                    }
                }
            }
            PyramidResidencyCache.InvariantAudit audit =
                    controller.cache().auditInvariants(l0Mask, data);
            assertTrue(
                    audit.isClean(),
                    "Coarsen frame " + f + " violated monotone invariants: " + audit);
        }
        assertTrue(
                observedZeroByteCoarsenUnhide,
                "Coarsening must unhide already-resident parent LOD 2 with 0 B allocation");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().inspectNode(parentLod2).state());

        // Verify forced FAILED_CAPACITY during refinement executes clean 0-B rollback leaving 0
        // holes / 0 overlaps.
        arena.failNextUploadCapacity = true;
        NestedMonotoneResidencyController.StepResult failedStep =
                controller.stepFrame(31L, nearCam, l0Mask, data);
        PyramidResidencyCache.InvariantAudit postFailAudit =
                controller.cache().auditInvariants(l0Mask, data);
        assertTrue(
                postFailAudit.isClean(),
                "Forced FAILED_CAPACITY must leave 0 holes and 0 overlaps: " + postFailAudit);
        assertTrue(
                failedStep.capacityRollbackExecuted()
                        || failedStep.applyResult().failedCapacityCount() == 0);

        // Verify streaming freeze pauses mutations cleanly.
        controller.setStreamingFrozen(true);
        NestedMonotoneResidencyController.StepResult frozenStep =
                controller.stepFrame(32L, nearCam, l0Mask, data);
        assertTrue(
                frozenStep.emittedDelta().isEmpty(),
                "Frozen controller must emit empty CutSetDelta");
    }

    @Test
    void straddlingLod4RootExceeding256SubSectionsConvergesWithoutStarvation() {
        TestArenaPort arena = new TestArenaPort(8192);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        // Two vertical terrain layers (sy=4 and sy=5) inside a single 16x16 L4 root [0..15, 0..15]
        // -> 512 L1 sections!
        PyramidDataSource multiLayerData =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        int ox = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int oy = PackedNodeKey.originSectionY(canonicalNodeKey);
                        int oz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        int ext = PackedNodeKey.extentSections(canonicalNodeKey);
                        if (ox < 0 || ox >= 16 || oz < 0 || oz >= 16) {
                            return false;
                        }
                        if (oy > 5 || oy + ext <= 4) {
                            return false;
                        }
                        return shift == 0
                                ? tier == ResidencyTier.L1_2M
                                : tier == ResidencyTier.SUPER;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return hasNodeData(
                                canonicalNodeKey,
                                PackedNodeKey.nodeShift(canonicalNodeKey) == 0
                                        ? ResidencyTier.L1_2M
                                        : ResidencyTier.SUPER);
                    }
                };

        // Mark ONLY the inner 4x4 corner [0..3, 0..3] as live L0 (leaving 240*2 = 480 > 256 non-L0
        // sections in root4!)
        // Wait: to force ALL 4x4 shift=2 tiles to straddle L0 so bootstrap emits > 256 subUploads,
        // put 1 L0 column in each 4x4 tile!
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        for (int tx = 0; tx < 16; tx += 4) {
            for (int tz = 0; tz < 16; tz += 4) {
                l0Mask.setSectionState(tx, 4, tz, true, false);
                l0Mask.setSectionState(tx, 5, tz, true, false);
            }
        }
        // 16 straddling shift=2 tiles * 15 non-L0 columns * 2 layers = 480 leaf uploads (> 256
        // cap!).
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 4, 32, false, 1.0f,
                        12.0f, 4, 0, 15, false);

        for (long f = 1; f <= 8; f++) {
            controller.stepFrame(f, cam, l0Mask, multiLayerData);
        }
        assertFalse(
                controller.cache().inspectActiveNodesInColumn(1, 0).isEmpty(),
                "Straddling L4 root with >256 sub-sections must bootstrap cleanly without permanent starvation");
        assertFalse(
                controller.cache().inspectActiveNodesInColumn(15, 15).isEmpty(),
                "Far corner of straddling L4 root must also be covered");
    }

    @Test
    void fallbackNoParentLod1RespectsPerChunkRadiusRetiresOnTeleportAndHandsOffToReadyRoot4() {
        TestArenaPort arena = new TestArenaPort(4096);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        final boolean[] root4Ready = {false};

        // L1 exists in RAM at (16, 4, 0) [dist ~ 256m] and (31, 4, 0) [dist ~ 496m >
        // r1Blocks=342m], both inside root4 [16..31, 0..15]!
        long nearL1 = PackedNodeKey.packLod0(16, 4, 0);
        long farL1 = PackedNodeKey.packLod0(31, 4, 0);
        long root4 = PackedNodeKey.fromSection(4, 16, 4, 0);
        PyramidDataSource data =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        if (tier == ResidencyTier.L1_2M) {
                            return c == nearL1 || c == farL1;
                        }
                        return root4Ready[0] && tier == ResidencyTier.SUPER && c == root4;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        if (PackedNodeKey.nodeShift(c) == 0) {
                            return c == nearL1 || c == farL1;
                        }
                        return root4Ready[0] && c == root4;
                    }
                };

        // At 720p, 70 deg, errPx=1.5 -> r1Blocks ~ 342.7 m: nearL1 (~248m) <= r1, farL1 (~488m) >
        // r1!
        LodDesiredField.CameraFieldInput originCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 4, 48, false, 1.0f,
                        12.0f, 4, 0, 15, false);
        ColumnEmptyMaskTable emptyL0 = new ColumnEmptyMaskTable();

        for (long f = 1; f <= 4; f++) {
            controller.stepFrame(f, originCam, emptyL0, data);
        }
        assertFalse(
                controller.cache().inspectActiveNodesInColumn(16, 0).isEmpty(),
                "Near RAM-only fallback L1 inside r1Blocks must be admitted");
        assertTrue(
                controller.cache().inspectActiveNodesInColumn(31, 0).isEmpty(),
                "Far chunk (488m > r1Blocks=342m) inside same L4 block must NOT be admitted as fallback L1");

        // 1. Teleport 450 m away (still inside 64c=1024m horizon, un-rolled root4Ready==false, VRAM
        // < 0.75):
        // un-rolled fallback L1 MUST survive past r1Blocks + 24m to avoid rifts in unbaked flight!
        LodDesiredField.CameraFieldInput midTeleportCam =
                new LodDesiredField.CameraFieldInput(
                        -450.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 4, 64, false,
                        1.0f, 12.0f, 4, 0, 15, false);
        for (long f = 5; f <= 8; f++) {
            controller.stepFrame(f, midTeleportCam, emptyL0, data);
        }
        assertFalse(
                controller.cache().inspectActiveNodesInColumn(16, 0).isEmpty(),
                "Un-rolled NO_PARENT fallback L1 must survive past r1Blocks + 24m while inside horizon and VRAM < 75%");

        // 1b. Teleport past evictHorizon (> 64c * 16 + 32m = 1056m): fallback L1 retires cleanly!
        LodDesiredField.CameraFieldInput outOfHorizonCam =
                new LodDesiredField.CameraFieldInput(
                        -1200.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 4, 64, false,
                        1.0f, 12.0f, 4, 0, 15, false);
        for (long f = 9; f <= 12; f++) {
            controller.stepFrame(f, outOfHorizonCam, emptyL0, data);
        }
        assertTrue(
                controller.cache().inspectActiveNodesInColumn(16, 0).isEmpty(),
                "NO_PARENT fallback L1 must retire once camera teleports past evictHorizon");

        // 2. Return to origin (fallback L1 re-admitted), then root4 becomes ready on disk -> root4
        // cleanly takes over!
        for (long f = 13; f <= 16; f++) {
            controller.stepFrame(f, originCam, emptyL0, data);
        }
        assertFalse(controller.cache().inspectActiveNodesInColumn(16, 0).isEmpty());
        root4Ready[0] = true;
        for (long f = 17; f <= 22; f++) {
            controller.stepFrame(f, originCam, emptyL0, data);
        }
        long root4Tiered = PackedNodeKey.withTier(root4, ResidencyTier.SUPER);
        assertTrue(
                controller.cache().isResident(root4Tiered),
                "Once L4 super-node becomes ready, it must cleanly take over from NO_PARENT fallback L1");
    }

    @Test
    void multiVerticalSliceColumnTransitionsAtomicallyInLockstepUnderTightBudget() {
        TestArenaPort arena = new TestArenaPort(4096);
        // Tight budget: 18 slots/frame — enough for ONE shift=2 slice (16 children) but NOT BOTH
        // (32 children)!
        // Atomic column-grouped refine must NEVER split only sy=0..3 while leaving sy=4..7 at L2!
        DualWatermarkPressureController.ControlConfig tight =
                new DualWatermarkPressureController.ControlConfig(
                        0.85, 0.75, 0.85, 0.78, 0.72, 3, 18, 1, 1.0);
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(arena, tight);

        // Two stacked shift=2 nodes in column (nx=1, nz=0): ny=0 (sy=0..3, terrain at sy=2) & ny=1
        // (sy=4..7, terrain at sy=5)
        long s2Low = PackedNodeKey.pack(2, 1, 0, 0);
        long s2High = PackedNodeKey.pack(2, 1, 0, 1);
        PyramidDataSource stackedData =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        int shift = PackedNodeKey.nodeShift(c);
                        int ox = PackedNodeKey.originSectionX(c);
                        int oy = PackedNodeKey.originSectionY(c);
                        int oz = PackedNodeKey.originSectionZ(c);
                        if (shift == 2) {
                            return tier == ResidencyTier.SUPER && (c == s2Low || c == s2High);
                        }
                        if (shift == 0) {
                            return tier == ResidencyTier.L1_2M
                                    && ox >= 4
                                    && ox < 8
                                    && oz >= 0
                                    && oz < 4
                                    && (oy == 2 || oy == 5);
                        }
                        return false;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return hasNodeData(
                                canonicalNodeKey,
                                PackedNodeKey.nodeShift(canonicalNodeKey) == 0
                                        ? ResidencyTier.L1_2M
                                        : ResidencyTier.SUPER);
                    }
                };

        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 2, 32, false, 1.0f,
                        12.0f, 2, 0, 7, false);
        ColumnEmptyMaskTable emptyL0 = new ColumnEmptyMaskTable();

        // Refine both vertical slices under tight 18-slot budget: EVERY single frame must have 0
        // mixed-LOD columns!
        for (long f = 1; f <= 10; f++) {
            controller.stepFrame(f, nearCam, emptyL0, stackedData);
            assertZeroMixedMacroColumns(controller.cache(), "Refine frame " + f);
        }
        List<PyramidResidencyCache.NodeSnapshot> activeAt40 =
                controller.cache().inspectActiveNodesInColumn(4, 0);
        assertEquals(
                2,
                activeAt40.size(),
                "Both vertical slices (sy=2 and sy=5) must refine to active L1");
        for (PyramidResidencyCache.NodeSnapshot sn : activeAt40) {
            assertEquals(1, sn.lodLevel(), "Both slices must be at LOD 1");
        }

        // Now coarsen under tight maxCoarsenOperationsPerFrame=1: both slices MUST coarsen in
        // lockstep!
        LodDesiredField.CameraFieldInput farCam =
                new LodDesiredField.CameraFieldInput(
                        500.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 2, 64, false,
                        1.0f, 12.0f, 2, 0, 7, false);
        for (long f = 11; f <= 20; f++) {
            controller.stepFrame(f, farCam, emptyL0, stackedData);
            assertZeroMixedMacroColumns(controller.cache(), "Coarsen frame " + f);
        }
        List<PyramidResidencyCache.NodeSnapshot> coarsened =
                controller.cache().inspectActiveNodesInColumn(4, 0);
        assertEquals(2, coarsened.size());
        for (PyramidResidencyCache.NodeSnapshot sn : coarsened) {
            assertEquals(
                    2, sn.lodLevel(), "Both vertical slices must coarsen back to LOD 2 together");
        }
    }

    @Test
    void cliffBoostedLod2RespectsFarChildOuterBoundAndPrunedStaleL0UnblocksTeleportCoarsen() {
        TestArenaPort arena = new TestArenaPort(4096);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);

        // L2 node at (2, nx=4, nz=5, ny=1) -> sx=16..19 [256..320m], sz=20..23 [320..384m].
        // From (0.5, 0.5) at 720p/70deg/eps=1.5: r1=342.75m, r1*1.25=428.44m, auditor
        // outerBound=468.44m.
        // L2 near corner = 409.1m (<= 428.44m with max cliff delta), yet its far L1 corner (19, 23)
        // is at 476.6m!
        long edgeL2 = PackedNodeKey.pack(2, 4, 5, 1);
        PyramidDataSource cliffData =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        int shift = PackedNodeKey.nodeShift(c);
                        int ox = PackedNodeKey.originSectionX(c);
                        int oy = PackedNodeKey.originSectionY(c);
                        int oz = PackedNodeKey.originSectionZ(c);
                        if (shift == 2) {
                            return tier == ResidencyTier.SUPER && c == edgeL2;
                        }
                        if (shift == 0) {
                            return tier == ResidencyTier.L1_2M
                                    && ox >= 16
                                    && ox < 20
                                    && oz >= 20
                                    && oz < 24
                                    && oy == 4;
                        }
                        return false;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 255;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 255;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return hasNodeData(
                                canonicalNodeKey,
                                PackedNodeKey.nodeShift(canonicalNodeKey) == 0
                                        ? ResidencyTier.L1_2M
                                        : ResidencyTier.SUPER);
                    }
                };

        LodDesiredField.CameraFieldInput overlookCam =
                new LodDesiredField.CameraFieldInput(
                        0.5, 135.0, 0.5, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 12, 48, false,
                        1.0f, 12.0f, 2, 4, 7, false);
        LodDesiredField.BaselineRingRadii radii =
                LodDesiredField.solveBaselineRingRadii(overlookCam);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // 1. Stationary at overlook: L2 at 409.1m must NOT refine into L1 children exceeding
        // r1*1.25 + 40m!
        for (long f = 1; f <= 8; f++) {
            controller.stepFrame(f, overlookCam, l0Mask, cliffData);
        }
        for (PyramidResidencyCache.NodeSnapshot sn : controller.cache().inspectAllResidentNodes()) {
            if (sn.state() == PyramidResidencyCache.NodeResidencyState.ACTIVE
                    && sn.lodLevel() == 1) {
                double dx =
                        Math.max(
                                0.0,
                                PackedNodeKey.originSectionX(sn.canonicalSpatialKey()) * 16.0
                                        - 0.5);
                double dz =
                        Math.max(
                                0.0,
                                PackedNodeKey.originSectionZ(sn.canonicalSpatialKey()) * 16.0
                                        - 0.5);
                assertTrue(
                        Math.hypot(dx, dz) <= radii.r1Blocks() * 1.25 + 40.0,
                        "Active L1 child must never exceed LodIntegrityAuditor outerBound");
            }
        }

        // 2. Move closer (near corner 250m) so L2 refines to L1 while a column inside L2 is live
        // L0;
        // then teleport away (cheb=27) and prune stale L0 outside RD+2: L2 MUST coarsen back
        // immediately!
        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        100.0, 135.0, 140.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 12, 48, false,
                        1.0f, 12.0f, 2, 4, 7, false);
        l0Mask.setSectionState(16, 4, 20, true, false);
        for (long f = 9; f <= 16; f++) {
            controller.stepFrame(f, nearCam, l0Mask, cliffData);
        }
        assertTrue(
                controller.cache().telemetrySnapshot().activeNodeCount() >= 15,
                "Near camera must split L2 into L1 children");

        LodDesiredField.CameraFieldInput farCam =
                new LodDesiredField.CameraFieldInput(
                        -95.0, 54.0, -135.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 12, 64, false,
                        1.0f, 12.0f, 2, 4, 7, false);
        int pruned =
                l0Mask.pruneOutsideChebyshev(Math.floorDiv(-95, 16), Math.floorDiv(-135, 16), 14);
        assertEquals(1, pruned, "Stale L0 column at cheb=29 must be pruned outside RD+2");
        for (long f = 17; f <= 22; f++) {
            controller.stepFrame(f, farCam, l0Mask, cliffData);
        }
        long edgeL2Tiered = PackedNodeKey.withTier(edgeL2, ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(edgeL2Tiered).state,
                "After pruning stale L0 past RD+2, far L2 must coarsen cleanly (0 stranded L1 ringMismatch)");
    }

    @Test
    void freshlyBakedRamLod1UnderAlreadySplitParentBackfillsImmediatelyOnDataRevisionBump() {
        TestArenaPort arena = new TestArenaPort(4096);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);

        // Reproduce cliffRims (11, -11) / (10, -12): L2 (8..11, 4..7, -12..-9) splits into L1 while
        // (11, 4, -11) has NOT been baked yet (hadL0SkippedChild == false!). Later (11, 4, -11)
        // gets
        // baked into RAM L1 and dataRevision() increments -> MUST backfill immediately (0
        // missingCols)!
        long l2 = PackedNodeKey.fromSection(2, 8, 4, -12);
        long initialL1 = PackedNodeKey.packLod0(9, 4, -11);
        long lateBakedL1 = PackedNodeKey.packLod0(11, 4, -11);
        boolean[] lateBakedPresent = {false};
        long[] dataRev = {1L};

        PyramidDataSource evolvingData =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        if (c == l2 && tier == ResidencyTier.SUPER) {
                            return true;
                        }
                        if (c == initialL1 && tier == ResidencyTier.L1_2M) {
                            return true;
                        }
                        return lateBakedPresent[0]
                                && c == lateBakedL1
                                && tier == ResidencyTier.L1_2M;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public long dataRevision() {
                        return dataRev[0];
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        return hasNodeData(
                                c,
                                PackedNodeKey.nodeShift(c) == 0
                                        ? ResidencyTier.L1_2M
                                        : ResidencyTier.SUPER);
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        0.5, 175.0, 0.5, 0.0, 0.0, -1.0, 70.0f, 70.0f, 720, 1.5f, 12, 32, false,
                        1.0f, 12.0f, 2, 4, 7, false);
        ColumnEmptyMaskTable emptyL0 = new ColumnEmptyMaskTable();

        // Phase 1: L2 admits and refines to initialL1 (hadL0SkippedChild == false!).
        for (long f = 1; f <= 6; f++) {
            controller.stepFrame(f, cam, emptyL0, evolvingData);
        }
        assertTrue(
                controller
                        .cache()
                        .isResident(PackedNodeKey.withTier(initialL1, ResidencyTier.L1_2M)));
        assertFalse(
                controller
                        .cache()
                        .isResident(PackedNodeKey.withTier(lateBakedL1, ResidencyTier.L1_2M)));

        // Phase 2: (11, 4, -11) is freshly baked into RAM L1 and dataRevision increments.
        lateBakedPresent[0] = true;
        dataRev[0] = 2L;
        for (long f = 7; f <= 10; f++) {
            controller.stepFrame(f, cam, emptyL0, evolvingData);
        }
        long lateTiered = PackedNodeKey.withTier(lateBakedL1, ResidencyTier.L1_2M);
        assertTrue(
                controller.cache().isResident(lateTiered),
                "Freshly baked RAM L1 under already-split L2 must backfill immediately on dataRevision bump");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(lateTiered).state);
    }

    @Test
    void demolishedEmptyUpperLod2HidesCleanlyDuringColumnRefinementWithoutMixedLod() {
        TestArenaPort arena = new TestArenaPort(4096);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);

        // Reproduce Lane 4 (sx=12, sy=16, sz=12) demolished stone room:
        // Lower L2 (ny=0) has native L1 children; upper L2 (ny=4, sy=16..19) was rolled up before
        // demolition
        // and now has 0 non-empty L1 children. When refining, lower L2 refines to L1 AND empty
        // upper L2 hides
        // as DORMANT_HIDDEN (without re-admission bang-bang or mixed-LOD column)!
        long lowerL2 = PackedNodeKey.pack(2, 3, 3, 0);
        long upperL2 = PackedNodeKey.pack(2, 3, 3, 4);
        long lowerL1 = PackedNodeKey.packLod0(12, 0, 12);
        PyramidDataSource data =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        if ((c == lowerL2 || c == upperL2) && tier == ResidencyTier.SUPER) {
                            return true;
                        }
                        return c == lowerL1 && tier == ResidencyTier.L1_2M;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        return hasNodeData(
                                c,
                                PackedNodeKey.nodeShift(c) == 0
                                        ? ResidencyTier.L1_2M
                                        : ResidencyTier.SUPER);
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        0.5, 135.0, 0.5, 1.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 12, 32, false,
                        1.0f, 12.0f, 2, 0, 19, false);
        ColumnEmptyMaskTable emptyL0 = new ColumnEmptyMaskTable();

        for (long f = 1; f <= 8; f++) {
            controller.stepFrame(f, cam, emptyL0, data);
            assertZeroMixedMacroColumns(controller.cache(), "Demolished upper L2 frame " + f);
            assertTrue(
                    controller.cache().auditInvariants(emptyL0, data).isClean(),
                    "Invariants must remain clean at frame " + f);
        }
        assertTrue(
                controller
                        .cache()
                        .isResident(PackedNodeKey.withTier(lowerL1, ResidencyTier.L1_2M)));
        PyramidResidencyCache.NodeEntry upperEntry =
                controller.cache().entry(PackedNodeKey.withTier(upperL2, ResidencyTier.SUPER));
        assertTrue(upperEntry != null);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                upperEntry.state,
                "Empty demolished upper L2 (sy=16) must stay DORMANT_HIDDEN instead of lingering ACTIVE as lod=2 ringMis/mixedCol");
    }

    @Test
    void rerolledSuperNodeRefreshesInPlaceOnDataRevisionAndStructuralRefinesBeatFine1m() {
        TestArenaPort arena = new TestArenaPort(4096);
        DualWatermarkPressureController.ControlConfig tight =
                new DualWatermarkPressureController.ControlConfig(
                        0.85, 0.75, 0.85, 0.78, 0.72, 3, 2, 64, 1.0);
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(arena, tight);

        // 1. Re-rolled partial L2 (quad count grows 200 -> 860 on dataRevision bump) MUST emit a
        // COW
        //    replacesExistingSlot=true upload in place without re-emitting on subsequent frames.
        long farL2 = PackedNodeKey.pack(2, -7, -7, 0); // sx=-28..-25, sz=-28..-25 (~550m > r1=343m)
        long nearL2 = PackedNodeKey.pack(2, 4, 0, 0); // sx=16..19, sz=0..3 (256m <= r1=343m)
        long nearL1 = PackedNodeKey.packLod0(16, 0, 0);
        long closerL1 = PackedNodeKey.packLod0(14, 0, 0); // 224m (closer fine1m candidate)
        long closerL2 = PackedNodeKey.pack(2, 3, 0, 0); // sx=12..15, sz=0..3
        int[] farL2Quads = {200};
        long[] dataRev = {1L};

        PyramidDataSource data =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        if (tier == ResidencyTier.SUPER) {
                            return c == farL2 || c == nearL2 || c == closerL2;
                        }
                        if (tier == ResidencyTier.L1_2M) {
                            return c == nearL1 || c == closerL1;
                        }
                        return tier == ResidencyTier.L1_1M && c == closerL1;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        return (c == farL2 && tier == ResidencyTier.SUPER) ? farL2Quads[0] : 32;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }

                    @Override
                    public long dataRevision() {
                        return dataRev[0];
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        long c = PackedNodeKey.stripTier(canonicalNodeKey);
                        return hasNodeData(
                                c,
                                PackedNodeKey.nodeShift(c) == 0
                                        ? ResidencyTier.L1_2M
                                        : ResidencyTier.SUPER);
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        0.5, 135.0, 0.5, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 12, 64, false,
                        1.0f, 12.0f, 2, 0, 3, true);
        ColumnEmptyMaskTable emptyL0 = new ColumnEmptyMaskTable();

        // Admit roots & closerL2->closerL1 first (budget=2/frame).
        for (long f = 1; f <= 6; f++) {
            controller.stepFrame(f, cam, emptyL0, data);
        }
        // Both nearL2 (structural L2->L1 at 256m) and closerL1 (fine1m upgrade at 224m) are
        // active/eligible:
        // structural L2->L1 MUST commit BEFORE closer fine1m upgrade!
        assertTrue(
                controller.cache().isResident(PackedNodeKey.withTier(nearL1, ResidencyTier.L1_2M)),
                "Mandatory L2->L1 refinement must commit without starvation by closer fine1m upgrades");

        // Now bump farL2 quad count (simulating newly-archived ocean column folded into L2 rollup).
        farL2Quads[0] = 860;
        dataRev[0] = 2L;
        NestedMonotoneResidencyController.StepResult refreshStep =
                controller.stepFrame(7L, cam, emptyL0, data);
        long farL2Tiered = PackedNodeKey.withTier(farL2, ResidencyTier.SUPER);
        boolean sawCowRefresh =
                refreshStep.emittedDelta().uploads().stream()
                        .anyMatch(u ->
                                u.tieredNodeKey() == farL2Tiered
                                        && u.replacesExistingSlot()
                                        && u.estimatedVoxelQuads() == 860);
        assertTrue(
                sawCowRefresh,
                "Re-rolled resident L2 must emit an in-place COW replacement on dataRevision bump");

        // Next frame with unchanged quad count must NOT re-emit COW replacement.
        NestedMonotoneResidencyController.StepResult quietStep =
                controller.stepFrame(8L, cam, emptyL0, data);
        boolean repeatRefresh =
                quietStep.emittedDelta().uploads().stream()
                        .anyMatch(u -> u.tieredNodeKey() == farL2Tiered);
        assertFalse(
                repeatRefresh, "Once refreshed, unchanged resident L2 must not churn COW uploads");
    }

    @Test
    void columnEmptyMaskTableLazyRemoveAndSinglePassPruneMaintainExactBounds() {
        ColumnEmptyMaskTable table = new ColumnEmptyMaskTable();
        for (int cz = -2; cz <= 2; cz++) {
            table.setSectionState(-10, 4, cz, true, false);
            table.setSectionState(10, 4, cz, true, false);
        }
        table.setSectionState(0, 4, 0, true, false);
        assertEquals(-10, table.minL0Cx());
        assertEquals(10, table.maxL0Cx());

        // Remove all trailing-edge cx=-10 columns without eager O(N^2) rescans; getters must
        // tighten lazily.
        for (int cz = -2; cz <= 2; cz++) {
            table.removeColumn(-10, cz);
        }
        assertEquals(0, table.minL0Cx());
        assertEquals(10, table.maxL0Cx());

        // Single-pass pruneOutsideChebyshev drops cx=10 columns and tightens bounds to (0, 0).
        int pruned = table.pruneOutsideChebyshev(0, 0, 4);
        assertEquals(5, pruned);
        assertEquals(0, table.minL0Cx());
        assertEquals(0, table.maxL0Cx());
        assertEquals(0, table.minL0Cz());
        assertEquals(0, table.maxL0Cz());
    }

    private static void assertZeroMixedMacroColumns(PyramidResidencyCache cache, String context) {
        Map<Long, Integer> lodByCol = new HashMap<>();
        for (PyramidResidencyCache.NodeSnapshot sn : cache.inspectAllResidentNodes()) {
            if (sn.state() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            int ox = PackedNodeKey.originSectionX(sn.canonicalSpatialKey());
            int oz = PackedNodeKey.originSectionZ(sn.canonicalSpatialKey());
            int span = 1 << sn.nodeShift();
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    long col = (((long) (ox + dx)) << 32) | ((oz + dz) & 0xFFFF_FFFFL);
                    Integer prev = lodByCol.putIfAbsent(col, sn.lodLevel());
                    assertTrue(
                            prev == null || prev == sn.lodLevel(),
                            context
                                    + ": mixed macro LOD in column ("
                                    + (ox + dx)
                                    + ","
                                    + (oz + dz)
                                    + "): "
                                    + prev
                                    + " vs "
                                    + sn.lodLevel());
                }
            }
        }
    }
}
