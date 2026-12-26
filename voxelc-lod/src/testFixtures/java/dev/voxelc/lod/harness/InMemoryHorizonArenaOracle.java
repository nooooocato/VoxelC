package dev.voxelc.lod.harness;

import dev.voxelc.lod.control.ArenaPressureSnapshot;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-JDK deterministic in-memory implementation of {@code C-0}'s {@link HorizonArenaPort}
 * enforcing pool capacities, {@code PackedNodeKey[56:55]} runtime tier isolation, dormant parent
 * pinning, and {@code N+3} frame-delayed quarantine reclamation.
 */
public final class InMemoryHorizonArenaOracle implements HorizonArenaPort {

    /** Default {@code N+3} deferred-free frame quarantine delay. */
    public static final int DEFAULT_QUARANTINE_DELAY_FRAMES = 3;

    /** Immutable pool capacities for {@link InMemoryHorizonArenaOracle}. */
    public record PoolCapacities(
            long voxelQuadCapacity,
            long generalQuadCapacity,
            int sectionSlotsCapacity,
            int lightGridCapacity,
            int biomePaletteCapacity) {
        /**
         * Balanced test-scale capacities exercising pressure watermarks cleanly within 10k frames.
         */
        public static final PoolCapacities DEFAULT_TEST =
                new PoolCapacities(1_200_000L, 180_000L, 4_096, 3_600, 4_096);

        public PoolCapacities {
            if (voxelQuadCapacity <= 0L
                    || generalQuadCapacity <= 0L
                    || sectionSlotsCapacity <= 0
                    || lightGridCapacity <= 0
                    || biomePaletteCapacity <= 0) {
                throw new IllegalArgumentException("All pool capacities must be > 0");
            }
        }
    }

    private static final class ResidentSlot {
        final long tieredKey;
        final int nodeShift;
        final int originSx;
        final int originSy;
        final int originSz;
        final ResidencyTier tier;
        int voxelQuads;
        int generalQuads;
        boolean hidden;

        ResidentSlot(long tieredKey, int nodeShift, int voxelQuads, int generalQuads) {
            this.tieredKey = tieredKey;
            this.nodeShift = nodeShift;
            this.originSx = PackedNodeKey.originSectionX(tieredKey);
            this.originSy = PackedNodeKey.originSectionY(tieredKey);
            this.originSz = PackedNodeKey.originSectionZ(tieredKey);
            this.tier = PackedNodeKey.residencyTier(tieredKey);
            this.voxelQuads = voxelQuads;
            this.generalQuads = generalQuads;
        }
    }

    private record QuarantinedSlot(long retireFrame, ResidentSlot slot) {}

    private final PoolCapacities capacities;
    private final int quarantineDelayFrames;
    private final boolean enforceHardCaps;
    private final Map<Long, ResidentSlot> residentByTieredKey = new LinkedHashMap<>();
    private final Map<Long, Integer> activeColumnRefCount = new HashMap<>();
    private final ArrayDeque<QuarantinedSlot> quarantineQueue = new ArrayDeque<>();

    private long currentWorldEpoch;
    private long voxelQuadsUsed;
    private long generalQuadsUsed;
    private int lightGridsUsed;
    private int biomePalettesUsed;
    private long netNewInflightVoxelQuads;
    private long netNewInflightGeneralQuads;
    private int netNewInflightSectionSlots;
    private double compileTimeEmaMs;
    private boolean forceCapacitySpikeActive;
    private int forcedCapacitySpikeQuads;
    private int forcedCapacitySpikeSlots;
    private int overCapacityEvents;
    private byte[] uploadOutcomeScratch = new byte[64];
    private final Map<Long, Byte> forcedOutcomesByTieredKey = new HashMap<>();

    /**
     * Creates an arena oracle with {@link PoolCapacities#DEFAULT_TEST} and strict hard-cap
     * enforcement.
     */
    public InMemoryHorizonArenaOracle() {
        this(PoolCapacities.DEFAULT_TEST, DEFAULT_QUARANTINE_DELAY_FRAMES, true);
    }

