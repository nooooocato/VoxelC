package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java {@code L0} tests for {@link FrameVramAuditAnalyzer} verifying zero-blind-spot detection
 * of inside-RD macro contamination, sunlit black sections, enclosed sky holes, horizontal LOD
 * moats, and {@code [RD-2, RD+2]} transition-band VRAM residency defects.
 */
final class FrameVramAuditAnalyzerTest {

    @Test
    void detectsInsideRdMacroBlackSectionInteriorHoleMoatAndMissingVramColumn() {
        int w = 64;
        int h = 64;
        int slots = 16;

        // Build SECTION_METAS (16 slots x 64B):
        // slot 1: near LOD 0 sunlit ocean at (2, 3, 0) [cheb=2, inside RD=8]
        // slot 2: CONTAMINATED LOD 2 inside RD at (3, 3, 0) [cheb=3, inside RD=8]
        // slot 3: BLACK poisoned LOD 2 section at (10, 3, 0) [cheb=10, uniformLight=0x00]
        // slot 4: healthy sunlit far LOD 2 at (12, 3, 0) [cheb=12]
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(
                mb,
                1,
                2,
                3,
                0,
                12,
                0,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_HAS_TRANSLUCENT,
                0xF0);
        writeMeta(
                mb,
                2,
                3,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);
        writeMeta(
                mb,
                3,
                10,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0x00);
        writeMeta(
                mb,
                4,
                12,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer.wrap(uFrame)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 4);

        byte[] secOrder = new byte[slots * 4];
        ByteBuffer ob = ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN);
        ob.putInt(0, 1).putInt(4, 2).putInt(8, 3).putInt(12, 4);

        byte[] occluded = new byte[(slots + 1) * 4];
        ByteBuffer occBuf = ByteBuffer.wrap(occluded).order(ByteOrder.LITTLE_ENDIAN);
        occBuf.putInt(0, 1).putInt(4, 3); // slot 3 marked occluded in phase 1

