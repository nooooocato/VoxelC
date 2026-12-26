package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.meshing.GreedyMesher;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Pure-Java binary Stream 0/1 payload packer for LOD 0 sections, light-only updates, macro
 * sections, and {@code .vclod} / super-node entries (FR-4).
 */
public final class SectionPayloadPacker {

    private static final class ThreadScratch {
        ByteBuffer generalBuf = allocLe(1024 * GeneralQuadLayout.BYTE_SIZE);

        private static ByteBuffer allocLe(int bytes) {
            return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        private static ByteBuffer ensure(ByteBuffer buf, int bytes) {
            return (buf.capacity() < bytes ? allocLe(Math.max(bytes, buf.capacity() * 2)) : buf)
                    .clear();
        }

        ByteBuffer ensureGeneralCapacity(int bytes) {
            return generalBuf = ensure(generalBuf, bytes);
        }
    }

    private static final ThreadLocal<ThreadScratch> SCRATCH =
            ThreadLocal.withInitial(ThreadScratch::new);
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final PackedSectionPayload[] EMPTY_AIR_BY_LOD = buildEmptyAirPayloads();

    private static PackedSectionPayload[] buildEmptyAirPayloads() {
        PackedSectionPayload[] arr = new PackedSectionPayload[SectionMetaLayout.LOD_MASK + 1];
        for (int lod = 0; lod < arr.length; lod++) {
            arr[lod] =
                    new PackedSectionPayload(
                            EMPTY_BYTES,
                            0,
                            EMPTY_BYTES,
                            0,
                            EMPTY_BYTES,
                            EMPTY_BYTES,
                            0,
                            false,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            SectionMetaLayout.Stream1Bounds.EMPTY,
                            SectionMetaLayout.Stream0LayoutHints.EMPTY,
                            lod,
                            false,
                            false,
                            0);
        }
        return arr;
    }

    private SectionPayloadPacker() {}

    /** Returns a shared zero-allocation empty payload for {@code centerOnlyAir} sections. */
    public static PackedSectionPayload emptyAirPayload(int lodLevel) {
        return EMPTY_AIR_BY_LOD[Math.clamp(lodLevel, 0, SectionMetaLayout.LOD_MASK)];
    }

    /**
     * Meshes and packs directly from caller-owned {@link SectionSnapshot} and Stream 1 quad list
     * without copying immutable {@link Stream1QuadList} views or redundantly cloning
     * freshly-allocated light grids.
     */
    public static PackedSectionPayload packDirect(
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
                        && GeneralQuadLayout.renderLayer(q.packedMeta())
                                == GeneralQuadLayout.LAYER_TRANSLUCENT) {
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

        short visibilityMask =
                SectionVisibilityBuilder.build(snap.solidOpaque(), snap.solidVoxelCount());
        SectionMetaLayout.Stream1Bounds stream1Bounds =
                SectionMetaLayout.computeSortedBounds(generalQuads);
        SectionMetaLayout.Stream0LayoutHints stream0Hints =
                SectionMetaLayout.Stream0LayoutHints.of(
                        mesh.dirEnds(), SectionMetaLayout.detectUniformLight(lightBytes));

        return new PackedSectionPayload(
                voxelBytes,
                voxelCount,
                generalBytes,
                generalCount,
                lightBytes,
                paletteBytes,
                paletteByteLen,
                hasTranslucent,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                0,
                false,
                false,
                0);
    }

    /**
     * Packs a light-only {@code DIRTY_LIGHT} payload routed directly to {@code
     * VmaRegionArena.updateSectionLighting} with zero geometry extraction or remesh.
     */
    public static PackedSectionPayload packLightOnly(byte[] lightGrid, int lodLevel) {
        byte[] lightBytes =
                lightGrid != null && lightGrid.length >= VoxelCoords.PADDED_VOLUME
                        ? Arrays.copyOf(lightGrid, VoxelCoords.PADDED_VOLUME)
                        : new byte[VoxelCoords.PADDED_VOLUME];
        return new PackedSectionPayload(
                EMPTY_BYTES,
                0,
                EMPTY_BYTES,
                0,
                lightBytes,
                EMPTY_BYTES,
                0,
                false,
                SectionVisibilityBuilder.ALL_VISIBLE,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                SectionMetaLayout.Stream0LayoutHints.EMPTY,
                lodLevel,
                true,
                false,
                0);
    }

