package dev.voxelc.adapter.lod;

import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.meshing.SectionSnapshot;
import java.util.List;

/**
 * Adapter facade over {@link SectionPayloadPacker} preserving existing LOD/streaming call-sites
 * while delegating pure-Java Stream 0/1 packing to {@code voxelc-core}.
 */
public final class BackgroundSectionPacker {

    private BackgroundSectionPacker() {}

    /** Returns a shared zero-allocation empty payload for {@code centerOnlyAir} sections. */
    public static PackedSectionPayload emptyAirPayload(int lodLevel) {
        return SectionPayloadPacker.emptyAirPayload(lodLevel);
    }

    /** Packs directly from {@link SectionSnapshot} and Stream 1 quad list. */
    public static PackedSectionPayload packDirect(
            SectionSnapshot snap,
            List<GeneralQuadLayout.GeneralQuad> generalQuads,
            boolean copyLightGrid) {
        return SectionPayloadPacker.packDirect(snap, generalQuads, copyLightGrid);
    }

    /** Packs a light-only {@code DIRTY_LIGHT} payload routed to {@code updateSectionLighting}. */
    public static PackedSectionPayload packLightOnly(byte[] lightGrid, int lodLevel) {
        return SectionPayloadPacker.packLightOnly(lightGrid, lodLevel);
    }

    /** Packs a downsampled {@code LOD >= 1} macro-section with uniform light hints. */
    public static PackedSectionPayload packMacroSection(
            MacroVoxelDownsampler.DownsampledSection section,
            short visibilityMask,
            byte uniformLight) {
        return SectionPayloadPacker.packMacroSection(section, visibilityMask, uniformLight);
    }

    /**
     * Packs a warm {@code .vclod} region-cache entry into a ready-to-upload {@code LOD >= 1}
     * payload.
     */
    public static PackedSectionPayload packVclodEntry(VclodCodec.RegionEntry entry) {
        return SectionPayloadPacker.packVclodEntry(entry);
    }

    /** Packs a warm {@code .vclod} entry expanding {@code MacroCard16} proxies using live UVs. */
    public static PackedSectionPayload packVclodEntry(
            VclodCodec.RegionEntry entry, MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        return SectionPayloadPacker.packVclodEntry(entry, uvLookup);
    }

    /** Packs a warm {@code .vclod} entry with explicit bounded {@code fine1m} admission gate. */
    public static PackedSectionPayload packVclodEntry(
            VclodCodec.RegionEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowFine1m) {
        return SectionPayloadPacker.packVclodEntry(entry, uvLookup, allowFine1m);
    }

    /**
     * Returns {@code true} when {@code LOD 2 P3} flora continuity stays under {@code 64%} GPU &amp;
     * {@code 2.2 MiB} caps.
     */
    public static boolean shouldAllowLod2P3(int generalPoolUtilPct, long currentLod2P3Bytes) {
        return SectionPayloadPacker.shouldAllowLod2P3(generalPoolUtilPct, currentLod2P3Bytes);
    }

    /** Packs a canonical {@code nodeShift = 2..4} super-node entry directly for GPU upload. */
    public static PackedSectionPayload packSuperNodeEntry(
            VclodV5Codec.PageNodeEntry entry, MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        return SectionPayloadPacker.packSuperNodeEntry(entry, uvLookup);
    }

    /**
     * Packs a canonical super-node entry with {@code STATIC_GENERAL_QUAD < 64%} {@code LOD 2 P3}
     * gating.
     */
    public static PackedSectionPayload packSuperNodeEntry(
            VclodV5Codec.PageNodeEntry entry,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            boolean allowLod2P3) {
        return SectionPayloadPacker.packSuperNodeEntry(entry, uvLookup, allowLod2P3);
    }

    /** Returns the trimmed biome palette entry count, skipping untinted default white palettes. */
    public static int effectiveBiomePaletteCount(int[] palette) {
        return SectionPayloadPacker.effectiveBiomePaletteCount(palette);
    }
}
