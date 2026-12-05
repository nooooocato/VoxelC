package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.meshing.GreedyMesher;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Background-thread mesher and binary Stream 0/1 packer (FR-4).
 *
 * <p>Runs {@link GreedyMesher#mesh(SectionSnapshot)} and binary packing off the render thread
 * inside {@code voxelc-mesher-*}, reusing per-thread {@link ThreadLocal} scratch buffers so the
 * main render thread performs zero meshing or quad-packing allocations.
 */
public final class BackgroundSectionPacker {

    /** Pre-meshed, pre-packed binary payloads ready for direct GPU staging. */
    public record PackedSectionPayload(
            byte[] voxelQuads,
            int voxelQuadCount,
            byte[] generalQuads,
            byte[] generalLodSidecars,
            int generalQuadCount,
            byte[] occupancy,
            byte[] lightGrid,
            byte[] biomePalette,
            int biomePaletteBytes,
            boolean hasTranslucent,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints
    ) {
        public PackedSectionPayload(
                byte[] voxelQuads,
                int voxelQuadCount,
                byte[] generalQuads,
                int generalQuadCount,
                byte[] occupancy,
                byte[] lightGrid,
                byte[] biomePalette,
                int biomePaletteBytes,
                boolean hasTranslucent,
                short visibilityMask,
                SectionMetaLayout.Stream1Bounds stream1Bounds,
                SectionMetaLayout.Stream0LayoutHints stream0Hints
        ) {
            this(voxelQuads, voxelQuadCount, generalQuads, EMPTY_BYTES, generalQuadCount,
                    occupancy, lightGrid, biomePalette, biomePaletteBytes,
                    hasTranslucent, visibilityMask, stream1Bounds, stream0Hints);
        }

        public PackedSectionPayload(
                byte[] voxelQuads,
                int voxelQuadCount,
                byte[] generalQuads,
                int generalQuadCount,
                byte[] occupancy,
                byte[] lightGrid,
                byte[] biomePalette,
                int biomePaletteBytes,
                boolean hasTranslucent,
                short visibilityMask,
                SectionMetaLayout.Stream1Bounds stream1Bounds
        ) {
            this(voxelQuads, voxelQuadCount, generalQuads, EMPTY_BYTES, generalQuadCount,
                    occupancy, lightGrid, biomePalette, biomePaletteBytes,
                    hasTranslucent, visibilityMask, stream1Bounds,
                    SectionMetaLayout.Stream0LayoutHints.EMPTY);
        }

        public PackedSectionPayload(
                byte[] voxelQuads,
                int voxelQuadCount,
                byte[] generalQuads,
                int generalQuadCount,
                byte[] occupancy,
                byte[] lightGrid,
                byte[] biomePalette,
                int biomePaletteBytes,
                boolean hasTranslucent,
                short visibilityMask
        ) {
            this(voxelQuads, voxelQuadCount, generalQuads, EMPTY_BYTES, generalQuadCount,
                    occupancy, lightGrid, biomePalette, biomePaletteBytes,
                    hasTranslucent, visibilityMask, SectionMetaLayout.Stream1Bounds.EMPTY,
                    SectionMetaLayout.Stream0LayoutHints.EMPTY);
        }

        public PackedSectionPayload(
                byte[] voxelQuads,
                int voxelQuadCount,
                byte[] generalQuads,
                int generalQuadCount,
                byte[] occupancy,
                byte[] lightGrid,
                byte[] biomePalette,
                int biomePaletteBytes,
                boolean hasTranslucent
        ) {
            this(voxelQuads, voxelQuadCount, generalQuads, EMPTY_BYTES, generalQuadCount,
                    occupancy, lightGrid, biomePalette, biomePaletteBytes,
                    hasTranslucent, SectionVisibilityBuilder.ALL_VISIBLE,
                    SectionMetaLayout.Stream1Bounds.EMPTY,
                    SectionMetaLayout.Stream0LayoutHints.EMPTY);
        }

        /** Returns total packed byte size across all GPU upload buffers for this section. */
        public long totalBytes() {
            return (long) voxelQuads.length
                    + generalQuads.length
                    + generalLodSidecars.length
                    + occupancy.length
                    + lightGrid.length
                    + biomePaletteBytes;
        }
    }

    private static final class ThreadScratch {
        ByteBuffer voxelBuf = ByteBuffer.allocate(4096 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer generalBuf = ByteBuffer.allocate(1024 * GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer sidecarBuf = ByteBuffer.allocate(1024 * StaticGeneralLodSidecarLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);

        ByteBuffer ensureVoxelCapacity(int bytes) {
            if (voxelBuf.capacity() < bytes) {
                voxelBuf = ByteBuffer.allocate(Math.max(bytes, voxelBuf.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
            }
            voxelBuf.clear();
            return voxelBuf;
        }

        ByteBuffer ensureGeneralCapacity(int bytes) {
            if (generalBuf.capacity() < bytes) {
                generalBuf = ByteBuffer.allocate(Math.max(bytes, generalBuf.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
            }
            generalBuf.clear();
            return generalBuf;
        }

        ByteBuffer ensureSidecarCapacity(int bytes) {
            if (sidecarBuf.capacity() < bytes) {
                sidecarBuf = ByteBuffer.allocate(Math.max(bytes, sidecarBuf.capacity() * 2))
                        .order(ByteOrder.LITTLE_ENDIAN);
            }
            sidecarBuf.clear();
            return sidecarBuf;
        }
    }

    private static final ThreadLocal<ThreadScratch> SCRATCH = ThreadLocal.withInitial(ThreadScratch::new);
    private static final byte[] EMPTY_BYTES = new byte[0];

    private BackgroundSectionPacker() {
    }

    /**
     * Meshes {@code extracted.snapshot()} and packs all GPU pool payloads using thread-local
     * scratch buffers.
     *
     * @param extracted extracted section snapshot + Stream 1 quads
     * @return immutable binary payloads ready for {@code VmaRegionArena.uploadSection}
     */
    public static PackedSectionPayload pack(SubchunkExtractor.ExtractedSection extracted) {
        Objects.requireNonNull(extracted, "extracted");
        SectionSnapshot snap = extracted.snapshot();
        GreedyMesher.MeshResult mesh = GreedyMesher.mesh(snap);
        List<QuadData> voxelQuads = mesh.quads();
        Stream1QuadList stream1 = extracted.stream1();
        List<GeneralQuadLayout.GeneralQuad> generalQuads = stream1.quads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> generalSidecars = stream1.sidecars();
        ThreadScratch scratch = SCRATCH.get();

        byte[] voxelBytes = EMPTY_BYTES;
        int voxelCount = voxelQuads.size();
        if (voxelCount > 0) {
            int len = voxelCount * QuadData.BYTE_SIZE;
            ByteBuffer buf = scratch.ensureVoxelCapacity(len);
            for (int i = 0; i < voxelCount; i++) {
                voxelQuads.get(i).writeTo(buf, i * QuadData.BYTE_SIZE);
            }
            voxelBytes = new byte[len];
            buf.position(0).limit(len);
            buf.get(voxelBytes);
        }

        byte[] generalBytes = EMPTY_BYTES;
        byte[] sidecarBytes = EMPTY_BYTES;
        int generalCount = generalQuads.size();
        boolean hasTranslucent = false;
        if (generalCount > 0) {
            int len = generalCount * GeneralQuadLayout.BYTE_SIZE;
            ByteBuffer buf = scratch.ensureGeneralCapacity(len);
            int sidecarLen = generalCount * StaticGeneralLodSidecarLayout.BYTE_SIZE;
            ByteBuffer sidecarBuf = scratch.ensureSidecarCapacity(sidecarLen);
            for (int i = 0; i < generalCount; i++) {
                GeneralQuadLayout.GeneralQuad q = generalQuads.get(i);
                GeneralQuadLayout.writeTo(q, buf, i * GeneralQuadLayout.BYTE_SIZE);
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar = i < generalSidecars.size()
                        ? generalSidecars.get(i)
                        : StaticGeneralLodSidecarLayout.EMPTY;
                StaticGeneralLodSidecarLayout.writeTo(
                        sidecar, sidecarBuf, i * StaticGeneralLodSidecarLayout.BYTE_SIZE);
                if (!hasTranslucent
                        && GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                    hasTranslucent = true;
                }
            }
            generalBytes = new byte[len];
            buf.position(0).limit(len);
            buf.get(generalBytes);
            sidecarBytes = new byte[sidecarLen];
            sidecarBuf.position(0).limit(sidecarLen);
            sidecarBuf.get(sidecarBytes);
        }

        byte[] occBytes = new byte[VoxelCoords.OCCUPANCY_WORDS * Long.BYTES];
        long[] occWords = mesh.occupancyBitmap();
        if (occWords != null) {
            ByteBuffer occView = ByteBuffer.wrap(occBytes).order(ByteOrder.LITTLE_ENDIAN);
            int count = Math.min(VoxelCoords.OCCUPANCY_WORDS, occWords.length);
            for (int i = 0; i < count; i++) {
                occView.putLong(i * Long.BYTES, occWords[i]);
            }
        }

        byte[] rawLight = snap.lightGrid();
        byte[] lightBytes = rawLight != null
                ? Arrays.copyOf(rawLight, VoxelCoords.PADDED_VOLUME)
                : new byte[VoxelCoords.PADDED_VOLUME];

        int[] rawPalette = snap.biomePalette();
        int paletteCount = effectiveBiomePaletteCount(rawPalette);
        int paletteByteLen = paletteCount * Integer.BYTES;
        byte[] paletteBytes = new byte[paletteByteLen];
        if (paletteCount > 0) {
            ByteBuffer palView = ByteBuffer.wrap(paletteBytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < paletteCount; i++) {
                palView.putInt(i * Integer.BYTES, rawPalette[i]);
            }
        }

        short visibilityMask = SectionVisibilityBuilder.build(snap.solidOpaque(), snap.solidVoxelCount());
        CompiledLodTable activeLodTable = extracted.lodTable() != null
                ? extracted.lodTable()
                : MicroLodGsonLoader.defaultTable();
        SectionMetaLayout.Stream1Bounds stream1Bounds = SectionMetaLayout.computeSortedBounds(
                stream1, activeLodTable::survivalBucket);
        SectionMetaLayout.Stream0LayoutHints stream0Hints = SectionMetaLayout.Stream0LayoutHints.of(
                mesh.dirEnds(),
                SectionMetaLayout.detectUniformLight(lightBytes));

        return new PackedSectionPayload(
                voxelBytes, voxelCount,
                generalBytes, sidecarBytes, generalCount,
                occBytes, lightBytes,
                paletteBytes, paletteByteLen,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints);
    }

    /** Returns the trimmed biome palette entry count (trailing {@code 0xFFFFFFFF} omitted). */
    public static int effectiveBiomePaletteCount(int[] palette) {
        if (palette == null || palette.length == 0) {
            return 0;
        }
        int lastUsed = 0;
        for (int i = palette.length - 1; i >= 1; i--) {
            if (palette[i] != 0xFFFFFFFF) {
                lastUsed = i;
                break;
            }
        }
        return lastUsed + 1;
    }
}