    /**
     * Packs a downsampled {@code LOD >= 1} macro-section produced by {@link MacroVoxelDownsampler}
     * with {@code 0} LightGrid VRAM (uses {@code FLAG_UNIFORM_LIGHT}), exact 6-direction {@code
     * dirEnds}, and optional {@code LOD 1} Stream-1 greedy translucent water/glass sheets.
     */
    public static PackedSectionPayload packMacroSection(
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight) {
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

    /**
     * Wraps {@code raw} to flip {@code usedTierBFlag[0]} when any non-default atlas UV is resolved.
     */
    public static MacroVoxelDownsampler.MaterialUvLookup trackingUvLookup(
            MacroVoxelDownsampler.MaterialUvLookup raw, boolean[] usedTierBFlag) {
        if (raw == null) {
            return null;
        }
        return (matId, outUv4) -> {
            boolean ok = raw.resolveAtlasUv(matId, outUv4);
            if (ok
                    && (outUv4[0] != 0.0f
                            || outUv4[1] != 0.0f
                            || outUv4[2] != 1.0f
                            || outUv4[3] != 1.0f)) {
                usedTierBFlag[0] = true;
            }
            return ok;
        };
    }

    /**
     * Packs a warm {@code .vclod} region-cache entry into a ready-to-upload {@code LOD >= 1}
     * payload.
     */
    public static PackedSectionPayload packVclodEntry(VclodCodec.RegionEntry entry) {
        return packVclodEntry(entry, null);
    }

    /**
     * Packs a warm {@code .vclod} region-cache entry into a ready-to-upload {@code LOD >= 1}
     * payload, expanding any retained {@code MacroCard16} Stream-1 proxies using fresh live
     * Tier-A/Tier-B UVs.
     */
    public static PackedSectionPayload packVclodEntry(
            VclodCodec.RegionEntry entry, MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        return packVclodEntry(entry, uvLookup, true);
    }

    /**
     * Packs a warm {@code .vclod} region-cache entry into a ready-to-upload {@code LOD >= 1}
     * payload, keeping native {@code 16³} {@code fine1m} geometry when {@code allowFine1m} is
     * {@code true} or running zero-I/O in-RAM {@link VclodV5Codec#foldSingleFine1mTo2m} otherwise.
     */
    public static PackedSectionPayload packVclodEntry(
            VclodCodec.RegionEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowFine1m) {
        Objects.requireNonNull(entry, "entry");
        VclodCodec.RegionEntry effective =
                (entry.fine1m() && !allowFine1m) ? VclodV5Codec.foldSingleFine1mTo2m(entry) : entry;
        int[] palette = effective.biomePalette();
        int[] cards = effective.macroCards16();
        MacroCard16.ExpandedGeneralBytes expanded =
                (cards != null && cards.length >= MacroCard16.INT_STRIDE)
                        ? MacroCard16.expandToPackedGeneralBytes(
                                cards, cards.length / MacroCard16.INT_STRIDE, uvLookup)
                        : MacroCard16.ExpandedGeneralBytes.EMPTY;
        return packMacroWordsPreExpanded(
                effective.lodLevel() & 0xFF,
                effective.packedVoxelQuads(),
                expanded.generalQuads(),
                expanded.generalQuadCount(),
                expanded.p0Count(),
                expanded.hasTranslucent(),
                palette,
                palette.length,
                effective.visibilityMask(),
                effective.uniformLight(),
                effective.fine1m());
    }

    /**
     * Returns {@code true} when {@code LOD 2 P3} flora continuity stays under {@code 64%} GPU &amp;
     * {@code 2.2 MiB} caps.
     */
    public static boolean shouldAllowLod2P3(int generalPoolUtilPct, long currentLod2P3Bytes) {
        return generalPoolUtilPct < VclodV5Codec.LOD2_P3_STATIC_GENERAL_SKIP_PCT
                && currentLod2P3Bytes < VclodV5Codec.LOD2_P3_MAX_RAM_BYTES;
    }

    /**
     * Packs a canonical {@code nodeShift = 2..4} super-node {@link VclodV5Codec.PageNodeEntry}
     * directly for GPU upload (expanding {@code LOD 2 MacroCard16} proxies directly to bytes).
     */
    public static PackedSectionPayload packSuperNodeEntry(
            VclodV5Codec.PageNodeEntry entry, MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        return packSuperNodeEntryInternal(entry, uvLookup, true, false);
    }

    /**
     * Packs raw macro Stream-0 voxel quads (e.g. from {@code ClipDerivedChildBuilder}) with exact
     * direction-bucket {@code dirEnds} and {@code uniformLight} hints.
     */
    public static PackedSectionPayload packMacroVoxelQuads(
            int lodLevel,
            int[] packedVoxelQuads,
            int[] rawPalette,
            short visibilityMask,
            byte uniformLight,
            boolean fine1mCells) {
        int palLen = rawPalette != null ? rawPalette.length : 0;
        return packMacroWordsPreExpanded(
                lodLevel,
                packedVoxelQuads,
                EMPTY_BYTES,
                0,
                0,
                false,
                rawPalette,
                palLen,
                visibilityMask,
                uniformLight,
                fine1mCells);
    }

    /**
     * Packs a canonical {@code nodeShift = 2..4} super-node with pack-time {@code dSurv <= 650
     * m}-filtered {@code LOD 2 P3 <= 48} gating ({@code skipped} when {@code STATIC_GENERAL_QUAD >=
     * 64%}).
     */
    public static PackedSectionPayload packSuperNodeEntry(
            VclodV5Codec.PageNodeEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowLod2P3) {
        return packSuperNodeEntryInternal(entry, uvLookup, allowLod2P3, true);
    }

    private static PackedSectionPayload packSuperNodeEntryInternal(
            VclodV5Codec.PageNodeEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowLod2P3,
            boolean applyLod2P3Filter) {
        Objects.requireNonNull(entry, "entry");
        int[] palette = entry.localBiomePalette();
        int[] cards = entry.macroCards16();
        if (applyLod2P3Filter
                && entry.lodLevel() == 2
                && cards != null
                && cards.length >= MacroCard16.INT_STRIDE) {
            cards =
                    MacroCard16.filterLod2P3Cards(
                            cards,
                            VclodV5Codec.LOD2_P3_MAX_CARDS_PER_NODE,
                            allowLod2P3,
                            MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        }
        MacroCard16.ExpandedGeneralBytes expanded =
                (cards != null && cards.length >= MacroCard16.INT_STRIDE)
                        ? MacroCard16.expandToPackedGeneralBytes(
                                cards, cards.length / MacroCard16.INT_STRIDE, uvLookup)
                        : MacroCard16.ExpandedGeneralBytes.EMPTY;
        return packMacroWordsPreExpanded(
                entry.lodLevel() & 0xFF,
                entry.packedVoxelQuads(),
                expanded.generalQuads(),
                expanded.generalQuadCount(),
                expanded.p0Count(),
                expanded.hasTranslucent(),
                palette,
                palette.length,
                entry.visibilityMask(),
                entry.uniformLight(),
                false);
    }

    private static PackedSectionPayload packMacroWords(
            int lodLevel,
            int[] packedVoxelQuads,
            Stream1QuadList generalList,
            int[] rawPalette,
            int paletteLen,
            short visibilityMask,
            byte uniformLight) {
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
                        && GeneralQuadLayout.renderLayer(gq.packedMeta())
                                == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                    hasTranslucent = true;
                }
            }
        }
        return packMacroWordsPreExpanded(
                lodLevel,
                packedVoxelQuads,
                generalBytes,
                generalCount,
                0,
                hasTranslucent,
                rawPalette,
                paletteLen,
                visibilityMask,
                uniformLight,
                false);
    }

