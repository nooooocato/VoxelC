package dev.voxelc.lod;

import dev.voxelc.lod.ir.SectionVisualIR;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Single authoritative {@code 16 m} section-to-{@code LOD 1} extraction carrier shared across live
 * SP/MP streaming ({@code CowSectionStreamDriver}), unload rescue ({@code LiveChunkUnloadRescuer}),
 * and offline {@code .mca} baking ({@code McaPureJdkDecoder} / {@code HeadlessMcaBakerMain}) via
 * unified {@link SectionVisualIR} ({@code Track L-2 FR-1}).
 *
 * <p>Guarantees identical bottom-up {@code 24 m} submerged column optics, real {@code
 * octantFullOpaque8} certificates, and mandatory {@code TOMBSTONE} emission on edited air sections
 * with zero duplicate chunk scans.
 */
public final class CanonicalColumnSectionCarrier {

    private static final int[] EMPTY_INTS = new int[0];
    private static final ThreadLocal<SectionVisualIR> SCRATCH_IR =
            ThreadLocal.withInitial(SectionVisualIR::new);
    private static final ThreadLocal<ColumnOpticalState> SCRATCH_OPTICAL =
            ThreadLocal.withInitial(ColumnOpticalState::new);

    private CanonicalColumnSectionCarrier() {}

    /**
     * Stateful per-column bottom-up optical accumulator wrapping {@link SubmergedColumnCarrier} and
     * enforcing identical section-gap reset semantics across {@code .mca} and live chunks.
     */
    public static final class ColumnOpticalState {
        private final SubmergedColumnCarrier submergedCarrier;
        private int lastScannedSectionY = Integer.MIN_VALUE;

        public ColumnOpticalState() {
            this.submergedCarrier = new SubmergedColumnCarrier();
        }

        private ColumnOpticalState(SubmergedColumnCarrier carrierCopy, int lastScannedSectionY) {
            this.submergedCarrier = carrierCopy;
            this.lastScannedSectionY = lastScannedSectionY;
        }

        /** Resets column optics back to deep-ocean fallback before starting or after an air gap. */
        public void reset() {
            submergedCarrier.reset();
            lastScannedSectionY = Integer.MIN_VALUE;
        }

        /**
         * Scans one non-air {@code 16 m} section bottom-up, resetting automatically across Y gaps.
         */
        public void advanceSectionBottomUp(
                VoxelSectionView view, int sectionY, BlockStateDescriptorTable descriptors) {
            if (view == null || descriptors == null) {
                reset();
                return;
            }
            if (lastScannedSectionY != Integer.MIN_VALUE && lastScannedSectionY != sectionY - 1) {
                submergedCarrier.reset();
            }
            submergedCarrier.scanSectionBottomUp(view, sectionY, descriptors);
            lastScannedSectionY = sectionY;
        }

        /** Returns the underlying {@code 2.5 KB} bottom-up seabed/kelp carrier. */
        public SubmergedColumnCarrier submergedCarrier() {
            return submergedCarrier;
        }

        /**
         * Loads bottom-up column state from a {@link SectionVisualIR} with zero heap allocation.
         */
        public void loadFromIr(SectionVisualIR ir) {
            if (ir == null || !ir.hasColumnOpticalState()) {
                reset();
                return;
            }
            short[] sy = new short[SectionVisualIR.COLUMN_COUNT];
            int[] sr = new int[SectionVisualIR.COLUMN_COUNT];
            short[] ky = new short[SectionVisualIR.COLUMN_COUNT];
            short[] kr = new short[SectionVisualIR.COLUMN_COUNT];
            ir.copyColumnOpticalStateTo(sy, sr, ky, kr);
            submergedCarrier.loadFromArrays(sy, sr, ky, kr);
            this.lastScannedSectionY = ir.lastOpticalSectionY();
        }

        /** Writes current bottom-up column state into {@code ir}. */
        public void copyIntoIr(SectionVisualIR ir) {
            if (ir == null) {
                return;
            }
            short[] sy = new short[SectionVisualIR.COLUMN_COUNT];
            int[] sr = new int[SectionVisualIR.COLUMN_COUNT];
            short[] ky = new short[SectionVisualIR.COLUMN_COUNT];
            short[] kr = new short[SectionVisualIR.COLUMN_COUNT];
            submergedCarrier.copyToArrays(sy, sr, ky, kr);
            ir.setColumnOpticalState(sy, sr, ky, kr, lastScannedSectionY);
        }

