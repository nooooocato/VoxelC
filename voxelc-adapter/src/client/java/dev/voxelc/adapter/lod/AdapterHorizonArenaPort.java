package dev.voxelc.adapter.lod;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.ArenaPressureSnapshot;
import dev.voxelc.lod.control.ClipDerivedChildBuilder;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.lod.storage.VclodSuperNodePageCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Thin {@code :voxelc-adapter} implementation of {@code C-0}'s {@link HorizonArenaPort} translating
 * {@code L-1a}'s {@link CutSetDelta} directly onto {@code 1C}'s tiered {@link VmaRegionArena} APIs.
 *
 * <p>Strictly enforces canonical delta order ({@code unhideKeys -> retireKeys -> uploads ->
 * hideKeys}) so Frame-1 bootstrap deltas and coarsen/refinement transitions stay atomic and
 * order-consistent, stamping {@code PackedNodeKey[56:55]} {@link ResidencyTier} on every upload
 * while keeping {@code L0_LIVE} arena state completely isolated.
 */
public final class AdapterHorizonArenaPort implements HorizonArenaPort {

    private static final double COMPILE_EMA_ALPHA = 0.2;
    private static final int ALL_HORIZONTAL_FACES_MASK = 0b110011;

    private VmaRegionArena arena;
    private VclodPyramidDataSource dataSource;
    private long currentWorldEpoch;
    private int camCx;
    private int camCz;
    private long netNewInflightVoxelQuads;
    private long netNewInflightGeneralQuads;
    private int netNewInflightSectionSlots;
    private double compileTimeEmaMs = 1.0;
    private byte[] uploadOutcomeScratch = new byte[64];
    private byte lastBuildMissOutcome = ApplyResult.OUTCOME_MISSING_LRU;
    private final SectionPayloadPacker.DirectMacroPackScratch packScratch =
            new SectionPayloadPacker.DirectMacroPackScratch();
    private final Predicate<VmaRegionArena.SectionKey> alwaysInFrustum = _ -> true;
    private final ToIntFunction<VmaRegionArena.SectionKey> camChebyshevDist =
            k -> Math.max(Math.abs(k.sx() - camCx), Math.abs(k.sz() - camCz));

    public AdapterHorizonArenaPort() {}

    public AdapterHorizonArenaPort(VmaRegionArena arena, VclodPyramidDataSource dataSource) {
        this.arena = arena;
        this.dataSource = dataSource;
    }

    /** Binds or replaces the active {@link VmaRegionArena} after GPU initialization or reset. */
    public void bindArena(VmaRegionArena arena) {
        this.arena = arena;
    }

