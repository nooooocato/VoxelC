package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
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
            byte[] voxelQuads, int voxelQuadCount,
            byte[] generalQuads, int generalQuadCount,
            byte[] lightGrid, byte[] biomePalette, int biomePaletteBytes,
            boolean hasTranslucent, short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds, SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel, boolean lightOnly) {
        public PackedSectionPayload {
            lodLevel = Math.clamp(lodLevel, 0, SectionMetaLayout.LOD_MASK);
        }

        public PackedSectionPayload(
                byte[] voxelQuads, int voxelQuadCount,
                byte[] generalQuads, int generalQuadCount,
                byte[] lightGrid, byte[] biomePalette, int biomePaletteBytes,
                boolean hasTranslucent, short visibilityMask,
                SectionMetaLayout.Stream1Bounds stream1Bounds, SectionMetaLayout.Stream0LayoutHints stream0Hints,
                int lodLevel) {
            this(voxelQuads, voxelQuadCount, generalQuads, generalQuadCount,
                    lightGrid, biomePalette, biomePaletteBytes, hasTranslucent, visibilityMask,
                    stream1Bounds, stream0Hints, lodLevel, false);
        }

        public PackedSectionPayload(
                byte[] voxelQuads, int voxelQuadCount,
                byte[] generalQuads, int generalQuadCount,
                byte[] lightGrid, byte[] biomePalette, int biomePaletteBytes,
                boolean hasTranslucent, short visibilityMask,
                SectionMetaLayout.Stream1Bounds stream1Bounds, SectionMetaLayout.Stream0LayoutHints stream0Hints) {
            this(voxelQuads, voxelQuadCount, generalQuads, generalQuadCount,
                    lightGrid, biomePalette, biomePaletteBytes, hasTranslucent, visibilityMask,
                    stream1Bounds, stream0Hints, 0, false);
        }

        public long totalBytes() {
            return (long) voxelQuads.length + generalQuads.length
                    + lightGrid.length + biomePaletteBytes;
        }
    }

    private static final class ThreadScratch {
        ByteBuffer generalBuf = allocLe(1024 * GeneralQuadLayout.BYTE_SIZE);

        private static ByteBuffer allocLe(int bytes) {
            return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        private static ByteBuffer ensure(ByteBuffer buf, int bytes) {
            return (buf.capacity() < bytes ? allocLe(Math.max(bytes, buf.capacity() * 2)) : buf).clear();
        }

        ByteBuffer ensureGeneralCapacity(int bytes) { return generalBuf = ensure(generalBuf, bytes); }
    }

    private static final ThreadLocal<ThreadScratch> SCRATCH = ThreadLocal.withInitial(ThreadScratch::new);
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final PackedSectionPayload[] EMPTY_AIR_BY_LOD = buildEmptyAirPayloads();

    private static PackedSectionPayload[] buildEmptyAirPayloads() {
        PackedSectionPayload[] arr = new PackedSectionPayload[SectionMetaLayout.LOD_MASK + 1];
        for (int lod = 0; lod < arr.length; lod++) {
            arr[lod] = new PackedSectionPayload(
                    EMPTY_BYTES, 0, EMPTY_BYTES, 0,
                    EMPTY_BYTES, EMPTY_BYTES, 0, false,
                    SectionVisibilityBuilder.ALL_VISIBLE,
                    SectionMetaLayout.Stream1Bounds.EMPTY,
                    SectionMetaLayout.Stream0LayoutHints.EMPTY,
                    lod, false);
        }
        return arr;
    }

    /** Returns a shared zero-allocation empty payload for {@code centerOnlyAir} sections. */
    public static PackedSectionPayload emptyAirPayload(int lodLevel) {
        return EMPTY_AIR_BY_LOD[Math.clamp(lodLevel, 0, SectionMetaLayout.LOD_MASK)];
    }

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
        Stream1QuadList stream1 = extracted.stream1();
        return packDirect(extracted.snapshot(), stream1.quads(), true);
    }

    /**
     * Packs directly from caller-owned {@link SectionSnapshot} and Stream 1 quad list without
     * copying immutable {@link Stream1QuadList} views or redundantly cloning freshly-allocated light grids.
     */
    static PackedSectionPayload packDirect(
            SectionSnapshot snap,
            List<GeneralQuadLayout.GeneralQuad> generalQuads,
            boolean copyLightGrid) {
        GreedyMesher.PackedBytesResult mesh = GreedyMesher.meshToPackedBytes(snap);
        byte[] voxelBytes = mesh.voxelQuadBytes();
        int voxelCount = mesh.quadCount();
        ThreadScratch scratch = SCRATCH.get();

        byte[] generalBytes = EMPTY_BYTES;
        int generalCount = generalQuads.size();
        boolean hasTranslucent = false;
        if (generalCount > 0) {
            int len = generalCount * GeneralQuadLayout.BYTE_SIZE;
            ByteBuffer buf = scratch.ensureGeneralCapacity(len);
            for (int i = 0; i < generalCount; i++) {
                GeneralQuadLayout.GeneralQuad q = generalQuads.get(i);
                GeneralQuadLayout.writeTo(q, buf, i * GeneralQuadLayout.BYTE_SIZE);
                if (!hasTranslucent
                        && GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                    hasTranslucent = true;
                }
            }
            generalBytes = new byte[len];
            buf.position(0).limit(len);
            buf.get(generalBytes);
        }

        byte[] rawLight = snap.lightGrid();
        byte[] lightBytes;
        if (rawLight == null) {
            lightBytes = new byte[VoxelCoords.PADDED_VOLUME];
        } else if (copyLightGrid || rawLight.length != VoxelCoords.PADDED_VOLUME) {
            lightBytes = Arrays.copyOf(rawLight, VoxelCoords.PADDED_VOLUME);
        } else {
            lightBytes = rawLight;
        }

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
        SectionMetaLayout.Stream1Bounds stream1Bounds = SectionMetaLayout.computeSortedBounds(generalQuads);
        SectionMetaLayout.Stream0LayoutHints stream0Hints = SectionMetaLayout.Stream0LayoutHints.of(
                mesh.dirEnds(),
                SectionMetaLayout.detectUniformLight(lightBytes));

        return new PackedSectionPayload(
                voxelBytes, voxelCount,
                generalBytes, generalCount,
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
                EMPTY_BYTES, 0,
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
        return packVclodEntry(entry, null);
    }

    /**
     * Packs a warm {@code .vclod} region-cache entry into a ready-to-upload {@code LOD >= 1} payload,
     * expanding any retained {@code MacroCard16} Stream-1 proxies using fresh live Tier-A/Tier-B UVs.
     */
    public static PackedSectionPayload packVclodEntry(
            VclodCodec.RegionEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        Objects.requireNonNull(entry, "entry");
        int[] palette = entry.biomePalette();
        int[] cards = entry.macroCards16();
        dev.voxelc.core.lod.MacroCard16.ExpandedGeneralBytes expanded =
                (cards != null && cards.length >= dev.voxelc.core.lod.MacroCard16.INT_STRIDE)
                        ? dev.voxelc.core.lod.MacroCard16.expandToPackedGeneralBytes(
                                cards, cards.length / dev.voxelc.core.lod.MacroCard16.INT_STRIDE, uvLookup)
                        : dev.voxelc.core.lod.MacroCard16.ExpandedGeneralBytes.EMPTY;
        return packMacroWordsPreExpanded(
                entry.lodLevel() & 0xFF,
                entry.packedVoxelQuads(),
                expanded.generalQuads(),
                expanded.generalQuadCount(),
                expanded.hasTranslucent(),
                palette,
                palette.length,
                entry.visibilityMask(),
                entry.uniformLight());
    }

    /**
     * Packs a canonical {@code nodeShift = 2..4} super-node {@link dev.voxelc.core.lod.VclodV5Codec.PageNodeEntry}
     * directly for GPU upload (expanding {@code LOD 2 MacroCard16} proxies directly to bytes).
     */
    public static PackedSectionPayload packSuperNodeEntry(
            dev.voxelc.core.lod.VclodV5Codec.PageNodeEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        Objects.requireNonNull(entry, "entry");
        int[] palette = entry.localBiomePalette();
        int[] cards = entry.macroCards16();
        dev.voxelc.core.lod.MacroCard16.ExpandedGeneralBytes expanded =
                (cards != null && cards.length >= dev.voxelc.core.lod.MacroCard16.INT_STRIDE)
                        ? dev.voxelc.core.lod.MacroCard16.expandToPackedGeneralBytes(
                                cards, cards.length / dev.voxelc.core.lod.MacroCard16.INT_STRIDE, uvLookup)
                        : dev.voxelc.core.lod.MacroCard16.ExpandedGeneralBytes.EMPTY;
        return packMacroWordsPreExpanded(
                entry.lodLevel() & 0xFF,
                entry.packedVoxelQuads(),
                expanded.generalQuads(),
                expanded.generalQuadCount(),
                expanded.hasTranslucent(),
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
        int generalCount = generalList != null ? generalList.size() : 0;
        byte[] generalBytes = EMPTY_BYTES;
        boolean hasTranslucent = false;
        if (generalCount > 0) {
            generalBytes = new byte[generalCount * GeneralQuadLayout.BYTE_SIZE];
            ByteBuffer gBuf = ByteBuffer.wrap(generalBytes).order(ByteOrder.LITTLE_ENDIAN);
            List<GeneralQuadLayout.GeneralQuad> gQuads = generalList.quads();
            for (int i = 0; i < generalCount; i++) {
                GeneralQuadLayout.GeneralQuad gq = gQuads.get(i);
                GeneralQuadLayout.writeTo(gq, gBuf, i * GeneralQuadLayout.BYTE_SIZE);
                if (!hasTranslucent
                        && GeneralQuadLayout.renderLayer(gq.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                    hasTranslucent = true;
                }
            }
        }
        return packMacroWordsPreExpanded(
                lodLevel, packedVoxelQuads, generalBytes, generalCount, hasTranslucent,
                rawPalette, paletteLen, visibilityMask, uniformLight);
    }

    private static PackedSectionPayload packMacroWordsPreExpanded(
            int lodLevel,
            int[] packedVoxelQuads,
            byte[] generalBytes,
            int generalCount,
            boolean hasTranslucent,
            int[] rawPalette,
            int paletteLen,
            short visibilityMask,
            byte uniformLight
    ) {
        int quadCount = packedVoxelQuads != null ? (packedVoxelQuads.length / 2) : 0;
        byte[] voxelBytes = EMPTY_BYTES;
        int[] dirEnds = null;
        boolean anyVoxelBiomeTint = false;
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
                if (!anyVoxelBiomeTint
                        && ((w0 & QuadData.FLAG_BIOME_TINT) != 0 || ((w1 >>> 24) & 0xFF) != 0)) {
                    anyVoxelBiomeTint = true;
                }
                int dir = QuadData.unpackDirectionDir(w0);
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

        int boundedLen = Math.min(Math.max(0, paletteLen), rawPalette != null ? rawPalette.length : 0);
        int effectivePalCount = (anyVoxelBiomeTint || generalCount > 0)
                ? effectiveBiomePaletteCount(rawPalette, boundedLen)
                : 0;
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
                generalBytes != null ? generalBytes : EMPTY_BYTES, generalCount,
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
