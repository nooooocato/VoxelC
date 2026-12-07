package dev.voxelc.debug.core.xray;

import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PrimId;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Phase 1 &amp; Phase 2 causal reverse tracer pinpointing why CPU-expected geometry at top-left
 * screen coordinate {@code (x, y)} is absent from {@code VIS_BUFFER[x, y]}.
 *
 * <p>Evaluates pipeline stages in strict causal order:
 * <ol>
 *   <li>Arena residency ({@code TerrainCoordinator} / {@code VmaRegionArena} {@code ownerSlot})</li>
 *   <li>Active {@code SECTION_ORDER} submission vs. {@code OCCLUDED_LIST} Hi-Z culling</li>
 *   <li>Translucent Bin-1 routing (does not write opaque {@code VIS_BUFFER})</li>
 *   <li>Phase 1 &amp; Phase 2 {@code 32x32} tile {@code TILE_QUAD_INDICES} membership</li>
 *   <li>{@code CutoutAlphaMask} {@code EMPTY} ({@code bit=0}) alpha discard</li>
 *   <li>Nearer primitive depth competition ({@code actualRevZ > expectedRevZ})</li>
 * </ol>
 */
public final class MissingGeometryTracer {

    /** Canonical causal verdict for missing or mismatched geometry at {@code (x, y)}. */
    public enum DropCause {
        SECTION_NOT_RESIDENT,
        SECTION_NOT_SUBMITTED,
        HIZ_OCCLUDED,
        TRANSLUCENT_ROUTED,
        NOT_IN_TILE_BIN,
        CUTOUT_ALPHA_MASK_EMPTY,
        DEPTH_LOST_TO_NEARER_PRIMITIVE,
        RASTER_NOT_WRITTEN_UNKNOWN,
        NO_MISSING_GEOMETRY
    }

    /**
     * Pipeline evidence snapshot for tracing a CPU-expected hit in section
     * {@code (expectedSecX, expectedSecY, expectedSecZ)} at screen pixel {@code (pixelX, pixelY)}
     * inside {@code 32x32} tile {@code (tileX, tileY)}.
     */
    public record TraceInput(
            int pixelX,
            int pixelY,
            int tileX,
            int tileY,
            int expectedSecX,
            int expectedSecY,
            int expectedSecZ,
            int assignedOwnerSlot,
            boolean sectionActiveFlag,
            Set<Integer> submittedSectionSlots,
            Set<Integer> occludedListSlots,
            List<Integer> phase1TilePrimIds,
            List<Integer> phase2TilePrimIds,
            int expectedRenderLayer,
            CutoutAlphaMaskLayout.MaskClassification cutoutMaskClass,
            float expectedRevZ,
            boolean actualVisIsSky,
            float actualVisRevZ,
            int actualVisPrimId
    ) {
        public TraceInput {
            submittedSectionSlots = submittedSectionSlots != null ? Set.copyOf(submittedSectionSlots) : Set.of();
            occludedListSlots = occludedListSlots != null ? Set.copyOf(occludedListSlots) : Set.of();
            phase1TilePrimIds = phase1TilePrimIds != null ? List.copyOf(phase1TilePrimIds) : List.of();
            phase2TilePrimIds = phase2TilePrimIds != null ? List.copyOf(phase2TilePrimIds) : List.of();
            cutoutMaskClass = cutoutMaskClass != null
                    ? cutoutMaskClass
                    : CutoutAlphaMaskLayout.MaskClassification.INDETERMINATE;
        }
    }

    /** Structured causal trace verdict and compact human/agent-readable Markdown report. */
    public record CausalTraceReport(
            DropCause cause,
            int expectedOwnerSlot,
            boolean inSectionOrder,
            boolean inOccludedList,
            boolean inPhase1TileBin,
            boolean inPhase2TileBin,
            String explanation,
            String markdownSummary
    ) {
    }

    private MissingGeometryTracer() {
    }

