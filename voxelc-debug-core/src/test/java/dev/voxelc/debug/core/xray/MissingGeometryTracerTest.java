package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Red/Green TDD test suite for {@link MissingGeometryTracer} covering all 4 mandatory drop causes
 * (Arena residency, Hi-Z OCCLUDED_LIST, Phase 1/2 32x32 tile bin membership, and Translucent /
 * CutoutAlphaMask bit=0 discard) plus nearer-depth competition and matched sanity check.
 */
final class MissingGeometryTracerTest {

    @Test
    void pinpointsSectionNotResidentInArena() {
        MissingGeometryTracer.TraceInput input =
                new MissingGeometryTracer.TraceInput(
                        640,
                        360,
                        20,
                        11,
                        3,
                        4,
                        -2,
                        -1, // ownerSlot unassigned -> not resident
                        false,
                        Set.of(),
                        Set.of(),
                        List.of(),
                        List.of(),
                        GeneralQuadLayout.LAYER_OPAQUE,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        0.05f,
                        true,
                        0.0f,
                        PrimId.EMPTY_VIS_PAYLOAD_40);

        MissingGeometryTracer.CausalTraceReport report = MissingGeometryTracer.trace(input);
        assertEquals(MissingGeometryTracer.DropCause.SECTION_NOT_RESIDENT, report.cause());
        assertTrue(report.markdownSummary().contains("SECTION_NOT_RESIDENT"));
    }

    @Test
    void pinpointsHiZOccludedSectionInOccludedList() {
        int ownerSlot = 42;
        MissingGeometryTracer.TraceInput input =
                new MissingGeometryTracer.TraceInput(
                        640,
                        360,
                        20,
                        11,
                        1,
                        4,
                        -1,
                        ownerSlot,
                        true,
                        Set.of(ownerSlot), // submitted in SECTION_ORDER
                        Set.of(ownerSlot), // placed into OCCLUDED_LIST and never recovered in
                        // Phase 2
                        List.of(),
                        List.of(),
                        GeneralQuadLayout.LAYER_OPAQUE,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        0.04f,
                        true,
                        0.0f,
                        PrimId.EMPTY_VIS_PAYLOAD_40);

        MissingGeometryTracer.CausalTraceReport report = MissingGeometryTracer.trace(input);
        assertEquals(MissingGeometryTracer.DropCause.HIZ_OCCLUDED, report.cause());
        assertTrue(report.markdownSummary().contains("OCCLUDED_LIST"));
    }

    @Test
    void pinpointsMissingFromPhase1AndPhase2TileBins() {
        int ownerSlot = 17;
        MissingGeometryTracer.TraceInput input =
                new MissingGeometryTracer.TraceInput(
                        640,
                        360,
                        20,
                        11,
                        0,
                        4,
                        0,
                        ownerSlot,
                        true,
                        Set.of(ownerSlot),
                        Set.of(), // NOT Hi-Z occluded
                        List.of(
                                PrimId.packStaticVoxel40(
                                        99, 1)), // Phase 1 tile bin has unrelated ownerSlot=99
                        List.of(
                                PrimId.packStaticGeneral40(
                                        88, 2)), // Phase 2 tile bin has unrelated ownerSlot=88
                        GeneralQuadLayout.LAYER_OPAQUE,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        0.05f,
                        true,
                        0.0f,
                        PrimId.EMPTY_VIS_PAYLOAD_40);

        MissingGeometryTracer.CausalTraceReport report = MissingGeometryTracer.trace(input);
        assertEquals(MissingGeometryTracer.DropCause.NOT_IN_TILE_BIN, report.cause());
        assertTrue(report.markdownSummary().contains("TILE_QUAD_INDICES"));
    }