    /**
     * Single-threaded reusable packing scratch eliminating per-upload {@code byte[]} allocations on
     * the Render Thread when uploading macro {@code LOD >= 1} sections directly into staging
     * memory.
     */
    public static final class DirectMacroPackScratch {
        private static final ByteBuffer EMPTY_LE =
                ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);

        private ByteBuffer voxelBuf =
                ByteBuffer.allocate(512 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        private ByteBuffer generalBuf =
                ByteBuffer.allocate(128 * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        private ByteBuffer paletteBuf =
                ByteBuffer.allocate(64 * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        private final int[] counts = new int[6];
        private final int[] dirEnds = new int[6];
        private final int[] cardMeta3 = new int[3];
        private int voxelQuadCount;
        private int generalQuadCount;
        private int p0GeneralQuadCount;
        private int biomePaletteBytes;
        private boolean hasTranslucent;
        private short visibilityMask;
        private SectionMetaLayout.Stream0LayoutHints stream0Hints =
                SectionMetaLayout.Stream0LayoutHints.EMPTY;
        private int lodLevel;
        private boolean fine1mCells;

        private ByteBuffer ensureVoxelCapacity(int bytes) {
            if (voxelBuf.capacity() < bytes) {
                voxelBuf =
                        ByteBuffer.allocate(Math.max(bytes, voxelBuf.capacity() * 2))
                                .order(ByteOrder.LITTLE_ENDIAN);
            }
            return voxelBuf;
        }

        private ByteBuffer ensureGeneralCapacity(int bytes) {
            if (generalBuf.capacity() < bytes) {
                generalBuf =
                        ByteBuffer.allocate(Math.max(bytes, generalBuf.capacity() * 2))
                                .order(ByteOrder.LITTLE_ENDIAN);
            }
            return generalBuf;
        }

        private ByteBuffer ensurePaletteCapacity(int bytes) {
            if (paletteBuf.capacity() < bytes) {
                paletteBuf =
                        ByteBuffer.allocate(Math.max(bytes, paletteBuf.capacity() * 2))
                                .order(ByteOrder.LITTLE_ENDIAN);
            }
            return paletteBuf;
        }

        public ByteBuffer voxelQuadsBuffer() {
            return voxelQuadCount > 0 ? voxelBuf : EMPTY_LE;
        }

        public int voxelQuadCount() {
            return voxelQuadCount;
        }

        public ByteBuffer generalQuadsBuffer() {
            return generalQuadCount > 0 ? generalBuf : EMPTY_LE;
        }

        public int generalQuadCount() {
            return generalQuadCount;
        }

        public int p0GeneralQuadCount() {
            return p0GeneralQuadCount;
        }

        public ByteBuffer biomePaletteBufferOrNull() {
            return biomePaletteBytes > 0 ? paletteBuf : null;
        }

        public int biomePaletteBytes() {
            return biomePaletteBytes;
        }

        public boolean hasTranslucent() {
            return hasTranslucent;
        }

        public short visibilityMask() {
            return visibilityMask;
        }

        public SectionMetaLayout.Stream0LayoutHints stream0Hints() {
            return stream0Hints;
        }

        public int lodLevel() {
            return lodLevel;
        }

        public boolean fine1mCells() {
            return fine1mCells;
        }
    }

    /**
     * Zero-allocation Render-Thread variant of {@link #packVclodEntry(VclodCodec.RegionEntry,
     * MacroVoxelDownsampler.MaterialUvLookup, boolean)}.
     */
    public static void packVclodEntryInto(
            VclodCodec.RegionEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowFine1m,
            DirectMacroPackScratch scratch) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(scratch, "scratch");
        VclodCodec.RegionEntry effective =
                (entry.fine1m() && !allowFine1m) ? VclodV5Codec.foldSingleFine1mTo2m(entry) : entry;
        int[] palette = effective.biomePalette();
        packMacroCardsAndWordsIntoScratch(
                effective.lodLevel() & 0xFF,
                effective.packedVoxelQuads(),
                effective.macroCards16(),
                uvLookup,
                palette,
                palette.length,
                effective.visibilityMask(),
                effective.uniformLight(),
                effective.fine1m(),
                scratch);
    }

    /**
     * Zero-allocation Render-Thread variant of {@link
     * #packSuperNodeEntry(VclodV5Codec.PageNodeEntry, MacroVoxelDownsampler.MaterialUvLookup,
     * boolean)}.
     */
    public static void packSuperNodeEntryInto(
            VclodV5Codec.PageNodeEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowLod2P3,
            DirectMacroPackScratch scratch) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(scratch, "scratch");
        int[] palette = entry.localBiomePalette();
        int[] cards = entry.macroCards16();
        if (entry.lodLevel() == 2 && cards != null && cards.length >= MacroCard16.INT_STRIDE) {
            cards =
                    MacroCard16.filterLod2P3Cards(
                            cards,
                            VclodV5Codec.LOD2_P3_MAX_CARDS_PER_NODE,
                            allowLod2P3,
                            MacroStream1ProxyExtractor.P3_EVEN_SURVIVAL_METERS);
        }
        packMacroCardsAndWordsIntoScratch(
                entry.lodLevel() & 0xFF,
                entry.packedVoxelQuads(),
                cards,
                uvLookup,
                palette,
                palette.length,
                entry.visibilityMask(),
                entry.uniformLight(),
                false,
                scratch);
    }

