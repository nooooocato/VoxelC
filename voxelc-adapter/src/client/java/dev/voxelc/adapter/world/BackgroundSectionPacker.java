package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.lod.VclodCodec;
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
            byte[] lightGrid,
            byte[] biomePalette,
            int biomePaletteBytes,
            boolean hasTranslucent,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel,
            boolean lightOnly
    ) {
        public PackedSectionPayload {
            lodLevel = Math.clamp(lodLevel, 0, SectionMetaLayout.LOD_MASK);
        }

        /** Constructor defaulting {@code lightOnly = false}. */
        public PackedSectionPayload(
                byte[] voxelQuads,
                int voxelQuadCount,
                byte[] generalQuads,
                byte[] generalLodSidecars,
                int generalQuadCount,
                byte[] lightGrid,
                byte[] biomePalette,
                int biomePaletteBytes,
                boolean hasTranslucent,
                short visibilityMask,
                SectionMetaLayout.Stream1Bounds stream1Bounds,
                SectionMetaLayout.Stream0LayoutHints stream0Hints,
                int lodLevel
        ) {
            this(voxelQuads, voxelQuadCount, generalQuads, generalLodSidecars, generalQuadCount,
                    lightGrid, biomePalette, biomePaletteBytes, hasTranslucent, visibilityMask,
                    stream1Bounds, stream0Hints, lodLevel, false);
        }

        /** Backward-compatible constructor defaulting {@code lodLevel = 0, lightOnly = false}. */
        public PackedSectionPayload(
                byte[] voxelQuads,
                int voxelQuadCount,
                byte[] generalQuads,
                byte[] generalLodSidecars,
                int generalQuadCount,
                byte[] lightGrid,
                byte[] biomePalette,
                int biomePaletteBytes,
                boolean hasTranslucent,
                short visibilityMask,
                SectionMetaLayout.Stream1Bounds stream1Bounds,
                SectionMetaLayout.Stream0LayoutHints stream0Hints
        ) {
            this(voxelQuads, voxelQuadCount, generalQuads, generalLodSidecars, generalQuadCount,
                    lightGrid, biomePalette, biomePaletteBytes, hasTranslucent, visibilityMask,
                    stream1Bounds, stream0Hints, 0, false);
        }

        /** Returns total packed byte size across all GPU upload buffers for this section. */
        public long totalBytes() {
            return (long) voxelQuads.length
                    + generalQuads.length
                    + generalLodSidecars.length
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

        byte[] rawLight = snap.lightGrid();
        byte[] lightBytes = rawLight != null
                ? Arrays.copyOf(rawLight, VoxelCoords.PADDED_VOLUME)
                : new byte[VoxelCoords.PADDED_VOLUME];

        int[] rawPalette = snap.biomePalette();
        int paletteCount = effectiveBiomePaletteCount(rawPalette);
        int paletteByteLen = paletteCount * Integer.BYTES;
        byte[] paletteBytes = paletteByteLen > 0 ? new byte[paletteByteLen] : EMPTY_BYTES;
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
        SectionMetaLayout.Stream1Bounds stream1Bounds = stream1.computeSortedBounds(
                activeLodTable::survivalBucket);
        SectionMetaLayout.Stream0LayoutHints stream0Hints = SectionMetaLayout.Stream0LayoutHints.of(
                mesh.dirEnds(),
                SectionMetaLayout.detectUniformLight(lightBytes));

        return new PackedSectionPayload(
                voxelBytes, voxelCount,
                generalBytes, sidecarBytes, generalCount,
                lightBytes,
                paletteBytes, paletteByteLen,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                0);
    }

    /**
     * Packs a light-only {@code DIRTY_LIGHT} payload routed directly to
     * {@code VmaRegionArena.updateSectionLighting} with zero geometry extraction or remesh.
     */
    public static PackedSectionPayload packLightOnly(byte[] lightGrid, int lodLevel) {
        byte[] lightBytes = lightGrid != null && lightGrid.length >= VoxelCoords.PADDED_VOLUME
                ? Arrays.copyOf(lightGrid, VoxelCoords.PADDED_VOLUME)
                : new byte[VoxelCoords.PADDED_VOLUME];
        return new PackedSectionPayload(
                EMPTY_BYTES, 0,
                EMPTY_BYTES, EMPTY_BYTES, 0,
                lightBytes,
                EMPTY_BYTES, 0,
                false,
                SectionVisibilityBuilder.ALL_VISIBLE,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                SectionMetaLayout.Stream0LayoutHints.EMPTY,
                lodLevel,
                true);
    }

    /**
     * Packs a downsampled {@code LOD >= 1} macro-section produced by {@link MacroVoxelDownsampler}
     * with {@code 0} LightGrid VRAM (uses {@code FLAG_UNIFORM_LIGHT}), exact 6-direction {@code dirEnds},
     * and optional {@code LOD 1} Stream-1 greedy translucent water/glass sheets.
     */
    public static PackedSectionPayload packMacroSection(
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight
    ) {
        Objects.requireNonNull(section, "section");
        return packMacroWords(
                section.lodLevel(),
                section.packedVoxelQuads(),
                section.generalQuads(),
                section.biomePalette(),
                section.biomePaletteCount(),
                visibilityMask,
                uniformLight);
    }

    /** Packs a warm {@code .vclod} region-cache entry into a ready-to-upload {@code LOD >= 1} payload. */
    public static PackedSectionPayload packVclodEntry(VclodCodec.RegionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        int[] palette = entry.biomePalette();
        return packMacroWords(
                entry.lodLevel() & 0xFF,
                entry.packedVoxelQuads(),
                Stream1QuadList.EMPTY,
                palette,
                palette.length,
                entry.visibilityMask(),
                entry.uniformLight());
    }

    private static PackedSectionPayload packMacroWords(
            int lodLevel,
            int[] packedVoxelQuads,
            Stream1QuadList generalList,
            int[] rawPalette,
            int paletteLen,
            short visibilityMask,
            byte uniformLight
    ) {
        int quadCount = packedVoxelQuads != null ? (packedVoxelQuads.length / 2) : 0;
        byte[] voxelBytes = EMPTY_BYTES;
        int[] dirEnds = null;
        if (quadCount > 0) {
            voxelBytes = new byte[quadCount * QuadData.BYTE_SIZE];
            ByteBuffer view = ByteBuffer.wrap(voxelBytes).order(ByteOrder.LITTLE_ENDIAN);
            int[] counts = new int[6];
            int prevDir = 0;
            boolean sortedByDir = true;
            for (int i = 0; i < quadCount; i++) {
                int w0 = packedVoxelQuads[i * 2];
                int w1 = packedVoxelQuads[i * 2 + 1];
                view.putInt(i * QuadData.BYTE_SIZE, w0);
                view.putInt(i * QuadData.BYTE_SIZE + Integer.BYTES, w1);
                int dir = QuadData.unpack(w0, w1).direction().dir();
                if (dir < prevDir) {
                    sortedByDir = false;
                }
                prevDir = dir;
                counts[dir]++;
            }
            if (sortedByDir && quadCount <= 0xFFFF) {
                dirEnds = new int[6];
                int accum = 0;
                for (int d = 0; d < 6; d++) {
                    accum += counts[d];
                    dirEnds[d] = accum;
                }
            }
        }

        int generalCount = generalList != null ? generalList.size() : 0;
        byte[] generalBytes = EMPTY_BYTES;
        byte[] sidecarBytes = EMPTY_BYTES;
        boolean hasTranslucent = false;
        if (generalCount > 0) {
            generalBytes = new byte[generalCount * GeneralQuadLayout.BYTE_SIZE];
            sidecarBytes = new byte[generalCount * StaticGeneralLodSidecarLayout.BYTE_SIZE];
            ByteBuffer gBuf = ByteBuffer.wrap(generalBytes).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer sBuf = ByteBuffer.wrap(sidecarBytes).order(ByteOrder.LITTLE_ENDIAN);
            List<GeneralQuadLayout.GeneralQuad> gQuads = generalList.quads();
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> gSidecars = generalList.sidecars();
            for (int i = 0; i < generalCount; i++) {
                GeneralQuadLayout.GeneralQuad gq = gQuads.get(i);
                GeneralQuadLayout.writeTo(gq, gBuf, i * GeneralQuadLayout.BYTE_SIZE);
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc =
                        i < gSidecars.size() ? gSidecars.get(i) : StaticGeneralLodSidecarLayout.EMPTY;
                StaticGeneralLodSidecarLayout.writeTo(sc, sBuf, i * StaticGeneralLodSidecarLayout.BYTE_SIZE);
                if (!hasTranslucent
                        && GeneralQuadLayout.renderLayer(gq.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                    hasTranslucent = true;
                }
            }
        }

        int boundedLen = Math.min(Math.max(0, paletteLen), rawPalette != null ? rawPalette.length : 0);
        int effectivePalCount = effectiveBiomePaletteCount(rawPalette, boundedLen);
        int paletteByteLen = effectivePalCount * Integer.BYTES;
        byte[] paletteBytes = paletteByteLen > 0 ? new byte[paletteByteLen] : EMPTY_BYTES;
        if (effectivePalCount > 0) {
            ByteBuffer palView = ByteBuffer.wrap(paletteBytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < effectivePalCount; i++) {
                palView.putInt(i * Integer.BYTES, rawPalette[i]);
            }
        }

        SectionMetaLayout.Stream0LayoutHints hints = SectionMetaLayout.Stream0LayoutHints.of(
                dirEnds,
                new SectionMetaLayout.LightUniformity(true, uniformLight & 0xFF));
        return new PackedSectionPayload(
                voxelBytes, quadCount,
                generalBytes, sidecarBytes, generalCount,
                EMPTY_BYTES,
                paletteBytes, paletteByteLen,
                hasTranslucent,
                visibilityMask,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                hints,
                Math.clamp(lodLevel, 1, SectionMetaLayout.LOD_MASK));
    }

    /**
     * Returns the trimmed biome palette entry count, skipping allocation ({@code 0}) for untinted
     * sections where every entry is default white {@code 0xFFFFFFFF} (including {@code effectiveCount <= 1}
     * with only slot 0 default white).
     */
    public static int effectiveBiomePaletteCount(int[] palette) {
        return palette == null ? 0 : effectiveBiomePaletteCount(palette, palette.length);
    }

    private static int effectiveBiomePaletteCount(int[] palette, int length) {
        if (palette == null || length <= 0) {
            return 0;
        }
        int limit = Math.min(length, palette.length);
        for (int i = limit - 1; i >= 0; i--) {
            if (palette[i] != 0xFFFFFFFF) {
                return i + 1;
            }
        }
        return 0;
    }
}