    /** Creates an arena oracle with custom capacities and {@code N+3} quarantine delay. */
    public InMemoryHorizonArenaOracle(
            PoolCapacities capacities, int quarantineDelayFrames, boolean enforceHardCaps) {
        this.capacities = Objects.requireNonNull(capacities, "capacities");
        if (quarantineDelayFrames < 0) {
            throw new IllegalArgumentException(
                    "quarantineDelayFrames must be >= 0: " + quarantineDelayFrames);
        }
        this.quarantineDelayFrames = quarantineDelayFrames;
        this.enforceHardCaps = enforceHardCaps;
    }

    /**
     * Configures an artificial inflight/pressure burst to simulate {@code FAILED_CAPACITY}
     * scenarios.
     */
    public void setForcedCapacityBurst(boolean active, int extraQuads, int extraSlots) {
        this.forceCapacitySpikeActive = active;
        this.forcedCapacitySpikeQuads = Math.max(0, extraQuads);
        this.forcedCapacitySpikeSlots = Math.max(0, extraSlots);
    }

    /**
     * Records pending net-new inflight work (excluding COW replacements) for {@code P_admit}
     * accounting.
     */
    public void setNetNewInflight(
            long voxelQuads, long generalQuads, int sectionSlots, double compileTimeEmaMs) {
        this.netNewInflightVoxelQuads = Math.max(0L, voxelQuads);
        this.netNewInflightGeneralQuads = Math.max(0L, generalQuads);
        this.netNewInflightSectionSlots = Math.max(0, sectionSlots);
        this.compileTimeEmaMs = Math.max(0.0, compileTimeEmaMs);
    }

    /**
     * Configures a one-shot per-key upload outcome fault (e.g., {@code OUTCOME_MISSING_LRU}) for
     * testing.
     */
    public void injectOneShotUploadOutcome(long tieredNodeKey, byte outcome) {
        forcedOutcomesByTieredKey.put(tieredNodeKey, outcome);
    }