        /** Copies column state into a heap-isolated snapshot safe for off-thread codec workers. */
        public ColumnOpticalState copy() {
            return new ColumnOpticalState(submergedCarrier.copy(), lastScannedSectionY);
        }
    }

    /**
     * Canonical extraction output holding disk-cache {@link VclodCodec.RegionEntry}, pyramid node,
     * and sparse beacons.
     */
    public record ExtractedSection(
            VclodCodec.RegionEntry regionEntry,
            VclodV5Codec.PageNodeEntry pageNodeEntry,
            boolean tombstone,
            List<VclodV5Codec.PageBeacon> beacons) {
        public ExtractedSection {
            beacons = beacons != null ? List.copyOf(beacons) : List.of();
        }

        public ExtractedSection(
                VclodCodec.RegionEntry regionEntry,
                VclodV5Codec.PageNodeEntry pageNodeEntry,
                boolean tombstone) {
            this(regionEntry, pageNodeEntry, tombstone, List.of());
        }
    }

    /** Creates the canonical empty {@code LOD 1} tombstone entry clearing prior cached terrain. */
    public static VclodCodec.RegionEntry tombstoneRegionEntry(long sectionKey) {
        return new VclodCodec.RegionEntry(
                sectionKey,
                (byte) 1,
                (short) 0,
                (byte) 0,
                EMPTY_INTS,
                EMPTY_INTS,
                EMPTY_INTS,
                (byte) 0);
    }

    /** Returns {@code true} iff {@code entry} represents an air/demolished tombstone. */
    public static boolean isTombstone(VclodCodec.RegionEntry entry) {
        return entry != null && entry.isTombstone();
    }

    /** Returns {@code true} iff {@code node} represents an air/demolished tombstone. */
    public static boolean isTombstone(VclodV5Codec.PageNodeEntry node) {
        return node != null
                && node.packedVoxelQuads().length == 0
                && node.macroCards16().length == 0
                && node.nodeFullOpaque8() == 0
                && node.volumetricSidecar().length == 0;
    }

    /**
     * Computes the 8-bit {@code octantFullOpaque8} mask directly from a {@code 4096}-element state
     * array.
     */
    public static byte computeSectionOctantOpaque8(
            int[] states4096, BlockStateDescriptorTable descriptors) {
        Objects.requireNonNull(states4096, "states4096");
        Objects.requireNonNull(descriptors, "descriptors");
        int mask = 0;
        for (int oy = 0; oy < 2; oy++) {
            for (int oz = 0; oz < 2; oz++) {
                for (int ox = 0; ox < 2; ox++) {
                    boolean full = true;
                    outer:
                    for (int dy = 0; dy < 8; dy++) {
                        int yOff = ((oy << 3) + dy) << 8;
                        for (int dz = 0; dz < 8; dz++) {
                            int zOff = yOff | (((oz << 3) + dz) << 4);
                            for (int dx = 0; dx < 8; dx++) {
                                int sid = states4096[zOff | ((ox << 3) + dx)];
                                if (sid <= 0
                                        || !descriptors.hasFlag(
                                                sid, BlockStateFlagBit.FULL_OPAQUE_CUBE)) {
                                    full = false;
                                    break outer;
                                }
                            }
                        }
                    }
                    if (full) {
                        mask |= (1 << ((oy << 2) | (oz << 1) | ox));
                    }
                }
            }
        }
        return (byte) mask;
    }