    /** Traces {@code input} in strict pipeline stage order and returns a deterministic verdict. */
    public static CausalTraceReport trace(TraceInput in) {
        Objects.requireNonNull(in, "in");
        int slot = in.assignedOwnerSlot();

        // Translucent geometry is routed to Bin 1 (raster_translucent) and never writes opaque VIS_BUFFER,
        // even when opaque geometry behind it shares the same ownerSlot.
        if (slot >= 0 && in.sectionActiveFlag()
                && in.expectedRenderLayer() == GeneralQuadLayout.LAYER_TRANSLUCENT) {
            boolean inOrder = in.submittedSectionSlots().contains(slot);
            boolean inOccluded = in.occludedListSlots().contains(slot);
            boolean inP1 = containsOwnerSlot(in.phase1TilePrimIds(), slot);
            boolean inP2 = containsOwnerSlot(in.phase2TilePrimIds(), slot);
            return buildReport(DropCause.TRANSLUCENT_ROUTED, in, inOrder, inOccluded, inP1, inP2,
                    "Expected geometry is RENDER_LAYER_TRANSLUCENT (routed to Bin 1 K-buffer / raster_translucent, "
                            + "which intentionally does not write opaque VIS_BUFFER).");
        }

        if (!in.actualVisIsSky() && slot >= 0 && matchesOwnerSlot(in.actualVisPrimId(), slot)) {
            boolean inP1 = containsOwnerSlot(in.phase1TilePrimIds(), slot);
            boolean inP2 = containsOwnerSlot(in.phase2TilePrimIds(), slot);
            return buildReport(DropCause.NO_MISSING_GEOMETRY, in, true,
                    in.occludedListSlots().contains(slot), inP1, inP2,
                    "VIS_BUFFER[" + in.pixelX() + ", " + in.pixelY() + "] matches expected ownerSlot=" + slot + ".");
        }

        // Stage 1: Arena residency
        if (slot < 0 || !in.sectionActiveFlag()) {
            return buildReport(DropCause.SECTION_NOT_RESIDENT, in, false, false, false, false,
                    "Expected section (" + in.expectedSecX() + ", " + in.expectedSecY() + ", " + in.expectedSecZ()
                            + ") has no active resident ownerSlot in VmaRegionArena (slot=" + slot
                            + ", active=" + in.sectionActiveFlag() + ").");
        }

        boolean inOrder = in.submittedSectionSlots().contains(slot);
        boolean inOccluded = in.occludedListSlots().contains(slot);
        boolean inP1 = containsOwnerSlot(in.phase1TilePrimIds(), slot);
        boolean inP2 = containsOwnerSlot(in.phase2TilePrimIds(), slot);

        // Stage 2: Hi-Z OCCLUDED_LIST & SECTION_ORDER submission
        if (inOccluded && !inP2) {
            return buildReport(DropCause.HIZ_OCCLUDED, in, inOrder, true, inP1, false,
                    "ownerSlot=" + slot + " was placed into OCCLUDED_LIST during Phase 1 Hi-Z culling and "
                            + "did not emit into tile (" + in.tileX() + ", " + in.tileY() + ") during Phase 2.");
        }
        if (!inOrder && !inP1 && !inP2) {
            return buildReport(DropCause.SECTION_NOT_SUBMITTED, in, false, false, false, false,
                    "ownerSlot=" + slot + " is resident in Arena but absent from active SECTION_ORDER "
                            + "(CPU frustum culled or beyond retention/sort cutoff).");
        }

        // Stage 4: Phase 1 / Phase 2 32x32 tile bin membership
        if (!inP1 && !inP2) {
            return buildReport(DropCause.NOT_IN_TILE_BIN, in, inOrder, inOccluded, false, false,
                    "ownerSlot=" + slot + " was submitted without Hi-Z rejection, yet neither Phase 1 nor Phase 2 "
                            + "TILE_QUAD_INDICES for 32x32 tile (" + in.tileX() + ", " + in.tileY()
                            + ") contains any primitive from ownerSlot=" + slot
                            + " (quad frustum/backface/Micro-LOD culled or tile overflow).");
        }

        // Stage 5: CutoutAlphaMask bit=0 discard
        if (in.expectedRenderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                && in.cutoutMaskClass() == CutoutAlphaMaskLayout.MaskClassification.EMPTY) {
            return buildReport(DropCause.CUTOUT_ALPHA_MASK_EMPTY, in, inOrder, inOccluded, inP1, inP2,
                    "ownerSlot=" + slot + " reached tile (" + in.tileX() + ", " + in.tileY()
                            + "), but CutoutAlphaMask bit at hit UV is EMPTY (bit=0 alpha discard).");
        }

        // Stage 6: Lost depth race to nearer primitive in VIS_BUFFER
        if (!in.actualVisIsSky() && in.actualVisRevZ() > in.expectedRevZ()) {
            return buildReport(DropCause.DEPTH_LOST_TO_NEARER_PRIMITIVE, in, inOrder, inOccluded, inP1, inP2,
                    String.format(Locale.ROOT,
                            "VIS_BUFFER[%d, %d] holds nearer primId=0x%08X (revZ=%.6f > expected=%.6f).",
                            in.pixelX(), in.pixelY(), in.actualVisPrimId(), in.actualVisRevZ(), in.expectedRevZ()));
        }

        return buildReport(DropCause.RASTER_NOT_WRITTEN_UNKNOWN, in, inOrder, inOccluded, inP1, inP2,
                "ownerSlot=" + slot + " reached tile (" + in.tileX() + ", " + in.tileY()
                        + ") without Hi-Z or CutoutAlphaMask EMPTY rejection, yet did not win VIS_BUFFER["
                        + in.pixelX() + ", " + in.pixelY() + "] (check edge-equation coverage or alpha test).");
    }

    private static boolean containsOwnerSlot(List<Integer> primIds, int expectedSlot) {
        for (int primId : primIds) {
            if (matchesOwnerSlot(primId, expectedSlot)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesOwnerSlot(int primId, int expectedSlot) {
        int st = PrimId.streamType(primId);
        return (st == PrimId.STREAM_STATIC_VOXEL_8B || st == PrimId.STREAM_STATIC_GENERAL_80B)
                && PrimId.ownerSlot(primId) == expectedSlot;
    }

    private static CausalTraceReport buildReport(
            DropCause cause, TraceInput in,
            boolean inOrder, boolean inOccluded, boolean inP1, boolean inP2,
            String explanation) {
        String md = String.format(Locale.ROOT,
                "### Missing Geometry Causal Trace (%d, %d) Tile (%d, %d)\n"
                        + "- **Verdict**: `%s`\n"
                        + "- **Expected Section**: `(%d, %d, %d)` -> `ownerSlot=%d` (active=`%s`)\n"
                        + "- **Stage Checkpoints**: `SECTION_ORDER=%s` | `OCCLUDED_LIST=%s` | "
                        + "`Phase1 TILE_QUAD_INDICES=%s` | `Phase2 TILE_QUAD_INDICES=%s`\n"
                        + "- **Detail**: %s\n",
                in.pixelX(), in.pixelY(), in.tileX(), in.tileY(), cause.name(),
                in.expectedSecX(), in.expectedSecY(), in.expectedSecZ(),
                in.assignedOwnerSlot(), in.sectionActiveFlag(),
                inOrder, inOccluded, inP1, inP2, explanation);
        return new CausalTraceReport(cause, in.assignedOwnerSlot(), inOrder, inOccluded, inP1, inP2, explanation, md);
    }
}