    /** Zero-allocation Render-Thread variant of {@link #packMacroVoxelQuads}. */
    public static void packMacroVoxelQuadsInto(
            int lodLevel,
            int[] packedVoxelQuads,
            int[] rawPalette,
            short visibilityMask,
            byte uniformLight,
            boolean fine1mCells,
            DirectMacroPackScratch scratch) {
        Objects.requireNonNull(scratch, "scratch");
        int palLen = rawPalette != null ? rawPalette.length : 0;
        packMacroCardsAndWordsIntoScratch(
                lodLevel,
                packedVoxelQuads,
                null,
                null,
                rawPalette,
                palLen,
                visibilityMask,
                uniformLight,
                fine1mCells,
                scratch);
    }

    private static void packMacroCardsAndWordsIntoScratch(
            int lodLevel,
            int[] packedVoxelQuads,
            int[] cards,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            int[] rawPalette,
            int paletteLen,
            short visibilityMask,
            byte uniformLight,
            boolean fine1mCells,
            DirectMacroPackScratch scratch) {
        int generalCount = 0;
        int p0Count = 0;
        boolean hasTranslucent = false;
        if (cards != null && cards.length >= MacroCard16.INT_STRIDE) {
            ByteBuffer genDst =
                    MacroCard16.expandToPackedGeneralBuffer(
                            cards,
                            cards.length / MacroCard16.INT_STRIDE,
                            uvLookup,
                            scratch::ensureGeneralCapacity,
                            scratch.cardMeta3);
            if (genDst != null) {
                generalCount = scratch.cardMeta3[0];
                p0Count = scratch.cardMeta3[1];
                hasTranslucent = scratch.cardMeta3[2] != 0;
            }
        }
        int quadCount = packedVoxelQuads != null ? (packedVoxelQuads.length / 2) : 0;
        boolean anyVoxelBiomeTint = false;
        int[] dirEnds = null;
        if (quadCount > 0) {
            int voxelByteLen = quadCount * QuadData.BYTE_SIZE;
            ByteBuffer view = scratch.ensureVoxelCapacity(voxelByteLen);
            view.position(0).limit(voxelByteLen);
            int flags =
                    serializeVoxelQuadsAndBuildDirEnds(
                            packedVoxelQuads, quadCount, view, scratch.counts, scratch.dirEnds);
            anyVoxelBiomeTint = (flags & 1) != 0;
            if ((flags & 2) != 0) {
                dirEnds = scratch.dirEnds;
            }
        }
        int boundedLen =
                Math.min(Math.max(0, paletteLen), rawPalette != null ? rawPalette.length : 0);
        int effectivePalCount =
                (anyVoxelBiomeTint || generalCount > 0)
                        ? effectiveBiomePaletteCount(rawPalette, boundedLen)
                        : 0;
        int paletteByteLen = effectivePalCount * Integer.BYTES;
        if (effectivePalCount > 0) {
            ByteBuffer palView = scratch.ensurePaletteCapacity(paletteByteLen);
            palView.position(0).limit(paletteByteLen);
            for (int i = 0; i < effectivePalCount; i++) {
                palView.putInt(i * Integer.BYTES, rawPalette[i]);
            }
        }
        scratch.voxelQuadCount = quadCount;
        scratch.generalQuadCount = generalCount;
        scratch.p0GeneralQuadCount = p0Count;
        scratch.biomePaletteBytes = paletteByteLen;
        scratch.hasTranslucent = hasTranslucent;
        scratch.visibilityMask = visibilityMask;
        scratch.stream0Hints =
                SectionMetaLayout.Stream0LayoutHints.of(
                        dirEnds, new SectionMetaLayout.LightUniformity(true, uniformLight & 0xFF));
        scratch.lodLevel = Math.clamp(lodLevel, 1, SectionMetaLayout.LOD_MASK);
        scratch.fine1mCells = fine1mCells;
    }

