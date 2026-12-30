package dev.voxelc.debug.core.xray;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

/**
 * Pure single-pass auditor inspecting sampled {@code QUAD_DATA} buffer slices ({@code
 * sentinel_q_<slot>_<voxelQuadOffset>}) attached to a {@code STAGE_STRIP} capture for invalid
 * sentinel {@code materialId == 0} entries on active {@code LOD >= 1} slots.
 */
final class SentinelMaterialQuadAuditor {

    private static final int MAX_UINT32_DIGITS = 10;
    private static final long MAX_UINT32 = 0xFFFF_FFFFL;
    private static final int MATERIAL_ID_MASK = 0xFFFF;

    record Result(int slotCount, int quadCount) {
        static final Result ZERO = new Result(0, 0);
    }

    private SentinelMaterialQuadAuditor() {}

    static Result audit(
            Map<String, byte[]> extraSlices,
            byte[] metasBytes,
            int metaSlotCount,
            boolean[] dormantHidden) {
        if (extraSlices == null
                || extraSlices.isEmpty()
                || metasBytes == null
                || metaSlotCount <= 0) {
            return Result.ZERO;
        }
        String prefix = FrameVramAuditAnalyzer.SLICE_SENTINEL_QUAD_PREFIX;
        int prefixLen = prefix.length();
        ByteBuffer metasBuf = null;
        boolean[] flaggedSlots = null;
        int badSlots = 0;
        int badQuads = 0;

        for (Map.Entry<String, byte[]> entry : extraSlices.entrySet()) {
            String key = entry.getKey();
            byte[] sliceBytes = entry.getValue();
            if (key == null
                    || !key.startsWith(prefix)
                    || sliceBytes == null
                    || sliceBytes.length < QuadData.BYTE_SIZE) {
                continue;
            }
            int sep = key.indexOf('_', prefixLen);
            if (sep <= prefixLen || sep >= key.length() - 1) {
                continue;
            }
            long parsedSlot = parseNonNegativeUint32(key, prefixLen, sep);
            long expectedOffset = parseNonNegativeUint32(key, sep + 1, key.length());
            if (parsedSlot < 0L || expectedOffset < 0L || parsedSlot >= metaSlotCount) {
                continue;
            }
            int slot = (int) parsedSlot;
            if (dormantHidden != null && slot < dormantHidden.length && dormantHidden[slot]) {
                continue;
            }
            if (metasBuf == null) {
                metasBuf = ByteBuffer.wrap(metasBytes).order(ByteOrder.LITTLE_ENDIAN);
            }
            int metaOff = slot * SectionMetaLayout.BYTE_SIZE;
            if (metaOff + SectionMetaLayout.BYTE_SIZE > metasBytes.length) {
                continue;
            }
            SectionMetaLayout.SectionMeta sm = SectionMetaLayout.readFrom(metasBuf, metaOff);
            int flags = sm.lodAndFlags();
            if ((flags & SectionMetaLayout.FLAG_ACTIVE) == 0
                    || SectionMetaLayout.unpackLod(flags) < 1
                    || Integer.toUnsignedLong(sm.voxelQuadOffset()) != expectedOffset
                    || sm.voxelQuadCount() <= 0) {
                continue;
            }
            int slotBadQuads = countSentinelMaterialQuads(sliceBytes, sm.voxelQuadCount());
            if (slotBadQuads > 0) {
                badQuads += slotBadQuads;
                if (flaggedSlots == null) {
                    flaggedSlots = new boolean[metaSlotCount];
                }
                if (!flaggedSlots[slot]) {
                    flaggedSlots[slot] = true;
                    badSlots++;
                }
            }
        }
        return (badSlots == 0 && badQuads == 0) ? Result.ZERO : new Result(badSlots, badQuads);
    }

    private static int countSentinelMaterialQuads(byte[] sliceBytes, int voxelQuadCount) {
        int inspectCount = Math.min(sliceBytes.length / QuadData.BYTE_SIZE, voxelQuadCount);
        ByteBuffer buf = ByteBuffer.wrap(sliceBytes).order(ByteOrder.LITTLE_ENDIAN);
        int bad = 0;
        for (int i = 0; i < inspectCount; i++) {
            int w1 = buf.getInt(i * QuadData.BYTE_SIZE + QuadData.OFFSET_WORD1);
            if ((w1 & MATERIAL_ID_MASK) == 0) {
                bad++;
            }
        }
        return bad;
    }

    private static long parseNonNegativeUint32(String s, int start, int end) {
        if (end <= start || end - start > MAX_UINT32_DIGITS) {
            return -1L;
        }
        long val = 0L;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
            val = val * 10L + (c - '0');
        }
        return val <= MAX_UINT32 ? val : -1L;
    }
}