    /**
     * Computes the 8-bit {@code octantFullOpaque8} mask directly from a zero-copy {@link
     * VoxelSectionView}.
     */
    public static byte computeSectionOctantOpaque8(
            VoxelSectionView view, BlockStateDescriptorTable descriptors) {
        Objects.requireNonNull(view, "view");
        Objects.requireNonNull(descriptors, "descriptors");
        int mask = 0;
        for (int oy = 0; oy < 2; oy++) {
            int y0 = oy << 3;
            for (int oz = 0; oz < 2; oz++) {
                int z0 = oz << 3;
                for (int ox = 0; ox < 2; ox++) {
                    int x0 = ox << 3;
                    boolean full = true;
                    outer:
                    for (int dy = 0; dy < 8; dy++) {
                        int ly = y0 + dy;
                        for (int dz = 0; dz < 8; dz++) {
                            int lz = z0 + dz;
                            for (int dx = 0; dx < 8; dx++) {
                                int sid = view.blockStateId(x0 + dx, ly, lz);
                                if (sid <= 0
                                        || !descriptors.hasFlag(
                                                sid, BlockStateFlagBit.FULL_OPAQUE_CUBE)) {
                                    full = false;
                                    break outer;
                                }
                            }
                        }
                    }
                    if (full) {
                        mask |= (1 << ((oy << 2) | (oz << 1) | ox));
                    }
                }
            }
        }
        return (byte) mask;
    }

    /**
     * Extracts one canonical {@code LOD 1} section directly from a unified {@link SectionVisualIR}
     * (shared across live {@code CowSectionSnapshot} and offline {@code McaPureJdkDecoder}).
     */
    public static ExtractedSection extractLod1Section(
            SectionVisualIR ir,
            BlockStateDescriptorTable descriptors,
            boolean emitTombstoneIfEmpty,
            boolean allowFine1m) {
        return extractLod1Section(ir, descriptors, null, emitTombstoneIfEmpty, allowFine1m);
    }

    /**
     * Extracts one canonical {@code LOD 1} section from a unified {@link SectionVisualIR} using an
     * explicit {@link ColumnOpticalState} accumulator.
     */
    public static ExtractedSection extractLod1Section(
            SectionVisualIR ir,
            BlockStateDescriptorTable descriptors,
            ColumnOpticalState opticalState,
            boolean emitTombstoneIfEmpty,
            boolean allowFine1m) {
        Objects.requireNonNull(descriptors, "descriptors");
        if (ir == null) {
            if (opticalState != null) {
                opticalState.reset();
            }
            return null;
        }
        int sectionY = ir.sectionY();
        short minY = (short) (sectionY << 4);
        short maxY = (short) ((sectionY << 4) + 15);
        if (ir.centerOnlyAir()) {
            if (opticalState != null) {
                opticalState.reset();
            }
            ir.resetColumnOpticalState();
            return emitEmptyOutcome(ir.sectionKey(), minY, maxY, emitTombstoneIfEmpty);
        }

        ColumnOpticalState activeOptical = opticalState;
        if (activeOptical == null && ir.hasColumnOpticalState()) {
            activeOptical = SCRATCH_OPTICAL.get();
            activeOptical.loadFromIr(ir);
        }
        if (activeOptical != null) {
            activeOptical.advanceSectionBottomUp(ir, sectionY, descriptors);
        }
        byte octOpaque =
                ir.octantFullOpaque8Hint() >= 0
                        ? (byte) (ir.octantFullOpaque8Hint() & 0xFF)
                        : computeSectionOctantOpaque8(ir, descriptors);

        boolean useFine1m =
                allowFine1m && ThinShellStructureDetector.detect(ir, descriptors).qualifiesFine1m();
        SubmergedColumnCarrier carrier =
                activeOptical != null ? activeOptical.submergedCarrier() : null;
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        ir,
                        descriptors,
                        ir.grassTintArgb(),
                        ir.foliageTintArgb(),
                        ir.waterTintArgb(),
                        carrier,
                        sectionY,
                        useFine1m);
        int[] cards4 = lod1.macroCards16();
        boolean hasGeometry = lod1.quadCount() > 0 || cards4.length > 0;
        if (!hasGeometry && (octOpaque & 0xFF) != 0xFF) {
            return emitEmptyOutcome(ir.sectionKey(), minY, maxY, emitTombstoneIfEmpty);
        }