    /**
     * Binds the active {@link VclodPyramidDataSource} supplying RAM-resident {@code .vclod5}
     * payloads.
     */
    public void bindDataSource(VclodPyramidDataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Updates camera chunk coordinates used for eviction-distance hints on newly uploaded payloads.
     */
    public void updateCameraChunk(int camCx, int camCz) {
        this.camCx = camCx;
        this.camCz = camCz;
    }

    /**
     * Updates pending net-new inflight work (excluding COW replacements) for {@code P_admit}
     * accounting.
     */
    public void updateNetNewInflight(long voxelQuads, long generalQuads, int sectionSlots) {
        this.netNewInflightVoxelQuads = Math.max(0L, voxelQuads);
        this.netNewInflightGeneralQuads = Math.max(0L, generalQuads);
        this.netNewInflightSectionSlots = Math.max(0, sectionSlots);
    }

    public double compileTimeEmaMs() {
        return compileTimeEmaMs;
    }

    @Override
    public ApplyResult applyDelta(CutSetDelta delta) {
        Objects.requireNonNull(delta, "delta");
        VmaRegionArena targetArena = this.arena;
        if (targetArena == null || delta.isEmpty() || delta.worldEpoch() != currentWorldEpoch) {
            return ApplyResult.EMPTY;
        }
        long startNs = System.nanoTime();

        // Canonical L-1a order: unhideKeys -> retireKeys -> uploads -> hideKeys
        int unhidden = targetArena.unhideNodes(delta.unhideKeys());
        int retired = targetArena.retireNodes(delta.retireKeys());

        int uploaded = 0;
        int failedCap = 0;
        var uploads = delta.uploads();
        int uploadCount = uploads.size();
        if (uploadOutcomeScratch.length < uploadCount) {
            uploadOutcomeScratch = new byte[Math.max(uploadCount, uploadOutcomeScratch.length * 2)];
        }
        for (int i = 0; i < uploadCount; i++) {
            UploadTicket ticket = uploads.get(i);
            SectionUploadPayload payload =
                    buildPayloadForTicket(targetArena, ticket, delta.frameIndex());
            if (payload == null) {
                // Transient RAM LRU miss or 0-quad empty packed entry is NOT a VRAM capacity
                // failure;
                // report exact per-upload outcome so NestedMonotoneResidencyController
                // preserves/unhides
                // forRefinement parents, retires partial siblings, and registers zero ghost ACTIVE
                // entries.
                uploadOutcomeScratch[i] = lastBuildMissOutcome;
                continue;
            }
            if (targetArena.uploadSection(payload) != null) {
                uploadOutcomeScratch[i] = ApplyResult.OUTCOME_UPLOADED;
                uploaded++;
            } else {
                uploadOutcomeScratch[i] = ApplyResult.OUTCOME_FAILED_CAPACITY;
                failedCap++;
            }
        }

        int hidden = targetArena.hideNodes(delta.hideKeys());

        if (uploaded > 0) {
            double batchMs = Math.max(0.1, (System.nanoTime() - startNs) / 1_000_000.0);
            double perUploadMs = batchMs / uploaded;
            compileTimeEmaMs =
                    (1.0 - COMPILE_EMA_ALPHA) * compileTimeEmaMs + COMPILE_EMA_ALPHA * perUploadMs;
        }
        return new ApplyResult(
                uploaded, hidden, unhidden, retired, failedCap, uploadOutcomeScratch, uploadCount);
    }

    @Override
    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
        VmaRegionArena targetArena = this.arena;
        if (targetArena == null) {
            return ArenaPressureSnapshot.EMPTY;
        }
        return new ArenaPressureSnapshot(
                frameIndex,
                targetArena.voxelQuadUsedSlots(),
                Math.max(1L, targetArena.voxelQuadCapacity()),
                targetArena.generalQuadUsedSlots(),
                Math.max(1L, targetArena.generalQuadCapacity()),
                targetArena.sectionSlotsUsed(),
                Math.max(1, targetArena.maxResidentSections()),
                targetArena.lightGridUsedSlots(),
                Math.max(1, targetArena.lightGridCapacity()),
                targetArena.biomePaletteUsedSlots(),
                Math.max(1, targetArena.biomePaletteCapacity()),
                netNewInflightVoxelQuads,
                netNewInflightGeneralQuads,
                netNewInflightSectionSlots,
                targetArena.quarantinePendingSlots(),
                compileTimeEmaMs);
    }

    @Override
    public int drainQuarantine(long completedFrameIndex) {
        VmaRegionArena targetArena = this.arena;
        if (targetArena == null) {
            return 0;
        }
        int before = targetArena.quarantinePendingSlots();
        targetArena.drainDeferredFrees(completedFrameIndex);
        int after = targetArena.quarantinePendingSlots();
        return Math.max(0, before - after);
    }

    @Override
    public void resetForEpoch(long newWorldEpoch) {
        this.currentWorldEpoch = newWorldEpoch;
        this.netNewInflightVoxelQuads = 0L;
        this.netNewInflightGeneralQuads = 0L;
        this.netNewInflightSectionSlots = 0;
        this.compileTimeEmaMs = 1.0;
    }

