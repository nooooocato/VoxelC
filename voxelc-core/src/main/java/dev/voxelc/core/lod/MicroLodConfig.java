package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure data-driven Micro-LOD configuration holding named profiles (slots {@code 0..15}),
 * global block/tag blacklists, and explicit block/tag profile overrides.
 *
 * <p>Precedence in {@link #resolveProfileId}:
 * <ol>
 *   <li>Global {@code disabledBlocks} blacklist (exact ID or {@code #tag}) -> {@code protected (0)}.</li>
 *   <li>Explicit {@code blockOverrides} (exact ID first, then {@code #tag}).</li>
 *   <li>Pure physical auto-classified profile ID.</li>
 *   <li>Per-profile {@code excludeBlocks} -> falls back to {@code protected (0)}.</li>
 * </ol>
 *
 * @param profiles       canonical profile map keyed by profile name
 * @param disabledBlocks global blacklist of block IDs ({@code "ns:id"}) and tags ({@code "#ns:tag"})
 * @param blockOverrides explicit mapping from block ID or {@code #tag} to target profile name
 */
public record MicroLodConfig(
        Map<String, MicroLodProfile> profiles,
        Set<String> disabledBlocks,
        Map<String, String> blockOverrides
) {
    /** Canonical built-in profile names indexed by 4-bit GPU profile ID ({@code 0..11}). */
    public static final String[] BUILTIN_PROFILE_NAMES = {
            "protected",
            "leaves_shell_0",
            "leaves_shell_1",
            "leaves_shell_2",
            "leaves_shell_3",
            "cross_plant",
            "chain_1d",
            "single_face",
            "crop_grid",
            "clear_glass_inner",
            "stained_glass_outer",
            "stained_glass_inner",
            "cross_chain_1d",
            "fluid_water",
            "emissive_multiplane"
    };

    /** Sparse JSON overlay representing one resource-pack or user-config layer. */
    public record Overlay(
            Map<String, MicroLodProfile.Patch> profilePatches,
            Set<String> disabledBlocks,
            Map<String, String> blockOverrides
    ) {
        public static final Overlay EMPTY = new Overlay(Map.of(), Set.of(), Map.of());

        public Overlay {
            profilePatches = profilePatches == null ? Map.of() : Map.copyOf(profilePatches);
            disabledBlocks = disabledBlocks == null ? Set.of() : Set.copyOf(disabledBlocks);
            blockOverrides = blockOverrides == null ? Map.of() : Map.copyOf(blockOverrides);
        }
    }

    public MicroLodConfig {
        profiles = profiles == null ? Map.of() : Map.copyOf(profiles);
        disabledBlocks = disabledBlocks == null ? Set.of() : Set.copyOf(disabledBlocks);
        blockOverrides = blockOverrides == null ? Map.of() : Map.copyOf(blockOverrides);
    }

    /** Returns the built-in default Micro-LOD configuration matching {@link LodProfileLayout#defaultTable()}. */
    public static MicroLodConfig defaults() {
        LodProfileLayout.LodProfileGpu[] table = LodProfileLayout.defaultTable();
        Map<String, MicroLodProfile> map = new LinkedHashMap<>();
        for (int i = 0; i < BUILTIN_PROFILE_NAMES.length; i++) {
            String name = BUILTIN_PROFILE_NAMES[i];
            map.put(name, MicroLodProfile.fromGpu(i, name, table[i]));
        }
        return new MicroLodConfig(map, Set.of(), Map.of());
    }

    /** Applies a sparse {@link Overlay} on top of this configuration (higher-priority layer wins). */
    public MicroLodConfig merge(Overlay overlay) {
        if (overlay == null || overlay.equals(Overlay.EMPTY)) {
            return this;
        }
        Map<String, MicroLodProfile> mergedProfiles = new LinkedHashMap<>(profiles);
        int nextCustomSlot = nextFreeSlot(mergedProfiles);
        for (Map.Entry<String, MicroLodProfile.Patch> entry : overlay.profilePatches().entrySet()) {
            String name = entry.getKey();
            MicroLodProfile.Patch patch = entry.getValue();
            MicroLodProfile existing = mergedProfiles.get(name);
            if (existing != null) {
                mergedProfiles.put(name, existing.applyPatch(patch));
            } else if (patch.id() != null || nextCustomSlot < LodProfileLayout.MAX_PROFILES) {
                int slot = patch.id() != null ? patch.id() : nextCustomSlot++;
                MicroLodProfile base = new MicroLodProfile(
                        slot, name, true, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, Set.of());
                mergedProfiles.put(name, base.applyPatch(patch));
            }
        }

        LinkedHashSet<String> mergedDisabled = new LinkedHashSet<>(disabledBlocks);
        mergedDisabled.addAll(overlay.disabledBlocks());

        Map<String, String> mergedOverrides = new LinkedHashMap<>(blockOverrides);
        mergedOverrides.putAll(overlay.blockOverrides());

        return new MicroLodConfig(mergedProfiles, mergedDisabled, mergedOverrides);
    }

    /**
     * Resolves the effective 4-bit GPU profile ID ({@code 0..15}) for a block using precedence:
     * global blacklist -> explicit override -> auto physical profile -> per-profile exclude.
     */
    public int resolveProfileId(String blockId, Set<String> blockTags, int autoClassifiedProfileId) {
        Set<String> tags = blockTags != null ? blockTags : Set.of();
        if (matchesBlockOrTag(disabledBlocks, blockId, tags)) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }

        int resolvedId = Math.clamp(autoClassifiedProfileId, 0, GeneralQuadLayout.LOD_PROFILE_MAX);
        String overrideProfileName = resolveOverrideProfileName(blockId, tags);
        if (overrideProfileName != null) {
            MicroLodProfile target = profiles.get(overrideProfileName);
            resolvedId = target != null ? target.id() : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }

        if (resolvedId == GeneralQuadLayout.CUTOUT_LOD_PROTECTED) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }
        MicroLodProfile resolvedProfile = findById(resolvedId);
        if (resolvedProfile != null && matchesBlockOrTag(resolvedProfile.excludeBlocks(), blockId, tags)) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }
        return resolvedId;
    }

    /** Compiles all configured profiles into the 16-entry GPU {@link LodProfileLayout.LodProfileGpu} table. */
    public LodProfileLayout.LodProfileGpu[] compileGpuTable() {
        LodProfileLayout.LodProfileGpu[] table = new LodProfileLayout.LodProfileGpu[LodProfileLayout.MAX_PROFILES];
        for (int i = 0; i < LodProfileLayout.MAX_PROFILES; i++) {
            table[i] = LodProfileLayout.LodProfileGpu.PROTECTED;
        }
        for (MicroLodProfile p : profiles.values()) {
            table[p.id()] = p.toGpu();
        }
        return table;
    }

    /**
     * Returns {@code true} only when CPU-side block classification rules changed (blacklists or
     * overrides), requiring a section remesh. Pure distance/flag edits return {@code false}.
     */
    public boolean requiresRemeshComparedTo(MicroLodConfig other) {
        if (other == null) {
            return true;
        }
        if (!Objects.equals(disabledBlocks, other.disabledBlocks)
                || !Objects.equals(blockOverrides, other.blockOverrides)) {
            return true;
        }
        if (!profiles.keySet().equals(other.profiles.keySet())) {
            return true;
        }
        for (Map.Entry<String, MicroLodProfile> entry : profiles.entrySet()) {
            MicroLodProfile a = entry.getValue();
            MicroLodProfile b = other.profiles.get(entry.getKey());
            if (b == null || a.id() != b.id() || !Objects.equals(a.excludeBlocks(), b.excludeBlocks())) {
                return true;
            }
        }
        return false;
    }

    private String resolveOverrideProfileName(String blockId, Set<String> tags) {
        if (blockId != null) {
            String exact = blockOverrides.get(blockId);
            if (exact != null) {
                return exact;
            }
        }
        for (String tag : tags) {
            String tagMatch = blockOverrides.get(normalizeTag(tag));
            if (tagMatch != null) {
                return tagMatch;
            }
        }
        return null;
    }

    private MicroLodProfile findById(int id) {
        for (MicroLodProfile p : profiles.values()) {
            if (p.id() == id) {
                return p;
            }
        }
        return null;
    }

    private static boolean matchesBlockOrTag(Set<String> set, String blockId, Set<String> tags) {
        if (set.isEmpty()) {
            return false;
        }
        if (blockId != null && set.contains(blockId)) {
            return true;
        }
        for (String tag : tags) {
            if (set.contains(normalizeTag(tag))) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeTag(String tag) {
        return tag.startsWith("#") ? tag : "#" + tag;
    }

    private static int nextFreeSlot(Map<String, MicroLodProfile> map) {
        boolean[] used = new boolean[LodProfileLayout.MAX_PROFILES];
        for (MicroLodProfile p : map.values()) {
            used[p.id()] = true;
        }
        for (int i = BUILTIN_PROFILE_NAMES.length; i < LodProfileLayout.MAX_PROFILES; i++) {
            if (!used[i]) {
                return i;
            }
        }
        return LodProfileLayout.MAX_PROFILES;
    }
}
