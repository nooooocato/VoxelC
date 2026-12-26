package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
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
 * Pure-Java {@code L0} tests verifying {@link
 * FrameVramAuditAnalyzer.AuditInput#strict360Eviction()} at high render distance ({@code RD = 32}):
 * default mode waives out-of-frustum behind-camera live columns under frustum-scoped eviction,
 * while {@code strict360Eviction = true} enforces full 360-degree cylindrical residency and flags
 * missing behind-camera columns as defects.
 */
final class FrameVramAuditStrict360Test {

    @Test
    void strict360EvictionFlagsBehindCameraMissingColumnWhileDefaultModeWaivesIt() {
        int w = 32;
        int h = 32;
        int slots = 8;
        int vanillaRdChunks = 32;
        double r0XzBlocks = 528.0;
        double camX = 8.0;
        double camY = 100.0;
        double camZ = 8.0;

        // Build U_FRAME with valid 70-deg perspective camRelViewProj looking strictly along +Z
        // plus matching normalized 6 frustum planes at OFFSET_FRUSTUM_PLANES.
        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);

        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f proj =
                new Matrix4f()
                        .perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1024.0f, true);
        Matrix4f viewProj = new Matrix4f(proj).mul(view);
        float[] mat = new float[16];
        viewProj.get(mat);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, mat[i]);
            fb.putFloat(FrameUniformsLayout.OFFSET_PREV_CAM_REL_VIEW_PROJ + i * 4, mat[i]);
        }

        float cos35 = (float) Math.cos(Math.toRadians(35.0));
        float sin35 = (float) Math.sin(Math.toRadians(35.0));
        FrameUniformsLayout.writeNormalizedPlane(
                fb, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES, cos35, 0.0f, sin35, 0.0f);
        FrameUniformsLayout.writeNormalizedPlane(
                fb, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 16, -cos35, 0.0f, sin35, 0.0f);
        FrameUniformsLayout.writeNormalizedPlane(
                fb, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 32, 0.0f, cos35, sin35, 0.0f);
        FrameUniformsLayout.writeNormalizedPlane(
                fb, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 48, 0.0f, -cos35, sin35, 0.0f);
        FrameUniformsLayout.writeNormalizedPlane(
                fb, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 64, 0.0f, 0.0f, 1.0f, -0.05f);
        FrameUniformsLayout.writeNormalizedPlane(
                fb, FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 80, 0.0f, 0.0f, -1.0f, 1024.0f);
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 1);

        // Self-verify frustum geometry: (0, 4, 31) strictly in front, (0, 4, -31) strictly behind.
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < planes.length; i++) {
            planes[i] = fb.getFloat(FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + i * 4);
        }
        assertTrue(
                SectionFrustumCuller.intersectsSection(planes, 0, 4, 31, camX, camY, camZ),
                "Front section (0, 4, 31) must intersect +Z 70-deg frustum");
        assertFalse(
                SectionFrustumCuller.intersectsSection(planes, 0, 4, -31, camX, camY, camZ),
                "Behind-camera section (0, 4, -31) must be culled by +Z 70-deg frustum");

        // Slot 1 at (0, 4, 31) is present in SECTION_METAS and rendered; (0, 4, -31) is MISSING!
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        SectionMetaLayout.writeTo(
                new SectionMetaLayout.SectionMeta(
                        0,
                        4,
                        31,
                        0,
                        12,
                        0,
                        0,
                        0,
                        SectionMetaLayout.FLAG_ACTIVE,
                        -1,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0xF0),
                mb,
                SectionMetaLayout.BYTE_SIZE);

        byte[] secOrder = new byte[slots * 4];
        ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1);

        byte[] visBytes = new byte[w * h * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long slot1Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(1, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                boolean isTerrain = sy >= 8;
                if (isTerrain) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(visIdx * VisBuffer64.BYTE_SIZE, slot1Vis);
                }
                int cOff = (gpuY * w + x) * 4;
                trans[cOff] = (byte) (isTerrain ? 90 : 130);
                trans[cOff + 1] = (byte) (isTerrain ? 150 : 180);
                trans[cOff + 2] = (byte) (isTerrain ? 200 : 240);
                trans[cOff + 3] = (byte) 255;
            }
        }

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "strict360_rd32",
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
                                FrameVramAuditAnalyzer.SLICE_U_FRAME, uFrame,
                                FrameVramAuditAnalyzer.SLICE_SECTION_ORDER, secOrder,
                                FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> columns =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 31, 4, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, -31, 4, true, true, true));

        // 1. Existing 8-arg and 10-arg constructors default strict360Eviction = false ->
        // behind-camera column waived
        FrameVramAuditAnalyzer.AuditInput input8 =
                new FrameVramAuditAnalyzer.AuditInput(
                        snap, camX, camY, camZ, vanillaRdChunks, r0XzBlocks, slots, columns);
        assertFalse(input8.strict360Eviction());
        FrameVramAuditAnalyzer.AuditReport report8 = FrameVramAuditAnalyzer.analyze(input8);
        assertEquals(
                0,
                report8.transitionBand().missingColumns(),
                "8-arg default must waive behind-camera column at RD=32");
        assertTrue(report8.passed());

        FrameVramAuditAnalyzer.AuditInput input10 =
                new FrameVramAuditAnalyzer.AuditInput(
                        snap,
                        camX,
                        camY,
                        camZ,
                        vanillaRdChunks,
                        r0XzBlocks,
                        slots,
                        columns,
                        -1,
                        null);
        assertFalse(input10.strict360Eviction());
        FrameVramAuditAnalyzer.AuditReport report10 = FrameVramAuditAnalyzer.analyze(input10);
        assertEquals(
                0,
                report10.transitionBand().missingColumns(),
                "10-arg default must waive behind-camera column at RD=32");
        assertTrue(report10.passed());

        // 2. Canonical 11-arg constructor with strict360Eviction = true -> catches missing
        // behind-camera (0, -31)
        FrameVramAuditAnalyzer.AuditInput strictInput =
                new FrameVramAuditAnalyzer.AuditInput(
                        snap,
                        camX,
                        camY,
                        camZ,
                        vanillaRdChunks,
                        r0XzBlocks,
                        slots,
                        columns,
                        -1,
                        null,
                        true);
        assertTrue(strictInput.strict360Eviction());
        FrameVramAuditAnalyzer.AuditReport strictReport =
                FrameVramAuditAnalyzer.analyze(strictInput);
        assertEquals(
                1,
                strictReport.transitionBand().missingColumns(),
                "strict360Eviction=true must flag missing behind-camera column (0, -31)");
        assertFalse(
                strictReport.passed(),
                "Audit must fail when strict360 detects missing behind-camera column");
        assertTrue(
                strictReport.transitionBand().defects().stream()
                        .anyMatch(d -> d.chunkX() == 0 && d.chunkZ() == -31),
                "Defects must identify missing behind-camera column (0, -31): "
                        + strictReport.transitionBand().defects());
    }
}