    private SectionUploadPayload buildPayloadForTicket(
            VmaRegionArena targetArena, UploadTicket ticket, long frameIndex) {
        VclodPyramidDataSource source = this.dataSource;
        if (source == null) {
            lastBuildMissOutcome = ApplyResult.OUTCOME_MISSING_LRU;
            return null;
        }
        long tieredKey = ticket.tieredNodeKey();
        long canonical = PackedNodeKey.stripTier(tieredKey);
        ResidencyTier tier = PackedNodeKey.residencyTier(tieredKey);
        int sx = PackedNodeKey.originSectionX(canonical);
        int sy = PackedNodeKey.originSectionY(canonical);
        int sz = PackedNodeKey.originSectionZ(canonical);

        if (ticket.derivedChild()) {
            return buildDerivedChildPayload(
                    source, canonical, tier, sx, sy, sz, ticket.lodLevel(), frameIndex);
        }

        VclodRegionDiskCache diskCache = source.diskCache();
        MacroVoxelDownsampler.MaterialUvLookup uvLookup = diskCache.materialUvLookup();
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift == 0) {
            VclodCodec.RegionEntry entry =
                    source.findLod1EntryForUpload(canonical, ticket.fine1m());
            if (entry == null) {
                lastBuildMissOutcome = ApplyResult.OUTCOME_MISSING_LRU;
                return null;
            }
            if (entry.packedVoxelQuads().length == 0 && entry.macroCards16().length == 0) {
                lastBuildMissOutcome = ApplyResult.OUTCOME_EMPTY_GEOMETRY;
                return null;
            }
            boolean fallbackStream0Glass =
                    entry.macroCards16().length > 0
                            && targetArena.generalPoolUtilizationPct() >= 85;
            VclodCodec.RegionEntry uploadEntry =
                    fallbackStream0Glass ? withStream0GlassFallback(entry) : entry;
            boolean allowFine1m = ticket.fine1m() && uploadEntry.fine1m();
            SectionPayloadPacker.packVclodEntryInto(
                    uploadEntry, uvLookup, allowFine1m, packScratch);
            if (packScratch.voxelQuadCount() <= 0 && packScratch.generalQuadCount() <= 0) {
                lastBuildMissOutcome =
                        fallbackStream0Glass
                                ? ApplyResult.OUTCOME_EMPTY_SHED
                                : ApplyResult.OUTCOME_EMPTY_GEOMETRY;
                return null;
            }
            return toUploadPayloadFromScratch(sx, sy, sz, 0, 1, tier, packScratch, frameIndex);
        }

