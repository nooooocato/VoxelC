package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for:
 *
 * <ul>
 *   <li>(A1) Pre-freeze {@code inActiveTrail == true} missing inside-RD column must NEVER be waived
 *       as {@code vanillaUnloadedOrUngeneratedColumns} or bypassed by {@code
 *       explicitlyUngenerated}.
 *   <li>(A2) Missing baked {@code LOD 2} ring at {@code cheb = 22..36} must STRICTLY fail {@code
 *       seamMoatSkyPixelCount > 0} and {@code passed == false}, whether supplied with {@code
 *       hasVclodData = true} or falling outside a shorter supplied {@code input.columns()} scan
 *       envelope.
 * </ul>
 */
@Tag("fast")
final class FrozenAuditProvenanceAndFarRingMoatRegressionTest {

    @Test
    void activeTrailMissingInsideRdColumnMustFailAndNeverBeWaivedAsVanillaUngenerated() {
        int w = 640;
        int h = 360;
        int slots = 16;
        int rd = 8;
        // Camera at (8, 175, 8) looking +Z steeply downward (pitch=60 deg) so the center sky hole
        // ray intersects y=56 around z = 8 + 119/tan(60) = 76.7m -> cz = 4 (strictly inside RD=8).
        byte[] uFrame = buildUFrame(w, h, 0.0, 60.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        for (int cz = 0; cz <= 8; cz++) {
            if (cz == 4) {
                continue; // Missing inside-RD column (0, 4) in VRAM!
            }
            writeMeta(mb, 1 + cz, 0, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        }

        // Column (0, 4) was inActiveTrail=true (pre-freeze live chunk!), even if a buggy caller
        // marked serverChunkGenerated=false; it must NEVER be excused as vanilla-ungenerated or
        // bypass interior sky-hole detection via explicitlyUngenerated.
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = new ArrayList<>();
        for (int cz = 0; cz <= 8; cz++) {
            if (cz == 4) {
                cols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0,
                                cz,
                                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                false,
                                false,
                                false,
                                0,
                                true,
                                false,
                                false,
                                false));
            } else {
                cols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, cz, 4, true, true, false, 0, true, false, true, true));
            }
        }

        // 50x40 = 2,000 px open inside-RD sky hole centered at screen center (x=295..344,
        // y=160..199) whose rays pierce cz=4!
        CaptureSnapshot holeSnap =
                buildSnapshotWithRectHole(w, h, uFrame, metas, 1, 295, 345, 160, 200);
        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                holeSnap, 8.0, 175.0, 8.0, rd, 144.0, slots, cols, -1, null, false,
                                null, false, true));

        assertFalse(
                report.passed(),
                "Missing pre-freeze inActiveTrail inside-RD column must fail audit: " + report);
        assertEquals(
                0,
                report.transitionBand().vanillaUnloadedOrUngeneratedColumns(),
                "inActiveTrail=true column must NEVER be waived as"
                        + " vanillaUnloadedOrUngeneratedColumns");
        assertTrue(
                report.transitionBand().missingColumns() > 0,
                "Missing inActiveTrail=true column must be counted in missingColumns");
        assertTrue(
                report.interiorSkyHolePixelCount() + report.seamMoatSkyPixelCount() >= 2000,
                "Inside-RD sky hole over inActiveTrail=true column must NOT be waived as pinhole");
        assertEquals(0, report.pinholeSkyPixelCount());

        // Also verify direct FrontierRayAuditor path: liveLoaded=true, lightReady=true,
        // inActiveTrail=true column (e.g. State.DISPATCHED pre-freeze missing GPU upload) must fail
        // with interiorSkyHolePixelCount == 2000 and missingColumns == 1!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> dispatchedCols = new ArrayList<>();
        for (int cz = 0; cz <= 8; cz++) {
            dispatchedCols.add(
                    new FrameVramAuditAnalyzer.ColumnAuditInfo(
                            0, cz, 4, true, true, false, 0, true, false, true, true));
        }
        FrameVramAuditAnalyzer.AuditReport dispatchedRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                holeSnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                dispatchedCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                true));
        assertFalse(dispatchedRep.passed());
        assertEquals(0, dispatchedRep.transitionBand().vanillaUnloadedOrUngeneratedColumns());
        assertEquals(1, dispatchedRep.transitionBand().missingColumns());
        assertEquals(2000, dispatchedRep.interiorSkyHolePixelCount());
        assertEquals(0, dispatchedRep.pinholeSkyPixelCount());

        // Contrast: when checkUnbakedMoats=false and a never-visited, never-baked column inside RD
        // was generated on the integrated server while frozen (!liveLoaded, !hasVclodData,
        // !inActiveTrail, serverChunkGenerated=true), FrontierRayAuditor must not false-fail it as
        // a VoxelC hole, while checkUnbakedMoats=true in the transition band MUST still fail!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> serverGenWhileFrozenCols = new ArrayList<>();
        for (int cz = 0; cz <= 8; cz++) {
            for (int cx = -2; cx <= 2; cx++) {
                if (cz >= 3 && cz <= 6) {
                    serverGenWhileFrozenCols.add(
                            new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                    cx,
                                    cz,
                                    WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                    false,
                                    false,
                                    false,
                                    0,
                                    false,
                                    false,
                                    false,
                                    true));
                } else if (cx == 0) {
                    serverGenWhileFrozenCols.add(
                            new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                    cx, cz, 4, true, true, false, 0, true, false, true, true));
                }
            }
        }
        byte[] serverOnlyMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer smb = ByteBuffer.wrap(serverOnlyMetas).order(ByteOrder.LITTLE_ENDIAN);
        for (int cz = 0; cz <= 8; cz++) {
            if (cz >= 3 && cz <= 6) {
                continue;
            }
            writeMeta(smb, 1 + cz, 0, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        }
        CaptureSnapshot serverOnlyHoleSnap =
                buildSnapshotWithRectHole(w, h, uFrame, serverOnlyMetas, 1, 295, 345, 160, 200);
        FrameVramAuditAnalyzer.AuditReport frozenClientUnloadedRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                serverOnlyHoleSnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                serverGenWhileFrozenCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                true));
        assertTrue(
                frozenClientUnloadedRep.passed(),
                "Never-loaded, never-visited server-only column under checkUnbakedMoats=false must"
                        + " pass cleanly: "
                        + frozenClientUnloadedRep);
    }

    @Test
    void insideRdUnuploadedTopSectionOverMacroLodClassifiesAsInsideRdMacroNotMissingColumn() {
        int w = 640;
        int h = 360;
        int slots = 16;
        int rd = 8;
        byte[] uFrame = buildUFrame(w, h, 0.0, 35.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        // Column (0, 4) has topNonAirSy=4, covered cleanly at sy=3 by LOD 2 (no L2 geometry in
        // sy=4 yet because sy=4 only holds thin foliage/surface tip).
        writeMeta(mb, 1, 0, 3, 4, 16, 2, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // Solid sunlit terrain pixels across viewport (0 sky holes).
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                vb.putLong(VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE, vis);
                int off = (gpuY * w + x) * 4;
                trans[off] = 90;
                trans[off + 1] = (byte) 150;
                trans[off + 2] = 90;
                trans[off + 3] = (byte) 255;
            }
        }
        CaptureSnapshot snap = makeSnapshot("macro_top_sy", w, h, uFrame, metas, visBytes, trans);

        // Case A: topSurfaceL0Known=false (L0 not yet uploaded during 75 m/s flight) ->
        // must classify as INSIDE_RD_VRAM_MACRO_LOD (0 missingColumns, raw passed=false so settled
        // audits still fail!).
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> pendingL0Cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 4, 4, true, true, true, 0, false, false, false, true));
        FrameVramAuditAnalyzer.AuditReport pendingRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                pendingL0Cols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                true));
        assertEquals(
                0,
                pendingRep.transitionBand().missingColumns(),
                "Unuploaded topSy over resident LOD 2 bestSlot must classify as"
                        + " INSIDE_RD_VRAM_MACRO_LOD rather than MISSING_TOP_SURFACE_SECTION: "
                        + pendingRep.transitionBand());
        assertEquals(1, pendingRep.transitionBand().insideRdVramMacroColumns());
        assertFalse(
                pendingRep.passed(),
                "Raw frame audit must still report passed=false so settled audits fail on"
                        + " INSIDE_RD_VRAM_MACRO_LOD");

        // Case B (positive control): topSurfaceL0Known=true -> L0 claimed topSy uploaded, yet
        // topSlot is null -> MUST still fail as MISSING_TOP_SURFACE_SECTION_IN_VRAM!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> knownL0Cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 4, 4, true, true, true, 0, true, false, true, true));
        FrameVramAuditAnalyzer.AuditReport knownRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                knownL0Cols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                true));
        assertEquals(
                1,
                knownRep.transitionBand().missingColumns(),
                "Column with topSurfaceL0Known=true and null topSlot must still fail"
                        + " missingColumns");
        assertFalse(knownRep.passed());
    }

    @Test
    void missingBakedLod2RingAtCheb22To36FailsSeamMoatEvenOutsideShorterColumnScanEnvelope() {
        int w = 640;
        int h = 360;
        int slots = 512;
        int rd = 8;
        // Camera at (8, 175, 8) looking +Z at pitch=15 deg down:
        // Moat pixels at x=245..394 (150px), y=170..194 (25px) = 3,750 px pass cleanly over
        // cx=-6..+6, cz=0..21 (all in VRAM) and intersect y=56 strictly inside cz=23..33
        // (cheb=23..33, squarely inside the missing baked LOD 2 ring cheb=22..36!).
        byte[] uFrame = buildUFrame(w, h, 0.0, 15.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        int nextSlot = 1;
        int lod0Slot = nextSlot;
        for (int cz = 0; cz <= 8; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                writeMeta(mb, nextSlot++, cx, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        for (int cz = 9; cz <= 21; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                writeMeta(mb, nextSlot++, cx, 4, cz, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        // Gap at cz = 22..36 (MISSING baked LOD 2 ring in VRAM!).
        // Far LOD 3 ring present in VRAM at cz = 40..47 (nodeShift = 3 covers 8x8 chunks).
        int lod3Slot = nextSlot;
        for (int cx = -16; cx <= 8; cx += 8) {
            writeMeta(
                    mb,
                    nextSlot++,
                    cx,
                    0,
                    40,
                    16,
                    3,
                    SectionMetaLayout.FLAG_ACTIVE | (3 << SectionMetaLayout.NODE_SHIFT_BIT_OFFSET),
                    0xF0);
        }

        // Paint: y=0..109 top sky, y=110..169 far LOD 3 macro, y=170..194 LARGE 150x25=3750 px
        // East African Rift / seam moat band centered at x=245..394, y=195..359 near LOD 0/1.
        CaptureSnapshot moatSnap = buildMoatSnapshot(w, h, uFrame, metas, lod0Slot, lod3Slot);

        // Sub-case A: columns only covers cheb = 0..20 (simulating scanRadius = min(rd+12, 44) =
        // 20), so cz = 22..36 has info == null and vramLod == null!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> shortScanCols = new ArrayList<>();
        for (int cz = 0; cz <= 8; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                shortScanCols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx, cz, 4, true, true, true, 0, true));
            }
        }
        for (int cz = 9; cz <= 20; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                shortScanCols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx, cz, 4, false, false, true, 0, true));
            }
        }

        FrameVramAuditAnalyzer.AuditReport shortScanRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                moatSnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                shortScanCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                false));
        assertFalse(
                shortScanRep.passed(),
                "Missing LOD 2 ring at cheb=22..36 outside shorter column scan envelope must NOT"
                        + " be waived as virgin frontier: "
                        + shortScanRep);
        assertTrue(
                shortScanRep.seamMoatSkyPixelCount() >= 3750,
                "Expected >= 3750 seam moat pixels for missing LOD 2 ring, got "
                        + shortScanRep.seamMoatSkyPixelCount());

        // Sub-case B: columns covers cheb = 0..48 with hasVclodData=true at cz = 22..36 (baked on
        // disk, missing from VRAM).
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> fullScanCols = new ArrayList<>(shortScanCols);
        for (int cz = 21; cz <= 47; cz++) {
            for (int cx = -12; cx <= 12; cx++) {
                fullScanCols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx,
                                cz,
                                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                false,
                                false,
                                true,
                                0,
                                false));
            }
        }
        FrameVramAuditAnalyzer.AuditReport fullScanRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                moatSnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                fullScanCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                false));
        assertFalse(
                fullScanRep.passed(),
                "Missing baked LOD 2 ring with hasVclodData=true at cheb=22..36 must fail: "
                        + fullScanRep);
        assertTrue(
                fullScanRep.seamMoatSkyPixelCount() >= 3750,
                "Expected >= 3750 seam moat pixels with persisted hasVclodData=true, got "
                        + fullScanRep.seamMoatSkyPixelCount());

        // Sub-case C: explicit columnScanRadius=20 (matching inner live scan) also strictly
        // refuses to waive cheb=22..36 even if NO L3 ring exists behind it!
        FrameVramAuditAnalyzer.AuditReport explicitCapRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                moatSnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                shortScanCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                false,
                                8.0,
                                175.0,
                                8.0,
                                20));
        assertFalse(
                explicitCapRep.passed(),
                "Explicit columnScanRadius=20 must NOT waive gap at cheb=22..36 beyond scan"
                        + " envelope");
        assertTrue(explicitCapRep.seamMoatSkyPixelCount() >= 3750);

        // Positive control: explicit columnScanRadius=48 on truly virgin terrain past cheb=20
        // (no L3 behind it, no hasVclodData beyond cz=20) MUST still pass cleanly!
        byte[] virginMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer vmb = ByteBuffer.wrap(virginMetas).order(ByteOrder.LITTLE_ENDIAN);
        int vs = 1;
        for (int cz = 0; cz <= 8; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                writeMeta(vmb, vs++, cx, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        int vMacroSlot = vs;
        for (int cz = 9; cz <= 20; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                writeMeta(vmb, vs++, cx, 4, cz, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        CaptureSnapshot virginSnap = buildMoatSnapshot(w, h, uFrame, virginMetas, 1, vMacroSlot);
        FrameVramAuditAnalyzer.AuditReport virginRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                virginSnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                shortScanCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                false,
                                8.0,
                                175.0,
                                8.0,
                                48));
        assertTrue(
                virginRep.passed(),
                "Legitimate virgin frontier verified inside columnScanRadius=48 must still pass: "
                        + virginRep);
        assertEquals(0, virginRep.seamMoatSkyPixelCount());
        assertEquals(0, virginRep.interiorSkyHolePixelCount());
    }

    @Test
    void undersideOuterWorldEdgeSkyDoesNotFalseFailHolePxWhileInteriorBedrockCrackStillFails() {
        int w = 640;
        int h = 360;
        int rd = 8;
        int slots = 256;

        // 1. Underside camera at y=-78 looking up at pitch=-40 deg (yaw=0 -> +Z).
        //    Bottom-right sky (x=540..639, y=315..359) sits below h/2 with shallow upward/sub-void
        //    rays that exit OUTSIDE the loaded bedrock footprint (cx in [-2..2], cz in [-2..2])
        //    into virgin terrain (cz=3..13), even if a distant island exists at cz=14..16 whose
        //    terrain top lies well below the rising open-sky ray.
        byte[] uFrameEdge = buildUFrame(w, h, 0.0, -40.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        int nextSlot = 1;
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = new ArrayList<>();
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                writeMeta(mb, nextSlot++, cx, -4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
                writeMeta(mb, nextSlot++, cx, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
                cols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx, cz, 4, true, true, false, 0, true, false, true, true));
            }
        }
        // Virgin perimeter around the loaded footprint
        for (int cx = -10; cx <= 10; cx++) {
            for (int cz = -10; cz <= 18; cz++) {
                if (Math.abs(cx) <= 2 && Math.abs(cz) <= 2) {
                    continue;
                }
                if (cz >= 14 && cz <= 16 && Math.abs(cx) <= 8) {
                    writeMeta(
                            mb, nextSlot++, cx, -4, cz, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
                    cols.add(
                            new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                    cx, cz, 2, false, false, true, 0, false, false, false, true));
                } else {
                    cols.add(
                            new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                    cx,
                                    cz,
                                    WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                    false,
                                    false,
                                    false,
                                    0,
                                    false,
                                    false,
                                    false,
                                    false));
                }
            }
        }

        CaptureSnapshot outerEdgeSnap =
                buildSnapshotWithRectHole(w, h, uFrameEdge, metas, 1, 540, 639, 315, 359);
        FrameVramAuditAnalyzer.AuditReport outerEdgeRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                outerEdgeSnap,
                                8.0,
                                -78.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                cols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                true,
                                8.0,
                                175.0,
                                8.0,
                                48));
        assertEquals(
                0,
                outerEdgeRep.interiorSkyHolePixelCount(),
                "Underside outer world-edge sky past virgin perimeter must NOT fail as holePx: "
                        + outerEdgeRep);
        assertTrue(
                outerEdgeRep.passed(),
                "Underside solid bedrock with outer virgin sky must pass: " + outerEdgeRep);

        // 2. Positive control: true interior bedrock crack directly overhead (column (0, 1) is
        //    liveLoaded + inActiveTrail with NO VRAM slot!) MUST still fail holePx > 0!
        byte[] uFrameHole = buildUFrame(w, h, 0.0, -55.0, 70.0, slots);
        byte[] crackMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer cmb = ByteBuffer.wrap(crackMetas).order(ByteOrder.LITTLE_ENDIAN);
        int cs = 1;
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                if (cx == 0 && cz == 1) {
                    continue; // Missing VRAM slot -> real interior bedrock hole!
                }
                writeMeta(cmb, cs++, cx, -4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        CaptureSnapshot crackSnap =
                buildSnapshotWithRectHole(w, h, uFrameHole, crackMetas, 1, 290, 350, 150, 210);
        FrameVramAuditAnalyzer.AuditReport crackRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                crackSnap, 8.0, -78.0, 8.0, rd, 144.0, slots, cols, -1, null, false,
                                null, false, true, 8.0, 175.0, 8.0, 48));
        assertTrue(
                crackRep.interiorSkyHolePixelCount() > 0,
                "True interior overhead bedrock crack MUST still fail holePx > 0: " + crackRep);
        assertFalse(crackRep.passed(), "True interior bedrock crack must fail audit");
    }

    @Test
    void checkUnbakedMoatsWaivesFarVirginBayOverPartialL2WhileFailingNearTrailAndBakedL2Gaps() {
        int w = 640;
        int h = 360;
        int slots = 512;
        int rd = 8;
        // Camera at (8, 175, 8) looking +Z at pitch=15 deg down:
        // Sky gap at x=245..394, y=170..194 pierces cz=23..33 (cheb=23..33, far beyond RD+4=12),
        // overlapped by partially-baked L2 super-nodes (shift=2) covering cz=24..35 while exact
        // column scan (columnScanRadius=48) proves cz=22..36 has hasVclodData=false (virgin bay!).
        byte[] uFrame = buildUFrame(w, h, 0.0, 15.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        int s = 1;
        for (int cz = 0; cz <= 8; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                writeMeta(mb, s++, cx, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        for (int cz = 9; cz <= 21; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                writeMeta(mb, s++, cx, 4, cz, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            }
        }
        // Partially-baked L2 super-nodes overlap cz=24..35 (causing colMinLod=2 in virgin bay!).
        int l2Slot = s;
        for (int cz = 24; cz <= 32; cz += 4) {
            for (int cx = -8; cx <= 4; cx += 4) {
                writeMeta(
                        mb,
                        s++,
                        cx,
                        0,
                        cz,
                        16,
                        2,
                        SectionMetaLayout.FLAG_ACTIVE
                                | (2 << SectionMetaLayout.NODE_SHIFT_BIT_OFFSET),
                        0xF0);
            }
        }
        for (int cx = -16; cx <= 8; cx += 8) {
            writeMeta(
                    mb,
                    s++,
                    cx,
                    0,
                    40,
                    16,
                    3,
                    SectionMetaLayout.FLAG_ACTIVE | (3 << SectionMetaLayout.NODE_SHIFT_BIT_OFFSET),
                    0xF0);
        }
        CaptureSnapshot baySnap = buildMoatSnapshot(w, h, uFrame, metas, 1, l2Slot);

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> virginBayCols = new ArrayList<>();
        for (int cz = 0; cz <= 21; cz++) {
            for (int cx = -6; cx <= 6; cx++) {
                virginBayCols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx, cz, 4, cz <= 8, cz <= 8, true, 0, cz <= 8));
            }
        }
        // Under checkUnbakedMoats=true with columnScanRadius=48, far virgin bay (cz=22..36 has NO
        // hasVclodData and is strictly outside RD+4 moat radius) MUST be waived cleanly!
        FrameVramAuditAnalyzer.AuditReport virginBayRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                baySnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                virginBayCols,
                                -1,
                                null,
                                false,
                                null,
                                true,
                                false,
                                8.0,
                                175.0,
                                8.0,
                                48));
        assertTrue(
                virginBayRep.passed(),
                "Far virgin bay inside partially-baked L2 under checkUnbakedMoats=true must pass: "
                        + virginBayRep);
        assertEquals(0, virginBayRep.interiorSkyHolePixelCount());
        assertEquals(0, virginBayRep.seamMoatSkyPixelCount());

        // Enclosed bay test: add baked far wall at cz=37..47 behind the virgin bay so grazing rays
        // cross y=62.89 inside virgin cz=22..36 and reach surfaceFloorY=48 inside the baked wall!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> enclosedBayCols =
                new ArrayList<>(virginBayCols);
        for (int cz = 37; cz <= 47; cz++) {
            for (int cx = -16; cx <= 16; cx++) {
                enclosedBayCols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx,
                                cz,
                                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                false,
                                false,
                                true,
                                0,
                                false));
            }
        }
        FrameVramAuditAnalyzer.AuditReport enclosedBayRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                baySnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                enclosedBayCols,
                                -1,
                                null,
                                false,
                                null,
                                true,
                                false,
                                8.0,
                                175.0,
                                8.0,
                                48));
        assertTrue(
                enclosedBayRep.passed(),
                "Enclosed virgin ocean bay backed by distant baked L3 wall must still pass: "
                        + enclosedBayRep);

        // Negative control: if cz=22..36 actually HAS persisted .vclod5 data (hasVclodData=true)
        // missing from VRAM (e.g. broken L2 ring), checkUnbakedMoats=true MUST still fail!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> bakedGapCols = new ArrayList<>(virginBayCols);
        for (int cz = 22; cz <= 36; cz++) {
            for (int cx = -8; cx <= 8; cx++) {
                bakedGapCols.add(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx,
                                cz,
                                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                false,
                                false,
                                true,
                                0,
                                false));
            }
        }
        FrameVramAuditAnalyzer.AuditReport bakedGapRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                baySnap,
                                8.0,
                                175.0,
                                8.0,
                                rd,
                                144.0,
                                slots,
                                bakedGapCols,
                                -1,
                                null,
                                false,
                                null,
                                true,
                                false,
                                8.0,
                                175.0,
                                8.0,
                                48));
        assertFalse(
                bakedGapRep.passed(),
                "Baked far-ring gap (hasVclodData=true) must still fail under"
                        + " checkUnbakedMoats=true");
        assertTrue(
                bakedGapRep.interiorSkyHolePixelCount() + bakedGapRep.seamMoatSkyPixelCount()
                        >= 3750);
    }

    private static byte[] buildUFrame(
            int w, int h, double yawDeg, double pitchDeg, double fovDeg, int activeSlots) {
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        float dirX = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float dirY = (float) (-Math.sin(pitchRad));
        float dirZ = (float) (Math.cos(yawRad) * Math.cos(pitchRad));
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, dirX, dirY, dirZ, 0.0f, 1.0f, 0.0f);
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(fovDeg),
                                (float) w / h,
                                0.05f,
                                1024.0f,
                                true);
        float[] vpMat = new float[16];
        new Matrix4f(proj).mul(view).get(vpMat);
        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, vpMat[i]);
        }
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, activeSlots);
        return uFrame;
    }

    private static CaptureSnapshot buildSnapshotWithRectHole(
            int w,
            int h,
            byte[] uFrame,
            byte[] metas,
            int lod0Slot,
            int x0,
            int x1,
            int y0,
            int y1) {
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(lod0Slot, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                boolean sky = sy < 40 || (x >= x0 && x < x1 && sy >= y0 && sy < y1);
                if (!sky) {
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            lod0Vis);
                }
                int off = (gpuY * w + x) * 4;
                trans[off] = 90;
                trans[off + 1] = (byte) 150;
                trans[off + 2] = 90;
                trans[off + 3] = (byte) 255;
            }
        }
        return makeSnapshot("active_trail_hole_test", w, h, uFrame, metas, visBytes, trans);
    }

    private static CaptureSnapshot buildMoatSnapshot(
            int w, int h, byte[] uFrame, byte[] metas, int lod0Slot, int lod3Slot) {
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(lod0Slot, 1));
        long lod3Vis = VisBuffer64.pack(0.9f, PrimId.packStaticVoxel40(lod3Slot, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                long vis = 0L;
                if (sy >= 110 && sy < 170) {
                    vis = lod3Vis;
                } else if (sy >= 170 && sy < 195) {
                    boolean inMoat = x >= 245 && x < 395;
                    vis = inMoat ? 0L : lod3Vis;
                } else if (sy >= 195) {
                    vis = lod0Vis;
                }
                if (vis != 0L) {
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE, vis);
                }
                int off = (gpuY * w + x) * 4;
                trans[off] = 90;
                trans[off + 1] = (byte) 150;
                trans[off + 2] = 90;
                trans[off + 3] = (byte) 255;
            }
        }
        return makeSnapshot("lod2_ring_moat_test", w, h, uFrame, metas, visBytes, trans);
    }

    private static CaptureSnapshot makeSnapshot(
            String label,
            int w,
            int h,
            byte[] uFrame,
            byte[] metas,
            byte[] visBytes,
            byte[] trans) {
        return new CaptureSnapshot(
                label,
                CapturePreset.STAGE_STRIP,
                1L,
                w,
                h,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                1,
                false,
                false,
                Map.of(CaptureStage.AFTER_TRANSLUCENT, trans),
                Map.of(),
                visBytes,
                null,
                Map.of(),
                Map.of(),
                null,
                null,
                0L,
                null,
                Map.of(
                        FrameVramAuditAnalyzer.SLICE_U_FRAME,
                        uFrame,
                        FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                        metas));
    }

    private static void writeMeta(
            ByteBuffer mb,
            int slot,
            int sx,
            int sy,
            int sz,
            int voxelQuads,
            int lod,
            int flags,
            int uniformLightByte) {
        SectionMetaLayout.writeTo(
                new SectionMetaLayout.SectionMeta(
                        sx,
                        sy,
                        sz,
                        0,
                        voxelQuads,
                        0,
                        0,
                        0,
                        (lod & SectionMetaLayout.LOD_MASK) | flags,
                        -1,
                        0,
                        0,
                        0,
                        0,
                        0,
                        uniformLightByte & 0xFF),
                mb,
                slot * SectionMetaLayout.BYTE_SIZE);
    }
}
