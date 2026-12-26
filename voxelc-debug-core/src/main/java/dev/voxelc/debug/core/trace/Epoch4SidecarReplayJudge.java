package dev.voxelc.debug.core.trace;

import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VolumetricSidecar;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * {@code L1.5} outside judge verifying Epoch-4 {@link VolumetricSidecar} amortized byte budget
 * ({@code <= 64 B/section}), per-page encode latency ({@code <= 2.5 ms/page}), and the {@code 4 B
 * -> 2 B} compact fallback kill-switch under oversized overhead.
 */
public final class Epoch4SidecarReplayJudge {

    private Epoch4SidecarReplayJudge() {}

    public record SidecarBenchmarkResult(
            boolean passed,
            int totalColumnSections,
            int eligibleSidecarSections,
            long totalSidecarBytes,
            double amortizedBytesPerSection,
            double sidecarOverheadPct,
            double pageEncodeMs,
            boolean compact2BFallbackVerified) {
        public String toJson() {
            return String.format(
                    Locale.ROOT,
                    "{\"passed\":%s,\"scenario\":\"epoch4_volumetric_sidecar\",\"totalColumnSections\":%d,"
                            + "\"eligibleSidecarSections\":%d,\"totalSidecarBytes\":%d,"
                            + "\"amortizedBytesPerSection\":%.2f,\"sidecarOverheadPct\":%.2f,"
                            + "\"pageEncodeMs\":%.3f,\"compact2BFallbackVerified\":%s}",
                    passed,
                    totalColumnSections,
                    eligibleSidecarSections,
                    totalSidecarBytes,
                    amortizedBytesPerSection,
                    sidecarOverheadPct,
                    pageEncodeMs,
                    compact2BFallbackVerified);
        }
    }

    public static SidecarBenchmarkResult evaluate() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(6);
        b.set(
                0,
                BlockStateFlagBit.AIR.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                0.0f,
                0,
                0,
                0,
                0,
                0.0f,
                0.0f);
        b.set(
                1,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                10,
                0,
                0xFF7A7A7A,
                1.0f,
                0.0f);
        b.set(
                2,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                20,
                20,
                0,
                0xBC3F76E4,
                1.0f,
                0.0f);
        b.set(
                3,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                30,
                30,
                0,
                0xFF79C05A,
                1.0f,
                0.0f);
        b.set(
                4,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                40,
                40,
                0,
                0xFF866043,
                1.0f,
                0.0f);
        b.set(
                5,
                BlockStateFlagBit.NATURAL_LEAVES.mask()
                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.55f,
                50,
                50,
                0,
                0xFF59AE30,
                0.7f,
                0.0f);
        BlockStateDescriptorTable desc = b.build();

