package dev.voxelc.debug.core.xray;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-Java {@code L0} tests for {@link FrameVramAuditAnalyzer} verifying zero-blind-spot detection
 * of inside-RD macro contamination, sunlit black sections, enclosed sky holes, horizontal LOD moats,
 * and {@code [RD-2, RD+2]} transition-band VRAM residency defects.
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
        writeMeta(mb, 1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_HAS_TRANSLUCENT, 0xF0);
        writeMeta(mb, 2, 3, 3, 0, 8, 2, SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT, 0xF0);
        writeMeta(mb, 3, 10, 3, 0, 8, 2, SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT, 0x00);
        writeMeta(mb, 4, 12, 3, 0, 8, 2, SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT, 0xF0);

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 4);

        byte[] secOrder = new byte[slots * 4];
        ByteBuffer ob = ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN);
        ob.putInt(0, 1).putInt(4, 2).putInt(8, 3).putInt(12, 4);

        byte[] occluded = new byte[(slots + 1) * 4];
        ByteBuffer occBuf = ByteBuffer.wrap(occluded).order(ByteOrder.LITTLE_ENDIAN);
        occBuf.putInt(0, 1).putInt(4, 3); // slot 3 marked occluded in phase 1

        // Build VIS_BUFFER (linear W*H*8B) + AFTER_BLIT_OPAQUE + AFTER_TRANSLUCENT (RGBA8)
        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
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
                    slot = 4; r = 70; g = 130; b = 190;
                } else if (sy >= 25) {
                    if (x >= 4 && x <= 11 && sy >= 28 && sy <= 35) {
                        slot = 2; r = 80; g = 140; b = 200;
                    } else if (x >= 20 && x <= 27 && sy >= 28 && sy <= 35) {
                        slot = 3; r = 1; g = 1; b = 1; // pitch black!
                    } else if (x >= 40 && x <= 47 && sy >= 32 && sy <= 39) {
                        slot = 0; // enclosed interior sky hole!
                    } else {
                        slot = 1; r = 60; g = 150; b = 210; waterMod = true;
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

        CaptureSnapshot snap = new CaptureSnapshot(
                "audit_test", CapturePreset.STAGE_STRIP, 1L, w, h,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8, 1, false, false,
                Map.of(CaptureStage.AFTER_BLIT_OPAQUE, opaque, CaptureStage.AFTER_TRANSLUCENT, trans),
                Map.of(), visBytes, null,
                Map.of(EngineGraphResource.OCCLUDED_LIST, occluded), Map.of(),
                null, null, 0L, null,
                Map.of(
                        FrameVramAuditAnalyzer.SLICE_U_FRAME, uFrame,
                        FrameVramAuditAnalyzer.SLICE_SECTION_ORDER, secOrder,
                        FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = List.of(
                new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                new FrameVramAuditAnalyzer.ColumnAuditInfo(3, 0, 3, true, true, true),
                new FrameVramAuditAnalyzer.ColumnAuditInfo(6, 0, 3, true, true, false), // missing live chunk in VRAM!
                new FrameVramAuditAnalyzer.ColumnAuditInfo(7, 0, 3, true, false, false), // unlit live chunk
                new FrameVramAuditAnalyzer.ColumnAuditInfo(10, 0, 3, false, false, true));

        FrameVramAuditAnalyzer.AuditReport report = FrameVramAuditAnalyzer.analyze(
                new FrameVramAuditAnalyzer.AuditInput(snap, 8.0, 145.0, 8.0, 8, 144.0, slots, cols));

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
        writeMeta(mb, 2, 9, 3, 0, 8, 2, SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT, 0xF0);

        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = sy < 8 ? 0 : (sy < 18 ? 2 : 1);
                int idx = gpuY * w + x;
                if (slot > 0) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(visIdx * VisBuffer64.BYTE_SIZE, VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1)));
                }
                int cOff = idx * 4;
                trans[cOff] = (byte) 90;
                trans[cOff + 1] = (byte) 150;
                trans[cOff + 2] = (byte) 200;
                trans[cOff + 3] = (byte) 255;
            }
        }

        CaptureSnapshot snap = new CaptureSnapshot(
                "clean_test", CapturePreset.STAGE_STRIP, 1L, w, h,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8, 1, false, false,
                Map.of(CaptureStage.AFTER_TRANSLUCENT, trans),
                Map.of(), visBytes, null, Map.of(), Map.of(), null, null, 0L, null,
                Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = List.of(
                new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                new FrameVramAuditAnalyzer.ColumnAuditInfo(9, 0, 3, false, false, true));

        FrameVramAuditAnalyzer.AuditReport report = FrameVramAuditAnalyzer.analyze(
                new FrameVramAuditAnalyzer.AuditInput(snap, 8.0, 145.0, 8.0, 8, 144.0, slots, cols));

        assertTrue(report.passed());
        assertEquals(0, report.insideRdMacroPixelCount());
        assertEquals(0, report.blackSectionCount());
        assertEquals(0, report.interiorSkyHolePixelCount());
        assertEquals(0, report.seamMoatSkyPixelCount());
        assertEquals(0, report.transitionBand().missingColumns());
    }

    private static void writeMeta(
            ByteBuffer mb, int slot, int sx, int sy, int sz, int voxelQuads,
            int lod, int flags, int uniformLightByte) {
        int off = slot * SectionMetaLayout.BYTE_SIZE;
        SectionMetaLayout.writeTo(new SectionMetaLayout.SectionMeta(
                sx, sy, sz, 0, voxelQuads, 0, 0, 0,
                (lod & SectionMetaLayout.LOD_MASK) | flags,
                -1, 0, 0, 0, 0, 0, uniformLightByte & 0xFF), mb, off);
    }
}