        // Build VIS_BUFFER (linear W*H*8B) + AFTER_BLIT_OPAQUE + AFTER_TRANSLUCENT (RGBA8)
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] opaque = new byte[w * h * 4];
        byte[] trans = new byte[w * h * 4];

        // Screen layout (screenY: 0=top sky -> 63=bottom foreground):
        // y 0..9:   exterior sky
        // y 10..21: far sunlit macro LOD 2 (slot 4)
        // y 22..24: FULL-WIDTH LOD 0 <-> LOD 2 MOAT (sky across all x=0..63 -> 192 px!)
        // y 25..63: foreground sunlit LOD 0 (slot 1), EXCEPT:
        //   - x 4..11,  y 28..35 (64 px): slot 2 (contaminated LOD 2 inside RD=8!)
        //   - x 20..27, y 28..35 (64 px): slot 3 (pitch-black RGB=(0,0,0)!)
        //   - x 40..47, y 32..39 (64 px): enclosed interior sky hole!
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = 0;
                int r = 130, g = 180, b = 240;
                boolean waterMod = false;
                if (sy >= 10 && sy <= 21) {
                    slot = 4;
                    r = 70;
                    g = 130;
                    b = 190;
                } else if (sy >= 25) {
                    if (x >= 4 && x <= 11 && sy >= 28 && sy <= 35) {
                        slot = 2;
                        r = 80;
                        g = 140;
                        b = 200;
                    } else if (x >= 20 && x <= 27 && sy >= 28 && sy <= 35) {
                        slot = 3;
                        r = 1;
                        g = 1;
                        b = 1; // pitch black!
                    } else if (x >= 40 && x <= 47 && sy >= 32 && sy <= 39) {
                        slot = 0; // enclosed interior sky hole!
                    } else {
                        slot = 1;
                        r = 60;
                        g = 150;
                        b = 210;
                        waterMod = true;
                    }
                }
                int idx = gpuY * w + x;
                if (slot > 0) {
                    long payload = PrimId.packStaticVoxel40(slot, 1);
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(visIdx * VisBuffer64.BYTE_SIZE, VisBuffer64.pack(0.5f, payload));
                }
                int cOff = idx * 4;
                opaque[cOff] = (byte) r;
                opaque[cOff + 1] = (byte) g;
                opaque[cOff + 2] = (byte) b;
                opaque[cOff + 3] = (byte) 255;
                trans[cOff] = (byte) (waterMod ? Math.min(255, r + 25) : r);
                trans[cOff + 1] = (byte) g;
                trans[cOff + 2] = (byte) b;
                trans[cOff + 3] = (byte) 255;
            }
        }

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "audit_test",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                opaque,
                                CaptureStage.AFTER_TRANSLUCENT,
                                trans),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(EngineGraphResource.OCCLUDED_LIST, occluded),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(
                                FrameVramAuditAnalyzer.SLICE_U_FRAME, uFrame,
                                FrameVramAuditAnalyzer.SLICE_SECTION_ORDER, secOrder,
                                FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(3, 0, 3, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                6, 0, 3, true, true, false), // missing live chunk in VRAM!
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                7, 0, 3, true, false, false), // unlit live chunk
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(10, 0, 3, false, false, true));

        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 145.0, 8.0, 8, 144.0, slots, cols));

        assertFalse(report.passed());
        assertEquals(4, report.activeSlotsInVram());
        assertEquals(4, report.submittedSlotCount());
        assertEquals(1, report.occludedSlotCount());
        assertEquals(4, report.renderedSectionCount());
        assertEquals(64, report.insideRdMacroPixelCount());
        assertEquals(1, report.insideRdMacroSections().size());
        assertEquals(2, report.insideRdMacroSections().get(0).ownerSlot());

        assertEquals(1, report.blackSectionCount());
        assertEquals(3, report.blackSections().get(0).ownerSlot());
        assertTrue(report.blackSections().get(0).uniformLightFlag());
        assertEquals(0, report.blackSections().get(0).uniformLightByte());

        assertEquals(64, report.interiorSkyHolePixelCount());
        assertEquals(192, report.seamMoatSkyPixelCount());
        assertEquals(2, report.holeClusters().size());

        assertEquals(1, report.transitionBand().missingColumns());
        assertEquals(1, report.transitionBand().insideRdVramMacroColumns());
        assertEquals(1, report.transitionBand().zeroLightSurfaceSections());
        assertEquals(1, report.transitionBand().unlitLiveColumns());
        assertTrue(report.translucent().pixelsModifiedByTranslucent() > 1000);
        assertEquals(1, report.translucent().submittedTranslucentSections());
    }

    @Test
    void cleanSunlitFrameWithSeamlessLod0ToMacroHandoffPassesAudit() {
        int w = 32;
        int h = 32;
        int slots = 8;

        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(
                mb,
                2,
                9,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = sy < 8 ? 0 : (sy < 18 ? 2 : 1);
                int idx = gpuY * w + x;
                if (slot > 0) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(
                            visIdx * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1)));
                }
                int cOff = idx * 4;
                trans[cOff] = (byte) 90;
                trans[cOff + 1] = (byte) 150;
                trans[cOff + 2] = (byte) 200;
                trans[cOff + 3] = (byte) 255;
            }
        }

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "clean_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(9, 0, 3, false, false, true));

        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 145.0, 8.0, 8, 144.0, slots, cols));

        assertTrue(report.passed());
        assertEquals(0, report.insideRdMacroPixelCount());
        assertEquals(0, report.blackSectionCount());
        assertEquals(0, report.interiorSkyHolePixelCount());
        assertEquals(0, report.seamMoatSkyPixelCount());
        assertEquals(0, report.transitionBand().missingColumns());
    }

    @Test
    void highResolution1440pScalesPinholeClusterFloorProportionally() {
        int w = 2560;
        int h = 1440;
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] finalRgba = new byte[w * h * 4];
        byte[] postOpaqueRgba = new byte[w * h * 4];
        int slots = 1;
        ByteBuffer metas =
                ByteBuffer.allocate(slots * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(metas, 0, 0, 4, 0, 4, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(0, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                boolean isSky = sy < 100 || (x >= 500 && x < 508 && sy >= 500 && sy < 508);
                int idx = gpuY * w + x;
                if (!isSky) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(visIdx * VisBuffer64.BYTE_SIZE, lod0Vis);
                }
                int cOff = idx * 4;
                finalRgba[cOff + 1] = isSky ? (byte) 0 : (byte) 140;
                finalRgba[cOff + 3] = (byte) 255;
                postOpaqueRgba[cOff + 1] = isSky ? (byte) 0 : (byte) 140;
                postOpaqueRgba[cOff + 3] = (byte) 255;
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "audit_1440p",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                postOpaqueRgba,
                                CaptureStage.AFTER_TRANSLUCENT,
                                finalRgba),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas.array()));
        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 96.0, 8.0, 8, 144.0, slots, List.of()));
        assertEquals(
                0,
                report.interiorSkyHolePixelCount(),
                "8x8 (64px) pinhole cluster at 2560x1440 (<144px area-scaled floor) should remain pinhole, not interior hole");
        assertEquals(64, report.pinholeSkyPixelCount());
    }

    @Test
    void foliageFramedCanopySkyWindowAt1440pIsNotCountedAsInteriorTerrainHole() {
        FrameVramAuditAnalyzer.AuditReport canopyReport = analyze1440pSkyWindow(true);
        assertTrue(
                canopyReport.passed(),
                "Small non-moat sky window framed >=50% by Stream-1 foliage/vines must not trigger interior hole failure");
        assertEquals(0, canopyReport.interiorSkyHolePixelCount());
        assertEquals(189, canopyReport.pinholeSkyPixelCount());

        FrameVramAuditAnalyzer.AuditReport solidReport = analyze1440pSkyWindow(false);
        assertFalse(
                solidReport.passed(),
                "189px sky hole framed by Stream-0 solid terrain at 1440p must still fail audit");
        assertEquals(189, solidReport.interiorSkyHolePixelCount());
    }

    @Test
    void openSideMacroFrontierInLowerViewportIsNotCountedAsInteriorHole() {
        FrameVramAuditAnalyzer.AuditReport macroEdge = analyzeSideEdgeSkyNotch(true);
        assertTrue(
                macroEdge.passed(),
                "Open sky notch touching viewport left edge framed strictly by outer LOD>=1 macro frontier must be treated as exterior frontier");
        assertEquals(0, macroEdge.interiorSkyHolePixelCount());

        FrameVramAuditAnalyzer.AuditReport lod0Edge = analyzeSideEdgeSkyNotch(false);
        assertFalse(
                lod0Edge.passed(),
                "Sky hole touching viewport left edge inside LOD 0 must still fail interior hole audit");
        assertEquals(256, lod0Edge.interiorSkyHolePixelCount());
    }

    private static FrameVramAuditAnalyzer.AuditReport analyzeSideEdgeSkyNotch(boolean macroBorder) {
        int w = 64;
        int h = 64;
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] finalRgba = new byte[w * h * 4];
        byte[] postOpaqueRgba = new byte[w * h * 4];
        int slots = 1;
        ByteBuffer metas =
                ByteBuffer.allocate(slots * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        int lod = macroBorder ? 2 : 0;
        int sx = macroBorder ? 14 : 2;
        writeMeta(metas, 0, sx, 3, 4, 4, lod, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        long solidVis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(0, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                boolean isNotch = x < 16 && sy >= 40 && sy <= 55;
                boolean isSky = sy < 16 || isNotch;
                int idx = gpuY * w + x;
                if (!isSky) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(visIdx * VisBuffer64.BYTE_SIZE, solidVis);
                }
                int cOff = idx * 4;
                finalRgba[cOff + 1] = isSky ? (byte) 0 : (byte) 140;
                finalRgba[cOff + 3] = (byte) 255;
                postOpaqueRgba[cOff + 1] = isSky ? (byte) 0 : (byte) 140;
                postOpaqueRgba[cOff + 3] = (byte) 255;
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "audit_side_edge_notch",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                postOpaqueRgba,
                                CaptureStage.AFTER_TRANSLUCENT,
                                finalRgba),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas.array()));
        return FrameVramAuditAnalyzer.analyze(
                new FrameVramAuditAnalyzer.AuditInput(
                        snap, 8.0, 96.0, 8.0, 8, 144.0, slots, List.of()));
    }

    private static FrameVramAuditAnalyzer.AuditReport analyze1440pSkyWindow(
            boolean foliagePerimeter) {
        int w = 2560;
        int h = 1440;
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] finalRgba = new byte[w * h * 4];
        byte[] postOpaqueRgba = new byte[w * h * 4];
        int slots = 1;
        ByteBuffer metas =
                ByteBuffer.allocate(slots * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(metas, 0, 0, 4, 0, 4, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        long solidVis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(0, 1));
        long stream1Vis = VisBuffer64.pack(0.5f, PrimId.packStaticGeneral40(0, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                // 21x9 = 189px sky pocket inside terrain: [540..560] x [756..764]
                boolean isPocket = x >= 540 && x <= 560 && sy >= 756 && sy <= 764;
                boolean isSky = sy < 400 || isPocket;
                int idx = gpuY * w + x;
                if (!isSky) {
                    boolean isRightSideSolid =
                            foliagePerimeter && x > 560 && sy >= 756 && sy <= 764;
                    long vis = (foliagePerimeter && !isRightSideSolid) ? stream1Vis : solidVis;
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(visIdx * VisBuffer64.BYTE_SIZE, vis);
                }
                int cOff = idx * 4;
                finalRgba[cOff + 1] = isSky ? (byte) 0 : (byte) 140;
                finalRgba[cOff + 3] = (byte) 255;
                postOpaqueRgba[cOff + 1] = isSky ? (byte) 0 : (byte) 140;
                postOpaqueRgba[cOff + 3] = (byte) 255;
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "audit_1440p_canopy",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                postOpaqueRgba,
                                CaptureStage.AFTER_TRANSLUCENT,
                                finalRgba),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas.array()));
        return FrameVramAuditAnalyzer.analyze(
                new FrameVramAuditAnalyzer.AuditInput(
                        snap, 8.0, 96.0, 8.0, 8, 144.0, slots, List.of()));
    }

    @Test
    void detectsDisallowedLodStaleLod0MixedMacroColumnRingMismatchAndInsideRdEvictedSections() {
        int w = 32;
        int h = 32;
        int slots = 8;

        // RD=8 (cheb<=7 inside RD, cheb>=11 stale LOD 0):
        // slot 1: healthy near LOD 0 at (2, 3, 0) [cheb=2]
        // slot 2: DISALLOWED LOD 2 at (12, 3, 0) [cheb=12, dist=192m] when maxAllowedLod=1 &
        // R1=400m (also ring mismatch!)
        // slot 3: STALE LOD 0 stranded outside RD at (13, 3, 0) [cheb=13 >= 11]
        // slot 4 & 5: MIXED macro column at (10, 3, 0) LOD 1 + (10, 4, 0) LOD 2
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 2, 12, 3, 0, 8, 2, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 3, 13, 3, 0, 8, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 4, 10, 3, 0, 8, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 5, 10, 4, 0, 8, 2, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                // Zero sky holes at all (terrain fills entire screen, masking any near-field
                // eviction behind terrain!)
                int slot = sy < 8 ? 2 : (sy < 16 ? 3 : 1);
                int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                vb.putLong(
                        visIdx * VisBuffer64.BYTE_SIZE,
                        VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1)));
                int cOff = (gpuY * w + x) * 4;
                trans[cOff] = (byte) 100;
                trans[cOff + 1] = (byte) 160;
                trans[cOff + 2] = (byte) 120;
                trans[cOff + 3] = (byte) 255;
            }
        }

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "lod_integrity_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        // Column (2, 0) has top surface present in VRAM, but 2 sub-canopy live sections
        // pressure-evicted!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true, 2));
        float[] ringRadii = {144.0f, 400.0f, 800.0f, 1600.0f};

        FrameVramAuditAnalyzer.AuditReport u1Report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 64.0, 8.0, 8, 144.0, slots, cols, 1, ringRadii));
        assertFalse(
                u1Report.passed(),
                "Audit must fail on disallowed LOD 2, stale LOD 0, mixed macro column, and evicted sections");
        assertEquals(
                0,
                u1Report.interiorSkyHolePixelCount(),
                "No sky holes present — defects must still be caught!");
        assertEquals(2, u1Report.lodIntegrity().disallowedLodSlotCount());
        assertEquals(8 * w, u1Report.lodIntegrity().disallowedLodPixelCount());
        assertEquals(1, u1Report.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(8 * w, u1Report.lodIntegrity().outsideRdStaleLod0PixelCount());
        assertEquals(1, u1Report.lodIntegrity().mixedLodColumnCount());
        assertEquals(2, u1Report.lodIntegrity().insideRdEvictedSectionCount());

        // When maxAllowedLod=2, slot 2 at dist=192m is well inside R1(400m)-48m=352m -> caught as
        // stuck non-upgraded ring mismatch!
        FrameVramAuditAnalyzer.AuditReport ringReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 64.0, 8.0, 8, 144.0, slots, cols, 2, ringRadii));
        assertEquals(0, ringReport.lodIntegrity().disallowedLodSlotCount());
        assertEquals(
                2,
                ringReport.lodIntegrity().lodRingMismatchSlotCount(),
                "LOD 2 slots at 160m..192m inside R1(400m)-48m must be flagged as stuck non-upgraded ring mismatches");
    }

    @Test
    void verticalSilhouetteOverhangOpenToTopHorizonSkyIsNotMisclassifiedAsSeamMoat() {
        int w = 64;
        int h = 64;
        int slotCap = 4;
        ByteBuffer metas =
                ByteBuffer.allocate(slotCap * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(metas, 1, 0, 2, 0, 100, 0, 0, 0xFF);
        writeMeta(metas, 2, 0, 2, -2, 100, 1, 0, 0xFF);
        byte[] secOrder = new byte[4];
        ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1);
        byte[] occluded = new byte[4];
        byte[] uFrame = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN).array();
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] opaque = new byte[w * h * 4];
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = 0;
                if (x <= 18 && sy <= 14) {
                    slot = 2; // Macro overhang (e.g. shipwreck hull) stopping above open horizon
                    // sky at x>=20
                } else if (sy >= 30) {
                    slot = 1; // Foreground LOD 0 floor/kelp
                }
                if (slot > 0) {
                    long payload = PrimId.packStaticVoxel40(slot, 1);
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, payload));
                }
                int cOff = (gpuY * w + x) * 4;
                opaque[cOff] = 80;
                opaque[cOff + 1] = 120;
                opaque[cOff + 2] = (byte) 180;
                opaque[cOff + 3] = (byte) 255;
                trans[cOff] = 80;
                trans[cOff + 1] = 120;
                trans[cOff + 2] = (byte) 180;
                trans[cOff + 3] = (byte) 255;
            }
        }
        // Place a 2px vertical sliver of open sky (x=17..18, sy=15..29) directly connected to x>=19
        // open y=0 sky.
        // Note x=17..18 has macro at y=0..14 and LOD 0 at y=30..63, yet connects cleanly to (19,
        // 0)!
        for (int sy = 0; sy <= 14; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 17; x <= 18; x++) {
                long payload = PrimId.packStaticVoxel40(2, 1);
                vb.putLong(
                        VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                        VisBuffer64.pack(0.5f, payload));
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "overhang_test",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                opaque,
                                CaptureStage.AFTER_TRANSLUCENT,
                                trans),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(EngineGraphResource.OCCLUDED_LIST, occluded),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(
                                FrameVramAuditAnalyzer.SLICE_U_FRAME,
                                uFrame,
                                FrameVramAuditAnalyzer.SLICE_SECTION_ORDER,
                                secOrder,
                                FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                                metas.array()));
        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 54.0, 8.0, 8, 144.0, slotCap, List.of()));
        assertEquals(
                0,
                report.seamMoatSkyPixelCount(),
                "Vertical shipwreck/overhang silhouette open to y=0 top horizon sky must not fail as a LOD seam moat");
    }

    @Test
    void excludesFrontierMacroTreeCanopySilhouetteWindowWhileKeepingInteriorHoles() {
        int w = 64, h = 64;
        int slotCap = 4;
        ByteBuffer uFrame =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        uFrame.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, slotCap);
        ByteBuffer secOrder = ByteBuffer.allocate(slotCap * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < slotCap; i++) secOrder.putInt(i * 4, i);
        byte[] occluded = new byte[8];
        ByteBuffer metas =
                ByteBuffer.allocate(slotCap * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(metas, 1, 10, 0, 10, 4, 1, SectionMetaLayout.FLAG_ACTIVE, 0xFF);
        byte[] opaque = new byte[w * h * 4];
        byte[] trans = new byte[w * h * 4];
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        // Solid macro terrain covering bottom half (y=26..63 -> gpuY=0..37), open sky on top-right.
        for (int sy = 0; sy < h; sy++) {
            int screenY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                boolean isMacro = screenY >= 36 && x <= 50;
                // Narrow macro tree canopy (x=42..50, screenY=20..35) enclosing a 5x8 canopy pocket
                // (x=42..46, screenY=28..35)
                // separated from open frontier sky (x>=51) by a 4px trunk (x=47..50) and 8px
                // overhead leaves (screenY=20..27).
                if (x >= 38 && x <= 50 && screenY >= 20 && screenY < 36) {
                    isMacro = !(x >= 42 && x <= 46 && screenY >= 28) && !(x == 44 && screenY == 24);
                }
                // True interior macro hole inside deep terrain (x=14..21, screenY=44..51 -> 64px,
                // far from open sky).
                if (x >= 14 && x <= 21 && screenY >= 44 && screenY <= 51) {
                    isMacro = false;
                }
                if (isMacro) {
                    long payload = PrimId.packStaticVoxel40(1, 1);
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, sy, w) * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, payload));
                    int cOff = (sy * w + x) * 4;
                    opaque[cOff] = 80;
                    opaque[cOff + 1] = 120;
                    opaque[cOff + 2] = 80;
                    opaque[cOff + 3] = (byte) 255;
                    trans[cOff] = 80;
                    trans[cOff + 1] = 120;
                    trans[cOff + 2] = 80;
                    trans[cOff + 3] = (byte) 255;
                }
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "frontier_canopy_test",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                opaque,
                                CaptureStage.AFTER_TRANSLUCENT,
                                trans),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(EngineGraphResource.OCCLUDED_LIST, occluded),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(
                                FrameVramAuditAnalyzer.SLICE_U_FRAME,
                                uFrame.array(),
                                FrameVramAuditAnalyzer.SLICE_SECTION_ORDER,
                                secOrder.array(),
                                FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                                metas.array()));
        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 140.0, 8.0, 8, 144.0, slotCap, List.of()));
        assertEquals(
                64,
                report.interiorSkyHolePixelCount(),
                "Frontier canopy pocket must be classified as pinhole while true interior macro hole stays flagged");
        assertEquals(41, report.pinholeSkyPixelCount());
    }

    @Test
    void excludes1440pFrontierMacroCanopySilhouetteWindowWhileFlaggingTrueInteriorHole() {
        int w = 1280, h = 1440;
        int slotCap = 4;
        ByteBuffer uFrame =
                ByteBuffer.allocate(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        uFrame.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, slotCap);
        ByteBuffer secOrder = ByteBuffer.allocate(slotCap * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < slotCap; i++) secOrder.putInt(i * 4, i);
        byte[] occluded = new byte[8];
        ByteBuffer metas =
                ByteBuffer.allocate(slotCap * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(metas, 1, 13, 5, 43, 4, 1, SectionMetaLayout.FLAG_ACTIVE, 0xFF);
        byte[] opaque = new byte[w * h * 4];
        byte[] trans = new byte[w * h * 4];
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);

        // Simulate 1440p vertical scale (linScale = 2):
        // - Open exterior frontier sky on top (screenY < 540) and right (x >= 180).
        // - Macro terrain below screenY = 540 for x < 180.
        // - Overhead macro jungle canopy (x=130..179, screenY=500..539) trapping a 20x14 (280px)
        // sky pocket
        //   at x=140..159, screenY=526..539 separated from open sky above by 26px of macro canopy
        // (<= 48px at 1440p).
        // - True interior macro hole (20x14 = 280px) deep inside terrain at x=40..59,
        // screenY=820..833 (must STILL fail!).
        for (int screenY = 0; screenY < h; screenY++) {
            int gpuY = h - 1 - screenY;
            for (int x = 0; x < w; x++) {
                boolean isMacro =
                        (screenY >= 540 && x < 180)
                                || (screenY >= 500 && screenY < 540 && x >= 130 && x < 180);
                if (x >= 140 && x <= 159 && screenY >= 526 && screenY <= 539) {
                    isMacro = false; // 280px frontier canopy silhouette pocket
                }
                if (x >= 40 && x <= 59 && screenY >= 820 && screenY <= 833) {
                    isMacro = false; // 280px true interior terrain hole
                }
                if (isMacro) {
                    long payload = PrimId.packStaticVoxel40(1, 1);
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, payload));
                    int cOff = (gpuY * w + x) * 4;
                    opaque[cOff] = 80;
                    opaque[cOff + 1] = 120;
                    opaque[cOff + 2] = 80;
                    opaque[cOff + 3] = (byte) 255;
                    trans[cOff] = 80;
                    trans[cOff + 1] = 120;
                    trans[cOff + 2] = 80;
                    trans[cOff + 3] = (byte) 255;
                }
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "frontier_canopy_1440p_test",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(
                                CaptureStage.AFTER_BLIT_OPAQUE,
                                opaque,
                                CaptureStage.AFTER_TRANSLUCENT,
                                trans),
                        Map.of(),
                        visBytes,
                        null,
                        Map.of(EngineGraphResource.OCCLUDED_LIST, occluded),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(
                                FrameVramAuditAnalyzer.SLICE_U_FRAME,
                                uFrame.array(),
                                FrameVramAuditAnalyzer.SLICE_SECTION_ORDER,
                                secOrder.array(),
                                FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                                metas.array()));
        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 0.5, 132.0, 450.5, 12, 192.0, slotCap, List.of()));
        assertEquals(
                280,
                report.interiorSkyHolePixelCount(),
                "Only the deep interior terrain hole must fail; 1440p frontier macro canopy pocket must be pinhole");
        assertEquals(280, report.pinholeSkyPixelCount());
    }

    @Test
    void detectsEastAfricanRiftBayNoMacroCutoffMoatAndUnbakedActiveTrailColumnWithoutVirginFp() {
        int w = 64;
        int h = 64;
        int slots = 8;

        // 1. Flanking-macro East African Rift bay (macro on left x<=19 & right x>=44, sky cutting
        // down to L0 in x=20..43!)
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(
                mb,
                2,
                10,
                3,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);

        byte[] visRift = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vbRift = ByteBuffer.wrap(visRift).order(ByteOrder.LITTLE_ENDIAN);
        byte[] transRift = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = 0;
                if (sy >= 36) {
                    slot = 1; // foreground live L0
                } else if (sy >= 12 && (x <= 19 || x >= 44)) {
                    slot = 2; // far macro ridges flanking a 24px-wide sky rift bay directly above
                    // L0!
                }
                if (slot > 0) {
                    vbRift.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1)));
                }
                int cOff = (gpuY * w + x) * 4;
                transRift[cOff] = 80;
                transRift[cOff + 1] = (byte) 140;
                transRift[cOff + 2] = (byte) 190;
                transRift[cOff + 3] = (byte) 255;
            }
        }
        CaptureSnapshot riftSnap =
                new CaptureSnapshot(
                        "east_african_rift_test",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(CaptureStage.AFTER_TRANSLUCENT, transRift),
                        Map.of(),
                        visRift,
                        null,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));
        FrameVramAuditAnalyzer.AuditReport riftReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                riftSnap, 8.0, 132.0, 8.0, 8, 144.0, slots, List.of()));
        assertFalse(riftReport.passed(), "Flanking-macro East African Rift bay must fail audit");
        assertTrue(
                riftReport.seamMoatSkyPixelCount() >= 24 * 12,
                "Expected explicit moat sky pixels in rift bay, got "
                        + riftReport.seamMoatSkyPixelCount());
        assertTrue(
                riftReport.holeClusters().stream()
                        .anyMatch(FrameVramAuditAnalyzer.HoleCluster::seamMoat));

        // 2. 100% unbaked no-macro foreground-cutoff moat (ZERO macro pixels anywhere above L0,
        // camera pitched down 25 deg!)
        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        double pitchRad = Math.toRadians(25.0);
        Matrix4f view =
                new Matrix4f()
                        .lookAt(
                                0.0f,
                                0.0f,
                                0.0f,
                                0.0f,
                                (float) -Math.sin(pitchRad),
                                (float) Math.cos(pitchRad),
                                0.0f,
                                1.0f,
                                0.0f);
        Matrix4f proj =
                new Matrix4f()
                        .perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1024.0f, true);
        float[] vpMat = new float[16];
        new Matrix4f(proj).mul(view).get(vpMat);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, vpMat[i]);
        }
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 1);

        byte[] visNoMacro = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vbNoMacro = ByteBuffer.wrap(visNoMacro).order(ByteOrder.LITTLE_ENDIAN);
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                if (sy >= 44) { // Only near L0 rendered in bottom 20 rows; rows 0..43 are 100%
                    // open sky (no macro!)
                    vbNoMacro.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1)));
                }
            }
        }
        CaptureSnapshot noMacroSnap =
                new CaptureSnapshot(
                        "unbaked_no_macro_moat_test",
                        CapturePreset.STAGE_STRIP,
                        1L,
                        w,
                        h,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(CaptureStage.AFTER_TRANSLUCENT, transRift),
                        Map.of(),
                        visNoMacro,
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

        // Active-trail unbaked column (!liveLoaded && !hasVclodData && inActiveTrail=true) missing
        // from VRAM!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> trailCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 9, -2147483648, false, false, false, 0, true));
        FrameVramAuditAnalyzer.AuditReport moatReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                noMacroSnap,
                                8.0,
                                132.0,
                                8.0,
                                8,
                                144.0,
                                slots,
                                trailCols,
                                -1,
                                null,
                                false,
                                null,
                                true));
        assertFalse(
                moatReport.passed(),
                "Unbaked no-macro foreground-cutoff moat & trail column must fail audit");
        assertTrue(
                moatReport.seamMoatSkyPixelCount() > 0,
                "Projected horizon moat detector must catch sustained sky moat even with ZERO macro above L0");
        assertEquals(1, moatReport.transitionBand().unbakedMoatColumns());
        assertEquals(1, moatReport.transitionBand().missingColumns());
        assertTrue(
                moatReport.transitionBand().defects().stream()
                        .anyMatch(d -> "UNBAKED_MOAT_NO_L0_OR_HORIZON".equals(d.reason())));

        // 3. Virgin never-visited column (!liveLoaded && !hasVclodData && !inActiveTrail &&
        // !detectUnbakedMoats) -> 0 FP!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> virginCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 9, -2147483648, false, false, false, 0, false));
        FrameVramAuditAnalyzer.AuditReport virginReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                noMacroSnap,
                                8.0,
                                132.0,
                                8.0,
                                8,
                                144.0,
                                slots,
                                virginCols,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertTrue(
                virginReport.passed(),
                "Virgin unvisited frontier outside RD without detectUnbakedMoats must yield 0 FP");
        assertEquals(0, virginReport.transitionBand().unbakedMoatColumns());
    }

    @Test
    void unloadedVirginFrontierWindowPassesWhileRealInsideRdHoleAndVclodHorizonHoleStillFail() {
        int w = 1280;
        int h = 720;
        int slots = 8;
        double camX = 2500.5;
        double camY = 140.0;
        double camZ = 2500.5;
        int camCx = Math.floorDiv((int) Math.floor(camX), 16); // 156
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16); // 156
        int rd = 8;

        // Exact Lane 2 unloadedFrontier pose: yaw=15 deg, pitch=16 deg, fov=70 deg, 1280x720.
        double yawRad = Math.toRadians(15.0);
        double pitchRad = Math.toRadians(16.0);
        float dirX = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float dirY = (float) (-Math.sin(pitchRad));
        float dirZ = (float) (Math.cos(yawRad) * Math.cos(pitchRad));
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, dirX, dirY, dirZ, 0.0f, 1.0f, 0.0f);
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(70.0), (float) w / h, 0.05f, 1024.0f, true);
        float[] vpMat = new float[16];
        new Matrix4f(proj).mul(view).get(vpMat);

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, vpMat[i]);
        }
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 1);

        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, camCx, 4, camCz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                // Solid L0 terrain from y=200..719 with a 52px window centered near (737, 431) (8x7
                // minus 4 corners).
                boolean isL0 = sy >= 200;
                if (x >= 733
                        && x <= 740
                        && sy >= 428
                        && sy <= 434
                        && !((x == 733 || x == 740) && (sy == 428 || sy == 434))) {
                    isL0 = false; // exact 52px unloaded virgin frontier window looking past RD=8
                    // into col (151,166)
                }
                if (isL0) {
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
        CaptureSnapshot virginSnap =
                new CaptureSnapshot(
                        "unloaded_frontier_window_test",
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

        // 1. Live column inside RD=8 with virgin ungenerated columns beyond RD=8 -> 0 interior
        // holes (pinhole=52)!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> liveOnlyCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                camCx, camCz, 4, true, true, false, 0, true));
        FrameVramAuditAnalyzer.AuditReport frontierReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                virginSnap,
                                camX,
                                camY,
                                camZ,
                                rd,
                                144.0,
                                slots,
                                liveOnlyCols,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertTrue(
                frontierReport.passed(),
                "52px virgin frontier window past RD=8 must not fail audit: " + frontierReport);
        assertEquals(0, frontierReport.interiorSkyHolePixelCount());
        assertEquals(52, frontierReport.pinholeSkyPixelCount());

        // 2. If .vclod data EXISTS beyond RD=8 along that ray (col 151, 166), the same 52px cluster
        // MUST FAIL!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> withVclodBeyondRd =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                camCx, camCz, 4, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 166, 4, false, false, true, 0, false));
        FrameVramAuditAnalyzer.AuditReport vclodHoleReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                virginSnap,
                                camX,
                                camY,
                                camZ,
                                rd,
                                144.0,
                                slots,
                                withVclodBeyondRd,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertFalse(
                vclodHoleReport.passed(), "Missing .vclod horizon along ray must STILL fail audit");
        assertEquals(52, vclodHoleReport.interiorSkyHolePixelCount());

        // 3. Real 52px interior hole lower on screen (y=640, ray hits ground INSIDE RD=8!) MUST
        // FAIL!
        for (int sy = 637; sy <= 643; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 636; x <= 643; x++) {
                if (!((x == 636 || x == 643) && (sy == 637 || sy == 643))) {
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE, 0L);
                }
            }
        }
        FrameVramAuditAnalyzer.AuditReport insideHoleReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                virginSnap,
                                camX,
                                camY,
                                camZ,
                                rd,
                                144.0,
                                slots,
                                liveOnlyCols,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertFalse(
                insideHoleReport.passed(),
                "Steep interior hole hitting ground inside RD=8 must STILL fail audit");
        assertEquals(52, insideHoleReport.interiorSkyHolePixelCount());
    }

    @Test
    void unloadedFrontierReproWithPriorRunMacroFlanksBakedTrailAndCylindricalRd10Rim() {
        int w = 1280;
        int h = 720;
        int slots = 16;
        double camX = 2500.5;
        double camY = 140.0;
        double camZ = 2500.5;
        int camCx = Math.floorDiv((int) Math.floor(camX), 16); // 156
        int camCz = Math.floorDiv((int) Math.floor(camZ), 16); // 156

        double yawRad = Math.toRadians(15.0);
        double pitchRad = Math.toRadians(16.0);
        float dirX = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float dirY = (float) (-Math.sin(pitchRad));
        float dirZ = (float) (Math.cos(yawRad) * Math.cos(pitchRad));
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, dirX, dirY, dirZ, 0.0f, 1.0f, 0.0f);
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(70.0), (float) w / h, 0.05f, 1024.0f, true);
        float[] vpMat = new float[16];
        new Matrix4f(proj).mul(view).get(vpMat);

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, vpMat[i]);
        }
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 1);

        // Slot 1: L0 at cam column (156, 4, 156); Slot 2: resident prior-run LOD 1 macro at col
        // (151, 3, 165) (edge!);
        // Slot 3: live L0 directly on the (737, 431) ray inside RD at (154, 3, 159) — tests covered
        // vs top-missing!
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, camCx, 4, camCz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 2, 151, 3, 165, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 3, 154, 3, 159, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        long macroVis = VisBuffer64.pack(0.8f, PrimId.packStaticVoxel40(2, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                // Prior-run macro flanking BOTH sides of (737, 431) (x < 300 and x > 1000, AND a
                // macro border near 732!)
                long packed = 0L;
                if (sy >= 200) {
                    boolean inWindow =
                            x >= 733
                                    && x <= 740
                                    && sy >= 428
                                    && sy <= 434
                                    && !((x == 733 || x == 740) && (sy == 428 || sy == 434));
                    if (!inWindow) {
                        boolean isFlankingMacro = (x < 300 || x > 1000) && sy >= 350 && sy <= 460;
                        packed = isFlankingMacro ? macroVis : lod0Vis;
                    }
                }
                if (packed != 0L) {
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            packed);
                }
                int off = (gpuY * w + x) * 4;
                trans[off] = 90;
                trans[off + 1] = (byte) 150;
                trans[off + 2] = 90;
                trans[off + 3] = (byte) 255;
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "unloaded_frontier_flanks_repro",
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

        // 1. RD=8 AND RD=10 (cylindrical rim: col (151,166) has cheb=10, hypot(-5,10)=11.18 > 10!)
        //    WITH prior-run resident macro at (151,165), screen flanking macro on both sides, AND a
        // baked unloaded trail col!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> withPriorMacroAndBakedTrail =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                camCx, camCz, 4, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                154, 159, 3, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 165, 3, false, false, true, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 166, Integer.MIN_VALUE, false, false, false, 0, false));
        for (int rd : new int[] {8, 10}) {
            FrameVramAuditAnalyzer.AuditReport report =
                    FrameVramAuditAnalyzer.analyze(
                            new FrameVramAuditAnalyzer.AuditInput(
                                    snap,
                                    camX,
                                    camY,
                                    camZ,
                                    rd,
                                    144.0,
                                    slots,
                                    withPriorMacroAndBakedTrail,
                                    -1,
                                    null,
                                    false,
                                    null,
                                    false));
            assertTrue(
                    report.passed(),
                    "RD="
                            + rd
                            + " virgin frontier (737,431) with prior-run flanking macro "
                            + "and resident (151,165) must pass: "
                            + report);
            assertEquals(
                    0,
                    report.interiorSkyHolePixelCount(),
                    "RD=" + rd + " must report 0 interior holes");
            assertEquals(52, report.pinholeSkyPixelCount());
        }

        // 2. If inside-RD live column (154, 159) on the ray is missing its top section in VRAM
        // (topNonAirSy=5 > vramMaxSy=3) -> FAIL!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> missingTopLiveSection =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                camCx, camCz, 4, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                154, 159, 5, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 165, 3, false, false, true, 0, true));
        FrameVramAuditAnalyzer.AuditReport missingTopReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                camX,
                                camY,
                                camZ,
                                8,
                                144.0,
                                slots,
                                missingTopLiveSection,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertFalse(
                missingTopReport.passed(),
                "Missing inside-RD top live section along ray must STILL fail audit");
        assertEquals(52, missingTopReport.interiorSkyHolePixelCount());

        // 2b. Exact Lane 2 unloadedFrontier condition: live MC corner col (151, 164) at d=(-5, 8)
        //     (cheb=8 == rd, r^2=89 > 64) has topNonAirSy=5 (1-layer snow) while VoxelC renders it
        //     outside cylindrical R0 at LOD 1 (vramMaxSy=4) from .vclod -> MUST PASS!
        //     A 2-section deficit (vramMaxSy=3) or L0_LIVE slot (vramLod=0, vramMaxSy=4 < 5) MUST
        // STILL FAIL!
        writeMeta(mb, 4, 151, 4, 164, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cornerMacroSnowCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                camCx, camCz, 4, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                154, 159, 3, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 164, 5, true, true, true, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 165, 3, false, false, true, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 166, Integer.MIN_VALUE, false, false, false, 0, false));
        FrameVramAuditAnalyzer.AuditReport cornerSnowPass =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                camX,
                                camY,
                                camZ,
                                8,
                                144.0,
                                slots,
                                cornerMacroSnowCols,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertTrue(
                cornerSnowPass.passed(),
                "Outer cylindrical RD corner (151,164) rendered at LOD 1 (vramMaxSy=4, topNonAirSy=5 snow) must pass: "
                        + cornerSnowPass);
        assertEquals(0, cornerSnowPass.interiorSkyHolePixelCount());

        // 2-section deficit on the same outer corner (vramMaxSy=4, topNonAirSy=6) MUST STILL FAIL!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cornerTwoSecDeficit =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                camCx, camCz, 4, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                154, 159, 3, true, true, false, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 164, 6, true, true, true, 0, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                151, 165, 3, false, false, true, 0, true));
        FrameVramAuditAnalyzer.AuditReport cornerDeficitFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                camX,
                                camY,
                                camZ,
                                8,
                                144.0,
                                slots,
                                cornerTwoSecDeficit,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertFalse(
                cornerDeficitFail.passed(),
                "2-section deficit on outer corner must STILL fail audit");
        assertEquals(52, cornerDeficitFail.interiorSkyHolePixelCount());

        // Same outer corner rendered at LOD 0 (vramLod=0, vramMaxSy=4 < topNonAirSy=5) MUST STILL
        // FAIL!
        writeMeta(mb, 4, 151, 4, 164, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        FrameVramAuditAnalyzer.AuditReport cornerLod0MissingTopFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                camX,
                                camY,
                                camZ,
                                8,
                                144.0,
                                slots,
                                cornerMacroSnowCols,
                                -1,
                                null,
                                false,
                                null,
                                false));
        assertFalse(
                cornerLod0MissingTopFail.passed(),
                "LOD 0 live column missing topNonAirSy must STILL fail audit");
        assertEquals(52, cornerLod0MissingTopFail.interiorSkyHolePixelCount());

        // 3. If detectUnbakedMoats == true (cold flight mode), the same 52px window MUST NOT be
        // excused as virgin frontier!
        writeMeta(mb, 4, 151, 4, 164, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        FrameVramAuditAnalyzer.AuditReport coldFlightReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                camX,
                                camY,
                                camZ,
                                8,
                                144.0,
                                slots,
                                withPriorMacroAndBakedTrail,
                                -1,
                                null,
                                false,
                                null,
                                true));
        assertFalse(
                coldFlightReport.passed(),
                "detectUnbakedMoats=true must NEVER excuse unloaded frontier windows");
    }

    @Test
    void transitionBandSeparatesInFrustumMissingColumnsFromRearHemisphereArrivals() {
        int w = 64, h = 64, slots = 8;
        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 1);
        // Frustum looking strictly north (-Z): plane 0 is -z >= 0; planes 1..5 pass all.
        fb.putFloat(FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 8, -1.0f);
        for (int p = 1; p < 6; p++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + p * 16 + 12, 1_000_000.0f);
        }
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        writeMeta(
                ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN),
                1,
                0,
                4,
                0,
                16,
                0,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0);
        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int i = 0; i < w * h; i++) {
            vb.putLong(i * VisBuffer64.BYTE_SIZE, lod0Vis);
        }
        byte[] trans = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            trans[i * 4] = 90;
            trans[i * 4 + 1] = (byte) 150;
            trans[i * 4 + 2] = 90;
            trans[i * 4 + 3] = (byte) 255;
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "in_frustum_missing_test",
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

        // Rear-hemisphere (+Z) live column missing in VRAM: full 360 missingColumns=1,
        // inFrustumMissingColumns=0.
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> rearOnlyMissing =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 0, 4, true, true, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 4, 4, true, true, false));
        FrameVramAuditAnalyzer.AuditReport rearRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 12, 208.0, slots, rearOnlyMissing));
        assertFalse(
                rearRep.passed(),
                "Full 360 frame-audit must STILL fail when rear missingColumns > 0");
        assertEquals(1, rearRep.transitionBand().missingColumns());
        assertEquals(0, rearRep.transitionBand().inFrustumMissingColumns());

        // Add one in-frustum (-Z) missing live column: missingColumns=2, inFrustumMissingColumns=1.
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> rearAndFrontMissing =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 0, 4, true, true, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 4, 4, true, true, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, -4, 4, true, true, false));
        FrameVramAuditAnalyzer.AuditReport bothRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 12, 208.0, slots, rearAndFrontMissing));
        assertFalse(bothRep.passed());
        assertEquals(2, bothRep.transitionBand().missingColumns());
        assertEquals(1, bothRep.transitionBand().inFrustumMissingColumns());
    }

    @Test
    void
            activeColdFlightRetainedLod0HandoffExcusesUnbakedSlotWhileStillFailingSettledOverlappedOrLeaked() {
        int w = 32;
        int h = 32;
        int slots = 8;
        int rdChunks = 8; // stale cutoff is cheb >= RD+3 = 11; max retained margin is RD+6 = 14.

        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        // slot 1: healthy near LOD 0 at (2, 3, 0)
        writeMeta(mb, 1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // slot 2: unloaded LOD 0 at (12, 3, 0) [cheb=12 in RD+3..RD+6], intentionally retained
        // awaiting L1 bake
        writeMeta(mb, 2, 12, 3, 0, 8, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = sy < 16 ? 2 : 1;
                int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                vb.putLong(
                        visIdx * VisBuffer64.BYTE_SIZE,
                        VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1)));
                int cOff = (gpuY * w + x) * 4;
                trans[cOff] = 90;
                trans[cOff + 1] = (byte) 150;
                trans[cOff + 2] = 90;
                trans[cOff + 3] = (byte) 255;
            }
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "retained_handoff_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));
        float[] ringRadii = {144.0f, 400.0f, 800.0f, 1600.0f};
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> retainedCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                12, 0, 3, false, false, false, 0, false, true));

        // 1. Active cold flight (detectUnbakedMoats=true), tracked handoff, no active macro in VRAM
        // -> PASSES cleanly.
        FrameVramAuditAnalyzer.AuditReport inFlightPass =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                retainedCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertTrue(
                inFlightPass.passed(),
                "Actively retained unbaked L0 handoff slot during cold flight must pass");
        assertEquals(0, inFlightPass.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(0, inFlightPass.lodIntegrity().outsideRdStaleLod0PixelCount());
        assertEquals(1, inFlightPass.lodIntegrity().retainedUnbakedHandoffLod0SlotCount());

        // 2. Settled audit (detectUnbakedMoats=false) -> MUST STILL FAIL (handoff must drain to 0
        // when settled).
        FrameVramAuditAnalyzer.AuditReport settledFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                retainedCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                false));
        assertFalse(
                settledFail.passed(),
                "Settled audit must fail if retained L0 did not drain outside RD");
        assertEquals(1, settledFail.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(0, settledFail.lodIntegrity().retainedUnbakedHandoffLod0SlotCount());

        // 3. Untracked / leaked L0 slot (retainedForUnbakedHandoff=false) during cold flight ->
        // MUST STILL FAIL.
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> leakedCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                12, 0, 3, false, false, false, 0, false, false));
        FrameVramAuditAnalyzer.AuditReport leakedFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                leakedCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertFalse(
                leakedFail.passed(),
                "Untracked stale L0 slot outside RD must still fail during cold flight");
        assertEquals(1, leakedFail.lodIntegrity().outsideRdStaleLod0SlotCount());

        // 4. Active LOD 1 already resident in VRAM on same column -> MUST STILL FAIL (double-render
        // overlap!).
        byte[] overlapMetas = metas.clone();
        writeMeta(
                ByteBuffer.wrap(overlapMetas).order(ByteOrder.LITTLE_ENDIAN),
                3,
                12,
                3,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0);
        CaptureSnapshot overlapSnap =
                new CaptureSnapshot(
                        "retained_overlap_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, overlapMetas));
        FrameVramAuditAnalyzer.AuditReport overlapFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                overlapSnap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                retainedCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertFalse(
                overlapFail.passed(),
                "Retained L0 overlapping active LOD 1 in VRAM must strictly fail");
        assertEquals(1, overlapFail.lodIntegrity().outsideRdStaleLod0SlotCount());

        // 5. Retained L0 beyond RD+12 margin (cheb=21 > 20) -> MUST STILL FAIL.
        byte[] farMetas = metas.clone();
        writeMeta(
                ByteBuffer.wrap(farMetas).order(ByteOrder.LITTLE_ENDIAN),
                2,
                21,
                3,
                0,
                8,
                0,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0);
        CaptureSnapshot farSnap =
                new CaptureSnapshot(
                        "retained_too_far_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, farMetas));
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> farCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                21, 0, 3, false, false, false, 0, false, true));
        FrameVramAuditAnalyzer.AuditReport farFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                farSnap, 8.0, 64.0, 8.0, rdChunks, 144.0, slots, farCols, 4,
                                ringRadii, false, null, true));
        assertFalse(farFail.passed(), "Retained L0 beyond RD+12 hard margin must still fail");
        assertEquals(1, farFail.lodIntegrity().outsideRdStaleLod0SlotCount());

        // 6. Partial-column atomic swap (active LOD 1 at sy=4, retained L0 at sy=3, zero 3D
        // overlap) -> PASSES!
        byte[] partialSwapMetas = metas.clone();
        writeMeta(
                ByteBuffer.wrap(partialSwapMetas).order(ByteOrder.LITTLE_ENDIAN),
                3,
                12,
                4,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0);
        CaptureSnapshot partialSwapSnap =
                new CaptureSnapshot(
                        "retained_partial_swap_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, partialSwapMetas));
        FrameVramAuditAnalyzer.AuditReport partialSwapPass =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                partialSwapSnap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                retainedCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertTrue(
                partialSwapPass.passed(),
                "Partial-column swap with L1 at sy=4 and retained L0 at sy=3 (0 3D overlap) must pass");
        assertEquals(0, partialSwapPass.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(1, partialSwapPass.lodIntegrity().retainedUnbakedHandoffLod0SlotCount());

        // 7. Server-unload-lag liveLoaded=true column retained during active cold flight -> passes
        // in-flight, fails settled!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> unloadLagCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                12, 0, 3, true, true, false, 0, false, true));
        FrameVramAuditAnalyzer.AuditReport lagInFlightPass =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                unloadLagCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertTrue(
                lagInFlightPass.passed(),
                "Server-unload-lag liveLoaded retained handoff at RD+4 must pass in-flight");
        assertEquals(0, lagInFlightPass.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(1, lagInFlightPass.lodIntegrity().retainedUnbakedHandoffLod0SlotCount());
        FrameVramAuditAnalyzer.AuditReport lagSettledFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                unloadLagCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                false));
        assertFalse(lagSettledFail.passed(), "Settled audit must still fail liveLoaded L0 at RD+4");
        assertEquals(1, lagSettledFail.lodIntegrity().outsideRdStaleLod0SlotCount());

        // 8. Active-flight liveLoaded C2ME server-unload-lag at cheb = RD+6 (14) passes with 0
        // overlap,
        //    while settled / 3D-overlapped / untracked / cheb = RD+7 (15) STILL strictly fail!
        byte[] rd6Metas = metas.clone();
        writeMeta(
                ByteBuffer.wrap(rd6Metas).order(ByteOrder.LITTLE_ENDIAN),
                2,
                14,
                3,
                0,
                8,
                0,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0);
        CaptureSnapshot rd6Snap =
                new CaptureSnapshot(
                        "unload_lag_rd6_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, rd6Metas));
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> rd6LagCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                14, 0, 3, true, true, false, 0, false, true));
        FrameVramAuditAnalyzer.AuditReport rd6Pass =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                rd6Snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                rd6LagCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertTrue(
                rd6Pass.passed(),
                "Active-flight liveLoaded unload-lag at cheb=RD+6 with 0 overlap must pass");
        assertEquals(0, rd6Pass.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(1, rd6Pass.lodIntegrity().retainedUnbakedHandoffLod0SlotCount());

        FrameVramAuditAnalyzer.AuditReport rd6SettledFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                rd6Snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                rd6LagCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                false));
        assertFalse(
                rd6SettledFail.passed(),
                "Settled audit must strictly reject liveLoaded L0 at cheb=RD+6");
        assertEquals(1, rd6SettledFail.lodIntegrity().outsideRdStaleLod0SlotCount());

        byte[] rd6OverlapMetas = rd6Metas.clone();
        writeMeta(
                ByteBuffer.wrap(rd6OverlapMetas).order(ByteOrder.LITTLE_ENDIAN),
                3,
                14,
                3,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0);
        CaptureSnapshot rd6OverlapSnap =
                new CaptureSnapshot(
                        "unload_lag_rd6_overlap_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, rd6OverlapMetas));
        FrameVramAuditAnalyzer.AuditReport rd6OverlapFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                rd6OverlapSnap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                rd6LagCols,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertFalse(
                rd6OverlapFail.passed(),
                "3D-overlapping L0 + L1 at cheb=RD+6 must strictly fail even in flight");
        assertEquals(1, rd6OverlapFail.lodIntegrity().outsideRdStaleLod0SlotCount());
    }

    @Test
    void transitionBandSeparatesRearUncompiledInsideRdMacroFromInFrustumOrL0KnownLeak() {
        int w = 64, h = 64, slots = 8;
        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 3);
        // Frustum looking strictly north (-Z): plane 0 is -z >= 0; planes 1..5 pass all.
        fb.putFloat(FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 8, -1.0f);
        for (int p = 1; p < 6; p++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + p * 16 + 12, 1_000_000.0f);
        }
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 0, 4, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // Slot 2: rear (+Z) LOD 1 placeholder inside RD=12 at (0, 4, 4)
        writeMeta(mb, 2, 0, 4, 4, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // Slot 3: front (-Z) LOD 1 leak inside RD=12 at (0, 4, -4)
        writeMeta(mb, 3, 0, 4, -4, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int i = 0; i < w * h; i++) {
            vb.putLong(i * VisBuffer64.BYTE_SIZE, lod0Vis);
        }
        byte[] trans = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            trans[i * 4] = 90;
            trans[i * 4 + 1] = (byte) 150;
            trans[i * 4 + 2] = 90;
            trans[i * 4 + 3] = (byte) 255;
        }
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "rear_inside_rd_macro_test",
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

        // 1. Rear (+Z) uncompiled C2ME arrival (!topSurfaceL0Known): insideRdVramMacro=1,
        // inFrustumInsideRdVramMacro=0!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> rearPlaceholder =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 0, 4, true, true, false, 0, false, false, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 4, 4, true, true, true, 0, false, false, false));
        FrameVramAuditAnalyzer.AuditReport rearRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 12, 208.0, slots, rearPlaceholder));
        assertFalse(
                rearRep.passed(),
                "Full 360/settled audit must still fail rear insideRdVramMacroColumns > 0");
        assertEquals(1, rearRep.transitionBand().insideRdVramMacroColumns());
        assertEquals(0, rearRep.transitionBand().inFrustumInsideRdVramMacroColumns());

        // 2. Rear (+Z) macro where topSurfaceL0Known == true (CutSetMaskSolver leak!): counts in
        // inFrustumInsideRdVramMacro=1!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> rearL0KnownLeak =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 0, 4, true, true, false, 0, false, false, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 4, 4, true, true, true, 0, false, false, true));
        FrameVramAuditAnalyzer.AuditReport leakRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 12, 208.0, slots, rearL0KnownLeak));
        assertEquals(1, leakRep.transitionBand().insideRdVramMacroColumns());
        assertEquals(1, leakRep.transitionBand().inFrustumInsideRdVramMacroColumns());

        // 3. In-frustum (-Z) inside-RD macro even with !topSurfaceL0Known: counts in
        // inFrustumInsideRdVramMacro=1!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> frontMacro =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 0, 4, true, true, false, 0, false, false, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, -4, 4, true, true, true, 0, false, false, false));
        FrameVramAuditAnalyzer.AuditReport frontRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 12, 208.0, slots, frontMacro));
        assertEquals(1, frontRep.transitionBand().insideRdVramMacroColumns());
        assertEquals(1, frontRep.transitionBand().inFrustumInsideRdVramMacroColumns());
    }

    @Test
    void hysteresisBandMacroWithinR0Minus32IsAllowedWhileInnerMacroFails() {
        int w = 64, h = 64, slots = 8;
        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int i = 0; i < w * h; i++) {
            vb.putLong(i * VisBuffer64.BYTE_SIZE, lod0Vis);
        }
        byte[] trans = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            trans[i * 4] = 90;
            trans[i * 4 + 1] = (byte) 150;
            trans[i * 4 + 2] = 90;
            trans[i * 4 + 3] = (byte) 255;
        }
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 0, 4, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // Column (13, -8) at cam=(8,80,8) has horizDist = sqrt(208^2 + 128^2) = 244.2 m,
        // inside [r0 - 32 = 240.0 m, r0 = 272.0 m] anti-ping-pong hysteresis band at RD=16.
        writeMeta(mb, 2, 13, 4, -8, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // Column (10, 0) has horizDist = 160.0 m < 240.0 m -> must still strictly fail!
        writeMeta(mb, 3, 10, 4, 0, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "hysteresis_band_macro_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> hystOnly =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 0, 4, true, true, false, 0, false, false, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                13, -8, 4, true, true, true, 0, false, false, false));
        FrameVramAuditAnalyzer.AuditReport hystRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 16, 272.0, slots, hystOnly));
        assertEquals(
                0,
                hystRep.transitionBand().insideRdVramMacroColumns(),
                "L1 macro held inside [r0 - 32m, r0] hysteresis band must not false-fail INSIDE_RD_VRAM_MACRO_LOD");

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> innerMacro =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                0, 0, 4, true, true, false, 0, false, false, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                10, 0, 4, true, true, true, 0, false, false, false));
        FrameVramAuditAnalyzer.AuditReport innerRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 80.0, 8.0, 16, 272.0, slots, innerMacro));
        assertEquals(
                1,
                innerRep.transitionBand().insideRdVramMacroColumns(),
                "L1 macro strictly inside r0 - 32m (160m < 240m) must still strictly fail");
    }

    @Test
    void
            outOfFrustumStaleLod0BeyondRdPlusSixAndOverlappingL1ReportExactSamplesAndClearWhenEvicted() {
        int w = 64, h = 64, slots = 8, rdChunks = 8;
        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int i = 0; i < w * h; i++) {
            vb.putLong(i * VisBuffer64.BYTE_SIZE, lod0Vis);
        }
        byte[] trans = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            trans[i * 4] = 95;
            trans[i * 4 + 1] = (byte) 145;
            trans[i * 4 + 2] = 95;
            trans[i * 4 + 3] = (byte) 255;
        }
        float[] ringRadii = {144.0f, 360.0f, 720.0f, 1440.0f, 2048.0f};

        // 1. Out-of-frustum (0 px) L0 at cheb = RD+13 (21) fails and exposes exact
        // (sx,sy,sz,cheb,px) sample!
        byte[] farOofMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer fmb = ByteBuffer.wrap(farOofMetas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(fmb, 1, 2, 3, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(fmb, 2, -21, 4, 0, 8, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        CaptureSnapshot farOofSnap =
                new CaptureSnapshot(
                        "oof_rd13_stale_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, farOofMetas));
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> colsRd13 =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                -21, 0, 4, true, true, false, 0, false, true));
        FrameVramAuditAnalyzer.AuditReport farOofRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                farOofSnap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                colsRd13,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertFalse(farOofRep.passed());
        assertEquals(1, farOofRep.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(0, farOofRep.lodIntegrity().outsideRdStaleLod0PixelCount());
        assertFalse(farOofRep.lodIntegrity().samples().isEmpty());
        FrameVramAuditAnalyzer.SectionAnomaly sample =
                farOofRep.lodIntegrity().samples().getFirst();
        assertEquals(-21, sample.sx());
        assertEquals(4, sample.sy());
        assertEquals(0, sample.sz());
        assertEquals(21, sample.chebDist());
        assertEquals(0, sample.renderedPixels());

        // 2. Once stale L0 slot is evicted leaving active L1 at cheb = RD+3 (11), audit is 100%
        // clean!
        byte[] cleanHandoffMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer cmb = ByteBuffer.wrap(cleanHandoffMetas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(cmb, 1, 2, 3, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(cmb, 3, -11, 4, 0, 8, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        CaptureSnapshot cleanSnap =
                new CaptureSnapshot(
                        "oof_rd3_clean_l1_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, cleanHandoffMetas));
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> colsClean =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                -11, 0, 4, false, false, true, 0, false, false));
        FrameVramAuditAnalyzer.AuditReport cleanRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                cleanSnap, 8.0, 64.0, 8.0, rdChunks, 144.0, slots, colsClean, 4,
                                ringRadii, false, null, true));
        assertTrue(
                cleanRep.passed(), "Clean L1 replacement without overlapping stale L0 must pass");
        assertEquals(0, cleanRep.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(0, cleanRep.lodIntegrity().outsideRdStaleLod0PixelCount());

        // 3. Evicted N+3 quarantined slots (still FLAG_ACTIVE in GPU SECTION_METAS for 3 frames
        // with px=0)
        //    excluded via dormantHiddenSlots produce 0 false staleL0 and 0 false mixedLod, while
        //    leaving the exact same slots active (unmasked) strictly fails BOTH invariants!
        byte[] quarantinedMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer qmb = ByteBuffer.wrap(quarantinedMetas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(qmb, 1, 2, 3, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(qmb, 2, -11, 3, 0, 8, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(
                qmb,
                3,
                -11,
                3,
                0,
                8,
                0,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0); // quarantined evicted L0
        writeMeta(
                qmb,
                4,
                -11,
                4,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0); // quarantined evicted LOD 2
        CaptureSnapshot quarantinedSnap =
                new CaptureSnapshot(
                        "quarantined_n_plus_3_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, quarantinedMetas));
        boolean[] dormantOrQuarantined = new boolean[slots];
        dormantOrQuarantined[3] = true;
        dormantOrQuarantined[4] = true;
        FrameVramAuditAnalyzer.AuditReport maskedRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                quarantinedSnap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                colsClean,
                                4,
                                ringRadii,
                                false,
                                dormantOrQuarantined,
                                true));
        assertTrue(
                maskedRep.passed(),
                "N+3 quarantined dead slots excluded by dormantHiddenSlots must pass cleanly");
        assertEquals(0, maskedRep.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(0, maskedRep.lodIntegrity().mixedLodColumnCount());

        FrameVramAuditAnalyzer.AuditReport activeLeakRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                quarantinedSnap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                colsClean,
                                4,
                                ringRadii,
                                false,
                                null,
                                true));
        assertFalse(
                activeLeakRep.passed(),
                "Truly active overlapping L0 + mixed LOD 1/2 must strictly fail");
        assertEquals(1, activeLeakRep.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(1, activeLeakRep.lodIntegrity().mixedLodColumnCount());
    }

    @Test
    void
            activeFlightHandoffDecouplesRetainedL0TrackingFromVirginBandAssumptionWhileCatchingTrailMoats() {
        int w = 64, h = 64, slots = 8, rdChunks = 8;
        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int i = 0; i < w * h; i++) {
            vb.putLong(i * VisBuffer64.BYTE_SIZE, lod0Vis);
        }
        byte[] trans = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            trans[i * 4] = 95;
            trans[i * 4 + 1] = (byte) 145;
            trans[i * 4 + 2] = 95;
            trans[i * 4 + 3] = (byte) 255;
        }
        float[] ringRadii = {144.0f, 360.0f, 720.0f, 1440.0f, 2048.0f};
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 2, 3, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(
                mb,
                2,
                12,
                3,
                0,
                8,
                0,
                SectionMetaLayout.FLAG_ACTIVE,
                0xF0); // retained L0 handoff at RD+4
        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "active_flight_handoff_decoupled_test",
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
                        Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        // 1. detectUnbakedMoats=false + activeFlightHandoff=true:
        //    - never-visited virgin column at cheb=RD+2 (10,0) (!inActiveTrail) is NOT a false
        // unbaked moat
        //    - retained L0 handoff column at cheb=RD+4 (12,0) IS tracked as handoff (0 stale L0)
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> virginAndHandoff =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                10, 0, -2147483648, false, false, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                12, 0, 3, false, false, false, 0, false, true));
        FrameVramAuditAnalyzer.AuditReport passRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                8.0,
                                64.0,
                                8.0,
                                rdChunks,
                                144.0,
                                slots,
                                virginAndHandoff,
                                4,
                                ringRadii,
                                false,
                                null,
                                false,
                                true));
        assertTrue(
                passRep.passed(),
                "Decoupled activeFlightHandoff must pass virgin frontier + tracked handoff");
        assertEquals(0, passRep.transitionBand().unbakedMoatColumns());
        assertEquals(0, passRep.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(1, passRep.lodIntegrity().retainedUnbakedHandoffLod0SlotCount());

        // 2. Same mode MUST STILL strictly fail when a visited trail column (inActiveTrail=true)
        // drops unbaked!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> trailDrop =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                2, 0, 3, true, true, false, 0, false, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                10, 0, -2147483648, false, false, false, 0, true, false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                12, 0, 3, false, false, false, 0, false, true));
        FrameVramAuditAnalyzer.AuditReport trailFail =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 64.0, 8.0, rdChunks, 144.0, slots, trailDrop, 4,
                                ringRadii, false, null, false, true));
        assertFalse(
                trailFail.passed(),
                "Visited trail column dropped without L0 or L1 must still strictly fail");
        assertEquals(1, trailFail.transitionBand().unbakedMoatColumns());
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
        int off = slot * SectionMetaLayout.BYTE_SIZE;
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
                off);
    }
}