        boolean allowLod2P3 =
                BackgroundSectionPacker.shouldAllowLod2P3(
                        targetArena.generalPoolUtilizationPct(), 0L);
        if (allowLod2P3) {
            VclodSuperNodePageCache.PrepackedSuperNode pre =
                    source.findPrepackedSuperNode(canonical);
            if (pre != null) {
                PackedSectionPayload packed = pre.packed();
                if (packed.voxelQuadCount() > 0 || packed.generalQuadCount() > 0) {
                    return toUploadPayload(
                            sx, sy, sz, shift, shift, tier, packed, camCx, camCz, frameIndex);
                }
                lastBuildMissOutcome = ApplyResult.OUTCOME_EMPTY_GEOMETRY;
                return null;
            }
        }
        VclodV5Codec.PageNodeEntry entry = source.findSuperNodeEntry(canonical, false);
        if (entry == null) {
            lastBuildMissOutcome = ApplyResult.OUTCOME_MISSING_LRU;
            return null;
        }
        if (entry.packedVoxelQuads().length == 0 && entry.macroCards16().length == 0) {
            lastBuildMissOutcome = ApplyResult.OUTCOME_EMPTY_GEOMETRY;
            return null;
        }
        SectionPayloadPacker.packSuperNodeEntryInto(entry, uvLookup, allowLod2P3, packScratch);
        if (packScratch.voxelQuadCount() <= 0 && packScratch.generalQuadCount() <= 0) {
            lastBuildMissOutcome =
                    (!allowLod2P3
                                    && entry.packedVoxelQuads().length == 0
                                    && entry.macroCards16().length > 0)
                            ? ApplyResult.OUTCOME_EMPTY_SHED
                            : ApplyResult.OUTCOME_EMPTY_GEOMETRY;
            return null;
        }
        return toUploadPayloadFromScratch(sx, sy, sz, shift, shift, tier, packScratch, frameIndex);
    }

    private SectionUploadPayload buildDerivedChildPayload(
            VclodPyramidDataSource source,
            long canonicalChildKey,
            ResidencyTier tier,
            int sx,
            int sy,
            int sz,
            int targetLodLevel,
            long frameIndex) {
        int childShift = PackedNodeKey.nodeShift(canonicalChildKey);
        int startShift = childShift == 0 ? 2 : (childShift + 1);
        boolean pinnedShift =
                targetLodLevel >= startShift && targetLodLevel <= PackedNodeKey.MAX_NODE_SHIFT;
        int minShift = pinnedShift ? targetLodLevel : startShift;
        int maxShift = pinnedShift ? targetLodLevel : PackedNodeKey.MAX_NODE_SHIFT;
        boolean foundCachedParent = false;
        for (int pShift = minShift; pShift <= maxShift; pShift++) {
            long parentCanonical = PackedNodeKey.fromSection(pShift, sx, sy, sz);
            VclodV5Codec.PageNodeEntry parentEntry =
                    source.findSuperNodeEntry(parentCanonical, false);
            if (parentEntry == null) {
                continue;
            }
            foundCachedParent = true;
            ClipDerivedChildBuilder.ClipDerivedChild child =
                    ClipDerivedChildBuilder.buildFromParent(
                            parentEntry, canonicalChildKey, ALL_HORIZONTAL_FACES_MASK);
            if (child.voxelQuadCount() > 0) {
                SectionPayloadPacker.packMacroVoxelQuadsInto(
                        child.retainedLodLevel(),
                        child.packedVoxelQuads(),
                        child.localBiomePalette(),
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        child.uniformLight(),
                        child.fine1m(),
                        packScratch);
                return toUploadPayloadFromScratch(
                        sx,
                        sy,
                        sz,
                        child.childNodeShift(),
                        child.retainedLodLevel(),
                        tier,
                        packScratch,
                        frameIndex);
            }
        }
        lastBuildMissOutcome =
                foundCachedParent
                        ? ApplyResult.OUTCOME_EMPTY_GEOMETRY
                        : ApplyResult.OUTCOME_MISSING_LRU;
        return null;
    }

    private SectionUploadPayload toUploadPayloadFromScratch(
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            ResidencyTier residencyTier,
            SectionPayloadPacker.DirectMacroPackScratch scratch,
            long frameIndex) {
        return new SectionUploadPayload(
                new VmaRegionArena.SectionKey(sx, sy, sz),
                scratch.voxelQuadsBuffer(),
                scratch.voxelQuadCount(),
                scratch.generalQuadsBuffer(),
                scratch.generalQuadCount(),
                null,
                scratch.biomePaletteBufferOrNull(),
                scratch.hasTranslucent(),
                frameIndex,
                alwaysInFrustum,
                camChebyshevDist,
                scratch.visibilityMask(),
                SectionMetaLayout.Stream1Bounds.EMPTY,
                scratch.stream0Hints(),
                lodLevel,
                nodeShift,
                scratch.fine1mCells(),
                scratch.p0GeneralQuadCount(),
                residencyTier);
    }

    /**
     * Packs a memory-only {@link ClipDerivedChildBuilder.ClipDerivedChild} preserving parent {@code
     * cellShift}.
     */
    public static PackedSectionPayload packClipDerivedChild(
            ClipDerivedChildBuilder.ClipDerivedChild child) {
        Objects.requireNonNull(child, "child");
        return SectionPayloadPacker.packMacroVoxelQuads(
                child.retainedLodLevel(),
                child.packedVoxelQuads(),
                child.localBiomePalette(),
                SectionVisibilityBuilder.ALL_VISIBLE,
                child.uniformLight(),
                child.fine1m());
    }

    /**
     * Builds a tiered {@link SectionUploadPayload} for horizon uploads onto {@link VmaRegionArena}.
     */
    public static SectionUploadPayload toUploadPayload(
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            ResidencyTier residencyTier,
            PackedSectionPayload packed,
            int camCx,
            int camCz,
            long frameIndex) {
        ByteBuffer vqBuf = ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer gqBuf = ByteBuffer.wrap(packed.generalQuads()).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer bpBuf =
                packed.biomePaletteBytes() > 0
                        ? ByteBuffer.wrap(packed.biomePalette(), 0, packed.biomePaletteBytes())
                                .order(ByteOrder.LITTLE_ENDIAN)
                        : null;
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        _ -> true,
                        k -> Math.max(Math.abs(k.sx() - camCx), Math.abs(k.sz() - camCz)))
                .nodeShift(nodeShift)
                .lodLevel(lodLevel)
                .residencyTier(residencyTier)
                .fine1mCells(packed.fine1mCells())
                .p0GeneralQuadCount(packed.p0GeneralQuadCount())
                .voxelQuads(vqBuf, packed.voxelQuadCount())
                .generalQuads(gqBuf, packed.generalQuadCount())
                .biomePalette(bpBuf)
                .hasTranslucent(packed.hasTranslucent())
                .visibilityMask(packed.visibilityMask())
                .stream1Bounds(packed.stream1Bounds())
                .stream0Hints(packed.stream0Hints())
                .build();
    }

    private static VclodCodec.RegionEntry withStream0GlassFallback(VclodCodec.RegionEntry entry) {
        int[] glassQuads =
                MacroCard16.synthesizeStream0GlassQuadsFromP0Cards(
                        entry.macroCards16(), entry.lodLevel() & 0xFF, entry.packedVoxelQuads());
        return new VclodCodec.RegionEntry(
                entry.sectionKey(),
                entry.lodLevel(),
                entry.visibilityMask(),
                entry.uniformLight(),
                glassQuads,
                entry.biomePalette(),
                new int[0],
                entry.octantFullOpaque8(),
                entry.volumetricSidecar(),
                entry.fine1m());
    }
}
