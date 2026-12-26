package dev.voxelc.adapter.baker;

import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.DecoArchetypeClassifier;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.lod.BakeDictionaryCodec;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Runtime exporter serializing the live Minecraft {@link Block#BLOCK_STATE_REGISTRY}, {@link
 * BlockStateDescriptorTable}, {@link BlockMaterialRegistry}, and biome colormaps into {@code
 * BakeDictionary.bin} bound to the active modset and resource-pack hash (Track {@code U3} {@code
 * FR-5}).
 */
public final class BakeDictionaryExporter {

    private BakeDictionaryExporter() {}

    /**
     * Exports {@code BakeDictionary.bin} atomically to {@code outputFile} from live game
     * registries.
     */
    public static BakeDictionaryCodec.BakedDictionary exportToFile(
            Path outputFile,
            Level level,
            ResourcePackAssetContext assets,
            long modsetAndPackHash,
            long opticalPolicyHash)
            throws IOException {
        Objects.requireNonNull(outputFile, "outputFile");
        Objects.requireNonNull(assets, "assets");
        BakeDictionaryCodec.BakedDictionary dict =
                buildFromLiveRegistries(
                        level,
                        assets.blockStateDescriptors(),
                        assets.blockMaterials(),
                        modsetAndPackHash,
                        opticalPolicyHash);
        byte[] encoded = BakeDictionaryCodec.encode(dict);
        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        Path tmp = outputFile.resolveSibling(outputFile.getFileName() + ".tmp");
        Files.write(tmp, encoded);
        try {
            Files.move(
                    tmp,
                    outputFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            Files.move(tmp, outputFile, StandardCopyOption.REPLACE_EXISTING);
        }
        return dict;
    }

    /**
     * Builds an in-memory {@link BakeDictionaryCodec.BakedDictionary} from live MC block/biome
     * registries.
     */
    public static BakeDictionaryCodec.BakedDictionary buildFromLiveRegistries(
            Level level,
            BlockStateDescriptorTable descriptors,
            BlockMaterialRegistry materials,
            long modsetAndPackHash,
            long opticalPolicyHash) {
        List<VclodCodec.MaterialKey> matKeys = new ArrayList<>();
        matKeys.add(VclodCodec.MaterialKey.SENTINEL);
        Map<VclodCodec.MaterialKey, Integer> matIndex = new HashMap<>();
        matIndex.put(VclodCodec.MaterialKey.SENTINEL, 0);

        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        List<BakeDictionaryCodec.StateEntry> states = new ArrayList<>(totalStates);
        // Pass 1: emit each block's defaultBlockState() first so propertyless MC 26.3+ palette
        // entries
        // (e.g. {"": "minecraft:grass_block"}) fall back to the canonical default state
        // (snowy=false).
        for (int pass = 0; pass < 2; pass++) {
            boolean wantDefault = (pass == 0);
            for (int sid = 0; sid < totalStates; sid++) {
                BlockState bs = Block.BLOCK_STATE_REGISTRY.byId(sid);
                if (bs == null || bs.isAir()) {
                    continue;
                }
                boolean isDefault = bs == bs.getBlock().defaultBlockState();
                if (isDefault != wantDefault) {
                    continue;
                }
                String canonical = formatBlockStateKey(bs);
                long flags = descriptors != null ? descriptors.flags(sid) : 0L;
                int emit = descriptors != null ? descriptors.lightEmission(sid) : 0;
                int profile = descriptors != null ? descriptors.lodProfileId(sid) : 0;
                int opU8 =
                        descriptors != null
                                ? Math.clamp(
                                        Math.round(descriptors.opaqueRatio(sid) * 255.0f), 0, 255)
                                : 255;
                int[] faceMat6 = new int[6];
                for (int d = 0; d < 6; d++) {
                    int runtimeMat = descriptors != null ? descriptors.faceMat(sid, d) : 0;
                    faceMat6[d] = internMaterial(materials, runtimeMat, matKeys, matIndex);
                }
                int faceTintMask6 = descriptors != null ? descriptors.faceTintMask6(sid) : 0;
                int topMat = faceMat6[QuadDirection.UP.dir()];
                int sideMat = faceMat6[QuadDirection.EAST.dir()];
                int ovlMat =
                        internMaterial(
                                materials,
                                descriptors != null ? descriptors.overlayMaterialId(sid) : 0,
                                matKeys,
                                matIndex);
                int proxyArgb = descriptors != null ? descriptors.proxyArgb(sid) : 0xFFFFFFFF;
                int floraH4 =
                        descriptors != null
                                ? Math.clamp(
                                        Math.round(descriptors.floraAvgHeightBlocks(sid) * 15.0f),
                                        0,
                                        15)
                                : 0;
                int floraR4 =
                        descriptors != null
                                ? Math.clamp(
                                        Math.round(descriptors.floraRoughness(sid) * 15.0f), 0, 15)
                                : 0;
                int floraHr = (floraR4 << 4) | floraH4;
                long modelMask4x4x4 =
                        descriptors != null
                                ? descriptors.modelMask4x4x4(sid)
                                : (BlockStateFlagBit.AIR.isSet(flags) ? 0L : -1L);
                long cardSpec = buildMacroCardSpec(flags, topMat, sideMat, floraH4, bs);

                states.add(
                        new BakeDictionaryCodec.StateEntry(
                                canonical,
                                flags,
                                emit,
                                profile,
                                opU8,
                                faceMat6,
                                faceTintMask6,
                                ovlMat,
                                proxyArgb,
                                floraHr,
                                modelMask4x4x4,
                                cardSpec));
            }
        }

        List<BakeDictionaryCodec.BiomeColorEntry> biomes = extractBiomeColormaps(level);
        return new BakeDictionaryCodec.BakedDictionary(
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                modsetAndPackHash,
                opticalPolicyHash,
                matKeys,
                states,
                biomes);
    }

    private static long buildMacroCardSpec(
            long flags, int topMat, int sideMat, int floraH4, BlockState bs) {
        DecoArchetype archetype = DecoArchetype.fromFlags(flags);
        if (archetype == DecoArchetype.SURFACE_COVER || archetype == DecoArchetype.MICRO_ABSORB) {
            return 0L;
        }
        if (archetype == DecoArchetype.LINEAR_INFRASTRUCTURE) {
            int connMask = extractHorizontalConnMask(bs);
            return BakeDictionaryCodec.packMacroCardSpec(
                    true,
                    MacroCard16.PRIO_P1_FENCE_GRATE,
                    topMat > 0 ? topMat : sideMat,
                    16,
                    connMask,
                    false,
                    true,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                    MacroCard16.BIAS_CROP_LIFT,
                    0,
                    0,
                    0,
                    false,
                    false,
                    0);
        }
        if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                || BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
            boolean portal = BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags);
            return BakeDictionaryCodec.packMacroCardSpec(
                    true,
                    MacroCard16.PRIO_P0_GLASS_PORTAL,
                    topMat > 0 ? topMat : sideMat,
                    64,
                    0x3F,
                    portal,
                    portal,
                    GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                    MacroCard16.BIAS_HULL_OUTSET,
                    0,
                    0,
                    0,
                    portal,
                    false,
                    0);
        }
        if (archetype == DecoArchetype.CONNECTED_PROP
                || BlockStateFlagBit.WOODEN_FENCE.isSet(flags)
                || BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(flags)
                || (BlockStateFlagBit.PERFORATED_SOLID.isSet(flags)
                        && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags))) {
            int connMask = extractHorizontalConnMask(bs);
            return BakeDictionaryCodec.packMacroCardSpec(
                    true,
                    MacroCard16.PRIO_P1_FENCE_GRATE,
                    sideMat > 0 ? sideMat : topMat,
                    64,
                    connMask,
                    true,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                    MacroCard16.BIAS_NONE,
                    0,
                    0,
                    0,
                    false,
                    false,
                    0);
        }
        if (BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags)) {
            int hQ8 = Math.clamp(Math.round((floraH4 / 15.0f) * 64.0f), 16, 255);
            return BakeDictionaryCodec.packMacroCardSpec(
                    true,
                    MacroCard16.PRIO_P2_BAMBOO_VINE,
                    sideMat > 0 ? sideMat : topMat,
                    hQ8,
                    0,
                    true,
                    true,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                    MacroCard16.BIAS_HULL_OUTSET,
                    0,
                    0,
                    0,
                    false,
                    false,
                    BlockStateFlagBit.BIOME_TINTED.isSet(flags) ? 2 : 0);
        }
        if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)) {
            int hQ8 = Math.clamp(Math.round((floraH4 / 15.0f) * 64.0f), 16, 128);
            return BakeDictionaryCodec.packMacroCardSpec(
                    true,
                    MacroCard16.PRIO_P3_CROP_FLORA,
                    topMat > 0 ? topMat : sideMat,
                    hQ8,
                    0,
                    true,
                    true,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                    MacroCard16.BIAS_CROP_LIFT,
                    0,
                    1,
                    1,
                    false,
                    false,
                    BlockStateFlagBit.BIOME_TINTED.isSet(flags) ? 1 : 0);
        }
        return 0L;
    }

    static int extractHorizontalConnMask(BlockState bs) {
        return DecoArchetypeClassifier.extractHorizontalConnMask(bs);
    }

    private static int internMaterial(
            BlockMaterialRegistry materials,
            int runtimeMatId,
            List<VclodCodec.MaterialKey> matKeys,
            Map<VclodCodec.MaterialKey, Integer> matIndex) {
        if (materials == null || runtimeMatId <= 0) {
            return 0;
        }
        VclodCodec.MaterialKey key = materials.stableKeyForMaterialId(runtimeMatId);
        if (key == null || key.spriteKey().isEmpty()) {
            return 0;
        }
        Integer existing = matIndex.get(key);
        if (existing != null) {
            return existing;
        }
        int id = matKeys.size();
        matKeys.add(key);
        matIndex.put(key, id);
        return id;
    }

    private static String formatBlockStateKey(BlockState state) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String name = id != null ? id.toString() : "minecraft:stone";
        var propCollection = state.getProperties();
        if (propCollection.isEmpty()) {
            return name;
        }
        Map<String, String> props = new HashMap<>(propCollection.size() * 2);
        for (Property<?> p : propCollection) {
            props.put(p.getName(), String.valueOf(state.getValue(p)));
        }
        return BakeDictionaryCodec.formatCanonicalStateKey(name, props);
    }

    private static List<BakeDictionaryCodec.BiomeColorEntry> extractBiomeColormaps(Level level) {
        List<BakeDictionaryCodec.BiomeColorEntry> out = new ArrayList<>();
        if (level != null && level.registryAccess() != null) {
            Registry<Biome> biomeReg = level.registryAccess().lookup(Registries.BIOME).orElse(null);
            if (biomeReg != null) {
                for (Identifier id : biomeReg.keySet()) {
                    Biome biome = biomeReg.getValue(id);
                    if (biome == null) {
                        continue;
                    }
                    String key = id.toString();
                    int grass = 0xFF000000 | (biome.getGrassColor(0.0, 0.0) & 0xFFFFFF);
                    int foliage = 0xFF000000 | (biome.getFoliageColor() & 0xFFFFFF);
                    int water = 0xFF000000 | (biome.getWaterColor() & 0xFFFFFF);
                    int flags = 0;
                    if (key.contains("swamp")) {
                        flags |= BakeDictionaryCodec.BIOME_FLAG_SWAMP;
                    }
                    if (key.contains("dark_forest")) {
                        flags |= BakeDictionaryCodec.BIOME_FLAG_DARK_FOREST;
                    }
                    out.add(
                            new BakeDictionaryCodec.BiomeColorEntry(
                                    key, grass, foliage, water, flags));
                }
            }
        }
        if (out.isEmpty()) {
            out.add(
                    new BakeDictionaryCodec.BiomeColorEntry(
                            "minecraft:plains",
                            BakeDictionaryCodec.DEFAULT_GRASS_ARGB,
                            BakeDictionaryCodec.DEFAULT_FOLIAGE_ARGB,
                            BakeDictionaryCodec.DEFAULT_WATER_ARGB,
                            0));
            out.add(
                    new BakeDictionaryCodec.BiomeColorEntry(
                            "minecraft:swamp",
                            0xFF6A7039,
                            0xFF6A7039,
                            0xFF617B64,
                            BakeDictionaryCodec.BIOME_FLAG_SWAMP));
            out.add(
                    new BakeDictionaryCodec.BiomeColorEntry(
                            "minecraft:dark_forest",
                            0xFF79C05A,
                            0xFF59AE30,
                            0xFF3F76E4,
                            BakeDictionaryCodec.BIOME_FLAG_DARK_FOREST));
        }
        return out;
    }
}