    @Override
    public ApplyResult applyDelta(CutSetDelta delta) {
        Objects.requireNonNull(delta, "delta");
        if (delta.worldEpoch() != currentWorldEpoch) {
            return ApplyResult.EMPTY;
        }
        int hidden = 0;
        int unhidden = 0;
        int uploaded = 0;
        int retired = 0;
        int failedCap = 0;

        // Canonical L-1a CutSetDelta order: unhideKeys -> retireKeys -> uploads -> hideKeys
        // so Frame-1 bootstrap deltas that upload and immediately hide a straddling root stay
        // atomic.
        for (long key : delta.unhideKeys()) {
            ResidentSlot slot = residentByTieredKey.get(key);
            if (slot != null && slot.hidden) {
                slot.hidden = false;
                updateColumnCoverage(slot, +1);
                unhidden++;
            }
        }
        for (long key : delta.retireKeys()) {
            ResidentSlot removed = residentByTieredKey.remove(key);
            if (removed != null) {
                if (!removed.hidden) {
                    updateColumnCoverage(removed, -1);
                }
                quarantineQueue.addLast(new QuarantinedSlot(delta.frameIndex(), removed));
                retired++;
            }
        }
        List<UploadTicket> uploadList = delta.uploads();
        int uploadCount = uploadList.size();
        if (uploadCount > uploadOutcomeScratch.length) {
            uploadOutcomeScratch =
                    Arrays.copyOf(
                            uploadOutcomeScratch,
                            Math.max(uploadCount, uploadOutcomeScratch.length * 2));
        }
        for (int i = 0; i < uploadCount; i++) {
            UploadTicket ticket = uploadList.get(i);
            long key = ticket.tieredNodeKey();
            Byte forcedOutcome =
                    forcedOutcomesByTieredKey.isEmpty()
                            ? null
                            : forcedOutcomesByTieredKey.remove(key);
            if (forcedOutcome != null && forcedOutcome != ApplyResult.OUTCOME_UPLOADED) {
                uploadOutcomeScratch[i] = forcedOutcome;
                if (forcedOutcome == ApplyResult.OUTCOME_FAILED_CAPACITY) {
                    failedCap++;
                }
                continue;
            }
            ResidentSlot existing = residentByTieredKey.get(key);
            if (existing != null) {
                // Model real N+3 COW double-occupancy: new bundle allocates while old bundle sits
                // in quarantine!
                long newVoxel = voxelQuadsUsed + ticket.estimatedVoxelQuads();
                long newGen = generalQuadsUsed + ticket.estimatedGeneralQuads();
                int newSlots = totalAllocatedSlots() + 1;
                int newLight = lightGridsUsed + 1;
                int newBiome = biomePalettesUsed + 1;
                boolean exceeds =
                        newVoxel > capacities.voxelQuadCapacity()
                                || newGen > capacities.generalQuadCapacity()
                                || newSlots > capacities.sectionSlotsCapacity()
                                || newLight > capacities.lightGridCapacity()
                                || newBiome > capacities.biomePaletteCapacity();
                if (enforceHardCaps && exceeds) {
                    failedCap++;
                    uploadOutcomeScratch[i] = ApplyResult.OUTCOME_FAILED_CAPACITY;
                    continue;
                }
                if (exceeds) {
                    overCapacityEvents++;
                }
                ResidentSlot retiredOld =
                        new ResidentSlot(
                                existing.tieredKey,
                                existing.nodeShift,
                                existing.voxelQuads,
                                existing.generalQuads);
                quarantineQueue.addLast(new QuarantinedSlot(delta.frameIndex(), retiredOld));
                voxelQuadsUsed = newVoxel;
                generalQuadsUsed = newGen;
                lightGridsUsed = newLight;
                biomePalettesUsed = newBiome;
                existing.voxelQuads = ticket.estimatedVoxelQuads();
                existing.generalQuads = ticket.estimatedGeneralQuads();
                if (existing.hidden) {
                    existing.hidden = false;
                    updateColumnCoverage(existing, +1);
                }
                uploaded++;
                uploadOutcomeScratch[i] = ApplyResult.OUTCOME_UPLOADED;
            } else {
                long newVoxel = voxelQuadsUsed + ticket.estimatedVoxelQuads();
                long newGen = generalQuadsUsed + ticket.estimatedGeneralQuads();
                int newSlots = totalAllocatedSlots() + 1;
                int newLight = lightGridsUsed + 1;
                int newBiome = biomePalettesUsed + 1;
                boolean exceeds =
                        newVoxel > capacities.voxelQuadCapacity()
                                || newGen > capacities.generalQuadCapacity()
                                || newSlots > capacities.sectionSlotsCapacity()
                                || newLight > capacities.lightGridCapacity()
                                || newBiome > capacities.biomePaletteCapacity();
                if (enforceHardCaps && exceeds) {
                    failedCap++;
                    uploadOutcomeScratch[i] = ApplyResult.OUTCOME_FAILED_CAPACITY;
                    continue;
                }
                if (exceeds) {
                    overCapacityEvents++;
                }
                ResidentSlot created =
                        new ResidentSlot(
                                key,
                                ticket.nodeShift(),
                                ticket.estimatedVoxelQuads(),
                                ticket.estimatedGeneralQuads());
                residentByTieredKey.put(key, created);
                voxelQuadsUsed = newVoxel;
                generalQuadsUsed = newGen;
                lightGridsUsed = newLight;
                biomePalettesUsed = newBiome;
                updateColumnCoverage(created, +1);
                uploaded++;
                uploadOutcomeScratch[i] = ApplyResult.OUTCOME_UPLOADED;
            }
        }
        for (long key : delta.hideKeys()) {
            ResidentSlot slot = residentByTieredKey.get(key);
            if (slot != null && !slot.hidden) {
                slot.hidden = true;
                updateColumnCoverage(slot, -1);
                hidden++;
            }
        }
        return new ApplyResult(
                uploaded, hidden, unhidden, retired, failedCap, uploadOutcomeScratch, uploadCount);
    }