        int[] surfaceHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int h = 6 + ((x * 5 + z * 3) & 3);
                for (int y = 0; y < h - 2; y++) {
                    surfaceHalo[VoxelSectionSnapshot.index(x, y, z)] = 1;
                }
                if (h >= 2) {
                    surfaceHalo[VoxelSectionSnapshot.index(x, h - 2, z)] = 4;
                    surfaceHalo[VoxelSectionSnapshot.index(x, h - 1, z)] =
                            ((x + z) % 5 == 0) ? 4 : 3;
                }
                if (x >= 11 && z >= 11) {
                    surfaceHalo[VoxelSectionSnapshot.index(x, h, z)] = 2;
                } else if (x >= 2 && x <= 5 && z >= 2 && z <= 5 && yInTreeCanopy(h)) {
                    surfaceHalo[VoxelSectionSnapshot.index(x, h + 1, z)] = 5;
                    surfaceHalo[VoxelSectionSnapshot.index(x, h + 2, z)] = 5;
                }
            }
        }
        VoxelSectionSnapshot surfaceSnap =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        surfaceHalo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection surfaceSec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        surfaceSnap, desc, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4, null, 4);

        // Underground cave/ore section (~non-empty geometry, 0x0F partial opaque)
        int[] caveHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    boolean tunnel = (x >= 5 && x <= 10 && y >= 4 && y <= 10);
                    caveHalo[VoxelSectionSnapshot.index(x, y, z)] =
                            tunnel ? 0 : (((x ^ y ^ z) & 3) == 0 ? 4 : 1);
                }
            }
        }
        VoxelSectionSnapshot caveSnap =
                new VoxelSectionSnapshot(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        false,
                        caveHalo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection caveSec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        caveSnap, desc, 0xFF79C05A, 0xFF59AE30, 0xFF3F76E4, null, 4);

        // Simulate 1 quadrant (64 columns x 24 sections = 1536 sections): 1 surface, 1 cave, 3
        // buried 0xFF, 19 air.
        int cols = 64;
        int sectionsPerCol = 24;
        int totalSections = cols * sectionsPerCol;
        List<VclodV5Codec.PageNodeEntry> pageNodes = new ArrayList<>(cols * 3);
        long sidecarBytes = 0L;
        for (int idx = 0; idx < cols; idx++) {
            int sx = idx & 7;
            int sz = idx >>> 3;
            long nkSurface = PackedNodeKey.fromSection(0, sx, 4, sz);
            byte[] sc = surfaceSec.volumetricSidecar();
            sidecarBytes += sc.length;
            pageNodes.add(
                    new VclodV5Codec.PageNodeEntry(
                            nkSurface,
                            (byte) 1,
                            (byte) 0x0F,
                            surfaceSec.uniformLight(),
                            surfaceSec.visibilityMask(),
                            (short) 64,
                            (short) 79,
                            surfaceSec.packedVoxelQuads(),
                            surfaceSec.macroCards16(),
                            surfaceSec.biomePalette(),
                            sc));
            long nkCave = PackedNodeKey.fromSection(0, sx, 3, sz);
            pageNodes.add(
                    new VclodV5Codec.PageNodeEntry(
                            nkCave,
                            (byte) 1,
                            (byte) 0x55,
                            caveSec.uniformLight(),
                            caveSec.visibilityMask(),
                            (short) 48,
                            (short) 63,
                            caveSec.packedVoxelQuads(),
                            caveSec.macroCards16(),
                            caveSec.biomePalette(),
                            caveSec.volumetricSidecar()));
            sidecarBytes += caveSec.volumetricSidecar().length;
            // Buried 0xFF sections per column (0 B sidecar)
            long nkBuried = PackedNodeKey.fromSection(0, sx, 2, sz);
            pageNodes.add(
                    new VclodV5Codec.PageNodeEntry(
                            nkBuried,
                            (byte) 1,
                            (byte) 0xFF,
                            (byte) 0x00,
                            (short) 0,
                            (short) 32,
                            (short) 47,
                            new int[] {0x0020_0001, 1},
                            new int[0],
                            new int[] {0xFFFFFFFF}));
        }

        VclodCodec.ReusableByteBuffer bufWith = new VclodCodec.ReusableByteBuffer(131_072);
        // Warm JVM C2 JIT cleanly before timing page encode
        for (int w = 0; w < 32; w++) {
            VclodV5Codec.encodeRawPage(pageNodes, VclodCodec.IDENTITY_KEY_LOOKUP, bufWith);
        }

        long bestNs = Long.MAX_VALUE;
        int rawWith = 0;
        for (int r = 0; r < 5; r++) {
            long t0 = System.nanoTime();
            rawWith =
                    VclodV5Codec.encodeRawPage(pageNodes, VclodCodec.IDENTITY_KEY_LOOKUP, bufWith);
            bestNs = Math.min(bestNs, System.nanoTime() - t0);
        }
        double pageMs = bestNs / 1_000_000.0;

        List<VclodV5Codec.PageNodeEntry> baseNodes = new ArrayList<>(pageNodes.size());
        for (VclodV5Codec.PageNodeEntry n : pageNodes) {
            baseNodes.add(
                    new VclodV5Codec.PageNodeEntry(
                            n.nodeKey(),
                            n.lodLevel(),
                            n.nodeFullOpaque8(),
                            n.uniformLight(),
                            n.visibilityMask(),
                            n.minWorldY(),
                            n.maxWorldY(),
                            n.packedVoxelQuads(),
                            n.macroCards16(),
                            n.localBiomePalette()));
        }
        int rawBase =
                VclodV5Codec.encodeRawPage(baseNodes, VclodCodec.IDENTITY_KEY_LOOKUP, bufWith);
        double overheadPct = rawBase > 0 ? ((double) (rawWith - rawBase) * 100.0) / rawBase : 0.0;
        double amortized = (double) sidecarBytes / (double) totalSections;

        // Verify 4 B -> 2 B kill-switch degrades cleanly when budget is breached.
        byte[] downgraded = VolumetricSidecar.rewriteAsCompact2B(surfaceSec.volumetricSidecar());
        VolumetricSidecar.SectionSidecar parsed2B = VolumetricSidecar.decode(downgraded);
        boolean fallbackOk =
                parsed2B != null
                        && parsed2B.compact2B()
                        && downgraded.length < surfaceSec.volumetricSidecar().length;

        boolean ok =
                amortized <= VolumetricSidecar.AMORTIZED_BYTES_PER_SECTION_BUDGET
                        && overheadPct <= VolumetricSidecar.MAX_SIDECAR_OVERHEAD_PCT
                        && pageMs <= 2.5
                        && fallbackOk;
        return new SidecarBenchmarkResult(
                ok,
                totalSections,
                cols * 2,
                sidecarBytes,
                amortized,
                overheadPct,
                pageMs,
                fallbackOk);
    }

    private static boolean yInTreeCanopy(int h) {
        return h + 2 < 16;
    }
}