    private static int serializeVoxelQuadsAndBuildDirEnds(
            int[] packedVoxelQuads,
            int quadCount,
            ByteBuffer view,
            int[] counts,
            int[] outDirEnds) {
        Arrays.fill(counts, 0);
        int prevDir = 0;
        boolean sortedByDir = true;
        boolean anyVoxelBiomeTint = false;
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
        int flags = anyVoxelBiomeTint ? 1 : 0;
        if (sortedByDir && quadCount <= 0xFFFF) {
            int accum = 0;
            for (int d = 0; d < 6; d++) {
                accum += counts[d];
                outDirEnds[d] = accum;
            }
            flags |= 2;
        }
        return flags;
    }

    private static PackedSectionPayload packMacroWordsPreExpanded(
            int lodLevel,
            int[] packedVoxelQuads,
            byte[] generalBytes,
            int generalCount,
            int p0GeneralQuadCount,
            boolean hasTranslucent,
            int[] rawPalette,
            int paletteLen,
            short visibilityMask,
            byte uniformLight,
            boolean fine1mCells) {
        int quadCount = packedVoxelQuads != null ? (packedVoxelQuads.length / 2) : 0;
        byte[] voxelBytes = EMPTY_BYTES;
        int[] dirEnds = null;
        boolean anyVoxelBiomeTint = false;
        if (quadCount > 0) {
            voxelBytes = new byte[quadCount * QuadData.BYTE_SIZE];
            ByteBuffer view = ByteBuffer.wrap(voxelBytes).order(ByteOrder.LITTLE_ENDIAN);
            int[] counts = new int[6];
            int[] candidateDirEnds = new int[6];
            int flags =
                    serializeVoxelQuadsAndBuildDirEnds(
                            packedVoxelQuads, quadCount, view, counts, candidateDirEnds);
            anyVoxelBiomeTint = (flags & 1) != 0;
            if ((flags & 2) != 0) {
                dirEnds = candidateDirEnds;
            }
        }

        int boundedLen =
                Math.min(Math.max(0, paletteLen), rawPalette != null ? rawPalette.length : 0);
        int effectivePalCount =
                (anyVoxelBiomeTint || generalCount > 0)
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

        SectionMetaLayout.Stream0LayoutHints hints =
                SectionMetaLayout.Stream0LayoutHints.of(
                        dirEnds, new SectionMetaLayout.LightUniformity(true, uniformLight & 0xFF));
        return new PackedSectionPayload(
                voxelBytes,
                quadCount,
                generalBytes != null ? generalBytes : EMPTY_BYTES,
                generalCount,
                EMPTY_BYTES,
                paletteBytes,
                paletteByteLen,
                hasTranslucent,
                visibilityMask,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                hints,
                Math.clamp(lodLevel, 1, SectionMetaLayout.LOD_MASK),
                false,
                fine1mCells,
                p0GeneralQuadCount);
    }

    /**
     * Returns the trimmed biome palette entry count, skipping allocation ({@code 0}) for untinted
     * sections where every entry is default white {@code 0xFFFFFFFF} (including {@code
     * effectiveCount <= 1} with only slot 0 default white).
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