    @Test
    void pinpointsTranslucentRoutingAndCutoutAlphaMaskEmptyDiscard() {
        int ownerSlot = 12;
        // Case D1: Translucent bin routing (intentionally does not write opaque VIS_BUFFER)
        MissingGeometryTracer.TraceInput translucentInput =
                new MissingGeometryTracer.TraceInput(
                        320,
                        180,
                        10,
                        5,
                        0,
                        4,
                        0,
                        ownerSlot,
                        true,
                        Set.of(ownerSlot),
                        Set.of(),
                        List.of(),
                        List.of(),
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                        0.05f,
                        true,
                        0.0f,
                        PrimId.EMPTY_VIS_PAYLOAD_40);

        MissingGeometryTracer.CausalTraceReport translucentReport =
                MissingGeometryTracer.trace(translucentInput);
        assertEquals(MissingGeometryTracer.DropCause.TRANSLUCENT_ROUTED, translucentReport.cause());

        // Translucent water over opaque seabed sharing the SAME ownerSlot must still report
        // TRANSLUCENT_ROUTED
        MissingGeometryTracer.TraceInput translucentOverSameSlot =
                new MissingGeometryTracer.TraceInput(
                        320,
                        180,
                        10,
                        5,
                        0,
                        4,
                        0,
                        ownerSlot,
                        true,
                        Set.of(ownerSlot),
                        Set.of(),
                        List.of(),
                        List.of(),
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                        0.05f,
                        false,
                        0.01f,
                        PrimId.packStaticVoxel40(ownerSlot, 11));
        assertEquals(
                MissingGeometryTracer.DropCause.TRANSLUCENT_ROUTED,
                MissingGeometryTracer.trace(translucentOverSameSlot).cause());

        // Case D2: Quad reached Phase 2 tile bin, but CutoutAlphaMask bit at hit UV is EMPTY
        // (bit=0)
        long cutoutPrim = PrimId.packStaticGeneral40(ownerSlot, 7);
        MissingGeometryTracer.TraceInput cutoutInput =
                new MissingGeometryTracer.TraceInput(
                        320,
                        180,
                        10,
                        5,
                        0,
                        4,
                        0,
                        ownerSlot,
                        true,
                        Set.of(ownerSlot),
                        Set.of(),
                        List.of(),
                        List.of(cutoutPrim),
                        GeneralQuadLayout.LAYER_CUTOUT,
                        MacroMaskHeaderLayout.MaskClassification.EMPTY,
                        0.05f,
                        true,
                        0.0f,
                        PrimId.EMPTY_VIS_PAYLOAD_40);

        MissingGeometryTracer.CausalTraceReport cutoutReport =
                MissingGeometryTracer.trace(cutoutInput);
        assertEquals(MissingGeometryTracer.DropCause.CUTOUT_ALPHA_MASK_EMPTY, cutoutReport.cause());
        assertTrue(cutoutReport.inPhase2TileBin());
    }

    @Test
    void detectsDepthLostToNearerPrimitiveAndMatchedOwnerSlot() {
        int expectedSlot = 12;
        int nearerSlot = 5;
        MissingGeometryTracer.TraceInput occludedByNearer =
                new MissingGeometryTracer.TraceInput(
                        640,
                        360,
                        20,
                        11,
                        0,
                        4,
                        0,
                        expectedSlot,
                        true,
                        Set.of(expectedSlot),
                        Set.of(),
                        List.of(PrimId.packStaticVoxel40(expectedSlot, 0)),
                        List.of(),
                        GeneralQuadLayout.LAYER_OPAQUE,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        0.02f, // expected far revZ
                        false,
                        0.15f,
                        PrimId.packStaticVoxel40(nearerSlot, 3)); // actual nearer revZ

        assertEquals(
                MissingGeometryTracer.DropCause.DEPTH_LOST_TO_NEARER_PRIMITIVE,
                MissingGeometryTracer.trace(occludedByNearer).cause());

        MissingGeometryTracer.TraceInput matched =
                new MissingGeometryTracer.TraceInput(
                        640,
                        360,
                        20,
                        11,
                        0,
                        4,
                        0,
                        expectedSlot,
                        true,
                        Set.of(expectedSlot),
                        Set.of(),
                        List.of(PrimId.packStaticVoxel40(expectedSlot, 0)),
                        List.of(),
                        GeneralQuadLayout.LAYER_OPAQUE,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        0.05f,
                        false,
                        0.05f,
                        PrimId.packStaticVoxel40(expectedSlot, 0));

        assertEquals(
                MissingGeometryTracer.DropCause.NO_MISSING_GEOMETRY,
                MissingGeometryTracer.trace(matched).cause());
    }
}