        int[] palette =
                lod1.biomePaletteCount() > 0
                        ? Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount())
                        : EMPTY_INTS;
        byte[] sidecar =
                VolumetricSidecar.shouldEmit(1, octOpaque, hasGeometry)
                        ? lod1.volumetricSidecar()
                        : null;
        long sectionKey = ir.sectionKey();
        VclodCodec.RegionEntry regionEntry =
                new VclodCodec.RegionEntry(
                        sectionKey,
                        (byte) 1,
                        lod1.visibilityMask(),
                        lod1.uniformLight(),
                        lod1.packedVoxelQuads(),
                        palette,
                        cards4,
                        octOpaque,
                        sidecar,
                        useFine1m);
        VclodV5Codec.PageNodeEntry pageNode =
                new VclodV5Codec.PageNodeEntry(
                        sectionKey,
                        (byte) 1,
                        octOpaque,
                        lod1.uniformLight(),
                        lod1.visibilityMask(),
                        minY,
                        maxY,
                        lod1.packedVoxelQuads(),
                        cards4,
                        palette,
                        sidecar,
                        useFine1m);
        List<VclodV5Codec.PageBeacon> beacons =
                lod1.localBeacons().isEmpty()
                        ? List.of()
                        : lod1.beaconsForSection(
                                PackedNodeKey.nx(sectionKey),
                                sectionY,
                                PackedNodeKey.nz(sectionKey));
        return new ExtractedSection(regionEntry, pageNode, false, beacons);
    }

    /**
     * Extracts one canonical {@code LOD 1} section using unified bottom-up optical propagation,
     * real {@code octantFullOpaque8} derivation, and optional {@code TOMBSTONE} emission on edited
     * air sections (routed through thread-local {@link SectionVisualIR}).
     */
    public static ExtractedSection extractLod1Section(
            long sectionKey,
            int sectionY,
            VoxelSectionView view,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            ColumnOpticalState opticalState,
            int octantOpaqueHint,
            int[] optStates4096,
            boolean emitTombstoneIfEmpty) {
        return extractLod1Section(
                sectionKey,
                sectionY,
                view,
                descriptors,
                grassTintArgb,
                foliageTintArgb,
                waterTintArgb,
                opticalState,
                octantOpaqueHint,
                optStates4096,
                emitTombstoneIfEmpty,
                false);
    }

    /**
     * Overload allowing bounded SWAR-detected {@code fine1m} ({@code 16³}) extraction at {@code <=
     * 48 c}.
     */
    public static ExtractedSection extractLod1Section(
            long sectionKey,
            int sectionY,
            VoxelSectionView view,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb,
            ColumnOpticalState opticalState,
            int octantOpaqueHint,
            int[] optStates4096,
            boolean emitTombstoneIfEmpty,
            boolean allowFine1m) {
        Objects.requireNonNull(descriptors, "descriptors");
        short minY = (short) (sectionY << 4);
        short maxY = (short) ((sectionY << 4) + 15);
        if (view == null) {
            if (opticalState != null) {
                opticalState.reset();
            }
            return emitEmptyOutcome(sectionKey, minY, maxY, emitTombstoneIfEmpty);
        }
        SectionVisualIR ir = SCRATCH_IR.get();
        ir.copyFromVoxelSectionView(
                sectionKey, view, grassTintArgb, foliageTintArgb, waterTintArgb);
        if (ir.centerOnlyAir()
                && view instanceof VoxelSectionSnapshot snap
                && snap.centerOnlyAir()) {
            // Preserve centerOnlyAir even if border halo contains non-air blocks.
            ir.setCenterOnlyAir(true);
        }
        if (octantOpaqueHint >= 0) {
            ir.setOctantFullOpaque8Hint(octantOpaqueHint);
        } else if (optStates4096 != null) {
            ir.setOctantFullOpaque8Hint(
                    computeSectionOctantOpaque8(optStates4096, descriptors) & 0xFF);
        }
        return extractLod1Section(ir, descriptors, opticalState, emitTombstoneIfEmpty, allowFine1m);
    }

    private static ExtractedSection emitEmptyOutcome(
            long sectionKey, short minY, short maxY, boolean emitTombstoneIfEmpty) {
        if (!emitTombstoneIfEmpty) {
            return null;
        }
        VclodCodec.RegionEntry tombstoneRegion = tombstoneRegionEntry(sectionKey);
        VclodV5Codec.PageNodeEntry tombstoneNode =
                new VclodV5Codec.PageNodeEntry(
                        sectionKey,
                        (byte) 1,
                        (byte) 0,
                        (byte) 0,
                        (short) 0,
                        minY,
                        maxY,
                        EMPTY_INTS,
                        EMPTY_INTS,
                        EMPTY_INTS);
        return new ExtractedSection(tombstoneRegion, tombstoneNode, true);
    }
}