    @Override
    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
        long spikeVoxel = forceCapacitySpikeActive ? forcedCapacitySpikeQuads : 0L;
        int spikeSlots = forceCapacitySpikeActive ? forcedCapacitySpikeSlots : 0;
        return new ArenaPressureSnapshot(
                frameIndex,
                voxelQuadsUsed,
                capacities.voxelQuadCapacity(),
                generalQuadsUsed,
                capacities.generalQuadCapacity(),
                totalAllocatedSlots(),
                capacities.sectionSlotsCapacity(),
                lightGridsUsed,
                capacities.lightGridCapacity(),
                biomePalettesUsed,
                capacities.biomePaletteCapacity(),
                netNewInflightVoxelQuads + spikeVoxel,
                netNewInflightGeneralQuads,
                netNewInflightSectionSlots + spikeSlots,
                quarantineQueue.size(),
                compileTimeEmaMs);
    }

    @Override
    public int drainQuarantine(long completedFrameIndex) {
        int reclaimed = 0;
        while (!quarantineQueue.isEmpty()) {
            QuarantinedSlot head = quarantineQueue.peekFirst();
            if (completedFrameIndex - head.retireFrame() < quarantineDelayFrames) {
                break;
            }
            quarantineQueue.removeFirst();
            ResidentSlot s = head.slot();
            voxelQuadsUsed = Math.max(0L, voxelQuadsUsed - s.voxelQuads);
            generalQuadsUsed = Math.max(0L, generalQuadsUsed - s.generalQuads);
            lightGridsUsed = Math.max(0, lightGridsUsed - 1);
            biomePalettesUsed = Math.max(0, biomePalettesUsed - 1);
            reclaimed++;
        }
        return reclaimed;
    }

    @Override
    public void resetForEpoch(long newWorldEpoch) {
        this.currentWorldEpoch = newWorldEpoch;
        this.residentByTieredKey.clear();
        this.activeColumnRefCount.clear();
        this.quarantineQueue.clear();
        this.voxelQuadsUsed = 0L;
        this.generalQuadsUsed = 0L;
        this.lightGridsUsed = 0;
        this.biomePalettesUsed = 0;
        this.netNewInflightVoxelQuads = 0L;
        this.netNewInflightGeneralQuads = 0L;
        this.netNewInflightSectionSlots = 0;
        this.forceCapacitySpikeActive = false;
        this.forcedCapacitySpikeQuads = 0;
        this.forcedCapacitySpikeSlots = 0;
        this.forcedOutcomesByTieredKey.clear();
    }

    /**
     * Returns {@code true} if at least one active (unhidden) resident node covers chunk {@code (cx,
     * cz)}.
     */
    public boolean hasActiveCoverageForColumn(int cx, int cz) {
        return activeColumnRefCount.getOrDefault(TimelineFrame.packColumnKey(cx, cz), 0) > 0;
    }

    /**
     * Returns {@code true} if {@code tieredKey} is currently resident (active or dormant/hidden).
     */
    public boolean isResident(long tieredKey) {
        return residentByTieredKey.containsKey(tieredKey);
    }

    /** Returns {@code true} if {@code tieredKey} is resident AND active (not hidden). */
    public boolean isActive(long tieredKey) {
        ResidentSlot slot = residentByTieredKey.get(tieredKey);
        return slot != null && !slot.hidden;
    }

    /** Returns total active (visible, unhidden) resident slot count. */
    public int activeSlotCount() {
        int count = 0;
        for (ResidentSlot s : residentByTieredKey.values()) {
            if (!s.hidden) {
                count++;
            }
        }
        return count;
    }

    /** Returns total resident + quarantined section slot count. */
    public int totalAllocatedSlots() {
        return residentByTieredKey.size() + quarantineQueue.size();
    }

    /** Returns current world epoch tracked by this arena. */
    public long currentWorldEpoch() {
        return currentWorldEpoch;
    }

    /**
     * Audits all currently active (non-hidden) resident nodes for spatial overlaps (concurrent
     * active parent + child or active multi-tier duplicates covering the same {@code 16 m}
     * section).
     *
     * @return count of conflicting active spatial overlaps
     */
    public int countActiveSpatialOverlaps() {
        if (residentByTieredKey.isEmpty()) {
            return 0;
        }
        // Index active section-space cells covered by higher-shift or L0/L1 nodes.
        // Fast O(activeSlots) check: map each active node's covered L0 section key (when shift ==
        // 0)
        // and check ancestors of every active node against active ancestors.
        Map<Long, Integer> activeBySpatial0 = new HashMap<>(residentByTieredKey.size() * 2);
        Map<Long, Integer> superCountBySpatial = new HashMap<>(128);
        List<ResidentSlot> multiSectionNodes = new ArrayList<>();
        int overlaps = 0;
        for (ResidentSlot slot : residentByTieredKey.values()) {
            if (slot.hidden) {
                continue;
            }
            if (slot.nodeShift == 0) {
                long spatial0 = PackedNodeKey.packLod0(slot.originSx, slot.originSy, slot.originSz);
                if (activeBySpatial0.put(spatial0, 1) != null) {
                    overlaps++;
                }
            } else {
                multiSectionNodes.add(slot);
                long spatial = PackedNodeKey.stripTier(slot.tieredKey);
                if (superCountBySpatial.merge(spatial, 1, Integer::sum) > 1) {
                    overlaps++;
                }
            }
        }
        if (multiSectionNodes.isEmpty()) {
            return overlaps;
        }
        for (ResidentSlot slot : residentByTieredKey.values()) {
            if (slot.hidden) {
                continue;
            }
            for (int parentShift = slot.nodeShift + 1;
                    parentShift <= PackedNodeKey.MAX_NODE_SHIFT;
                    parentShift++) {
                long parentSpatial =
                        PackedNodeKey.fromSection(
                                parentShift, slot.originSx, slot.originSy, slot.originSz);
                if (superCountBySpatial.containsKey(parentSpatial)) {
                    overlaps++;
                }
            }
        }
        return overlaps;
    }

    /**
     * Returns count of hard pool/slot capacity violations observed when {@code !enforceHardCaps}.
     */
    public int overCapacityViolationCount() {
        int violations = overCapacityEvents;
        if (voxelQuadsUsed > capacities.voxelQuadCapacity()
                || generalQuadsUsed > capacities.generalQuadCapacity()
                || totalAllocatedSlots() > capacities.sectionSlotsCapacity()
                || lightGridsUsed > capacities.lightGridCapacity()
                || biomePalettesUsed > capacities.biomePaletteCapacity()) {
            violations++;
        }
        return violations;
    }

    /** Returns current pool capacities. */
    public PoolCapacities capacities() {
        return capacities;
    }

    private void updateColumnCoverage(ResidentSlot slot, int delta) {
        int span = 1 << slot.nodeShift;
        for (int dz = 0; dz < span; dz++) {
            for (int dx = 0; dx < span; dx++) {
                long colKey = TimelineFrame.packColumnKey(slot.originSx + dx, slot.originSz + dz);
                if (delta > 0) {
                    activeColumnRefCount.merge(colKey, delta, Integer::sum);
                } else {
                    Integer cur = activeColumnRefCount.get(colKey);
                    if (cur != null) {
                        int next = cur + delta;
                        if (next <= 0) {
                            activeColumnRefCount.remove(colKey);
                        } else {
                            activeColumnRefCount.put(colKey, next);
                        }
                    }
                }
            }
        }
    }
}
