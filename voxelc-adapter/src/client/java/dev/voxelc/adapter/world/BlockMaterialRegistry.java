package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.material.MaterialTable;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.WeightedVariants;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.Weighted;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3fc;

/**
 * Thread-safe registry mapping {@code (BlockState, QuadDirection)} pairs to GPU {@link MaterialTable}
 * IDs with real Minecraft 26.3 block-atlas sprite UVs and biome tint flags.
 */
public final class BlockMaterialRegistry {

    private static final BlockMaterialRegistry SHARED = new BlockMaterialRegistry();
    private static final Field WEIGHTED_LIST_FIELD = findWeightedListField();

    private static Field findWeightedListField() {
        try {
            for (Field f : WeightedVariants.class.getDeclaredFields()) {
                if (WeightedList.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private record Key(BlockState state, int dir) {
    }

    private final MaterialTable table = new MaterialTable();
    private final ConcurrentHashMap<Key, Integer> idByKey = new ConcurrentHashMap<>();
    private final AtomicInteger version = new AtomicInteger(0);

    public BlockMaterialRegistry() {
        int defaultFlags = MaterialEntryLayout.packFlags(false, false, GeneralQuadLayout.ALPHA_CUTOFF_NONE, 0);
        table.registerMaterial(
                MaterialEntryLayout.TINT_NONE,
                defaultFlags,
                0, 0, 0, 0,
                List.of(new MaterialTable.WeightedVariantInput(0.0f, 0.0f, 1.0f, 1.0f, 0, 0, 1)));
        version.incrementAndGet();
    }

    /** @return process-wide shared block material registry. */
    public static BlockMaterialRegistry shared() {
        return SHARED;
    }

    /**
     * Resolves or registers a GPU material ID for {@code (state, dir)}, extracting real block-atlas
     * UVs from Minecraft's active {@link BlockStateModelSet} when available.
     */
    public int resolveMaterialId(BlockState state, QuadDirection dir) {
        if (state == null || state.isAir() || dir == null) {
            return 0;
        }
        Key key = new Key(state, dir.dir());
        Integer existing = idByKey.get(key);
        if (existing != null) {
            return existing;
        }
        ResolvedFaceMaterial resolved = resolveFaceMaterial(state, dir);
        return registerOrGet(key, resolved);
    }

    /** Returns whether {@code (state, dir)} requires per-biome tinting. */
    public boolean isTintedFace(BlockState state, QuadDirection dir) {
        if (state == null || dir == null) {
            return false;
        }
        if (state.is(Blocks.GRASS_BLOCK)) {
            return dir != QuadDirection.DOWN;
        }
        return state.is(Blocks.SHORT_GRASS)
                || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN)
                || state.is(Blocks.LARGE_FERN)
                || state.is(BlockTags.LEAVES)
                || state.is(Blocks.VINE)
                || state.is(Blocks.LILY_PAD);
    }

    /** Returns whether {@code state} uses foliage colormap rather than grass colormap. */
    public boolean isFoliageTinted(BlockState state) {
        return state != null && (state.is(BlockTags.LEAVES) || state.is(Blocks.VINE));
    }

    /**
     * Registers a material entry with explicit UVs (used for headless testing and custom blocks).
     */
    public synchronized int registerDirect(int tintType, float u0, float v0, float u1, float v1) {
        return registerDirect(
                tintType,
                false,
                0,
                List.of(new MaterialTable.WeightedVariantInput(u0, v0, u1, v1, 0, 0, 1)));
    }

    /**
     * Registers a material entry with explicit variants and optional overlay material ID.
     */
    public synchronized int registerDirect(
            int tintType,
            int overlayMatId,
            List<MaterialTable.WeightedVariantInput> variants
    ) {
        return registerDirect(tintType, false, overlayMatId, variants);
    }

    /**
     * Registers a material entry with explicit emissive flag, variants, and optional overlay material ID.
     */
    public synchronized int registerDirect(
            int tintType,
            boolean emissive,
            int overlayMatId,
            List<MaterialTable.WeightedVariantInput> variants
    ) {
        int flags = MaterialEntryLayout.packFlags(
                emissive, false, GeneralQuadLayout.ALPHA_CUTOFF_NONE, 0);
        int id = table.registerMaterial(tintType, flags, overlayMatId, 0, 0, 0, variants);
        version.incrementAndGet();
        return id;
    }

    private synchronized int registerOrGet(Key key, ResolvedFaceMaterial resolved) {
        Integer existing = idByKey.get(key);
        if (existing != null) {
            return existing;
        }
        if (table.entryCount() >= MaterialEntryLayout.MAX_ENTRIES - 2) {
            return 0;
        }
        int overlayMatId = 0;
        if (resolved.overlayUv() != null) {
            float[] ov = resolved.overlayUv();
            overlayMatId = registerDirect(MaterialEntryLayout.TINT_GRASS, ov[0], ov[1], ov[2], ov[3]);
        }
        int id = registerDirect(resolved.tintType(), resolved.emissive(), overlayMatId, resolved.variants());
        idByKey.put(key, id);
        return id;
    }

    /** @return monotonic version incremented whenever a new material is registered. */
    public int version() {
        return version.get();
    }

    /**
     * Uploads the current {@link MaterialTable} entries and variants to {@code backend}.
     */
    public synchronized void uploadTo(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        int entryBytes = table.entryCount() * MaterialEntryLayout.BYTE_SIZE;
        ByteBuffer entriesBuf = ByteBuffer.allocate(entryBytes).order(ByteOrder.LITTLE_ENDIAN);
        table.writeEntriesTo(entriesBuf, 0);
        entriesBuf.position(0).limit(entryBytes);
        backend.writePool(ArenaPoolId.MATERIAL_TABLE, 0L, entriesBuf);

        int variantBytes = table.variantCount() * MaterialVariantLayout.BYTE_SIZE;
        ByteBuffer variantsBuf = ByteBuffer.allocate(variantBytes).order(ByteOrder.LITTLE_ENDIAN);
        table.writeVariantsTo(variantsBuf, 0);
        variantsBuf.position(0).limit(variantBytes);
        backend.writePool(ArenaPoolId.MATERIAL_VARIANTS, 0L, variantsBuf);
    }

    private record VariantKey(float u0, float v0, float u1, float v1, int uvTransform) {
    }

    private record ResolvedFaceMaterial(
            int tintType,
            boolean emissive,
            List<MaterialTable.WeightedVariantInput> variants,
            float[] overlayUv
    ) {
    }

    private static int resolveTintType(BlockState state, QuadDirection dir) {
        if (state.is(Blocks.GRASS_BLOCK)) {
            if (dir == QuadDirection.UP) {
                return MaterialEntryLayout.TINT_GRASS;
            }
            if (dir != QuadDirection.DOWN) {
                return MaterialEntryLayout.TINT_GRASS_SIDE;
            }
            return MaterialEntryLayout.TINT_NONE;
        }
        if (state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN) || state.is(Blocks.LILY_PAD)) {
            return MaterialEntryLayout.TINT_GRASS;
        }
        if (state.is(BlockTags.LEAVES) || state.is(Blocks.VINE)) {
            return MaterialEntryLayout.TINT_FOLIAGE;
        }
        return MaterialEntryLayout.TINT_NONE;
    }

    private static ResolvedFaceMaterial resolveFaceMaterial(BlockState state, QuadDirection dir) {
        int tintType = resolveTintType(state, dir);
        boolean emissive = state.getLightEmission() > 0;
        List<MaterialTable.WeightedVariantInput> fallback = List.of(
                new MaterialTable.WeightedVariantInput(0.0f, 0.0f, 1.0f, 1.0f, 0, 0, 1));
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getModelManager() == null) {
                return new ResolvedFaceMaterial(tintType, emissive, fallback, null);
            }
            BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
            if (modelSet == null) {
                return new ResolvedFaceMaterial(tintType, emissive, fallback, null);
            }
            BlockStateModel model = modelSet.get(state);
            if (model == null) {
                return new ResolvedFaceMaterial(tintType, emissive, fallback, null);
            }
            Direction mcDir = toMcDirection(dir);
            List<BlockStateModelPart> parts = new ArrayList<>(2);
            float[] overlayUv = null;

            List<MaterialTable.WeightedVariantInput> direct = tryExtractWeightedVariants(
                    model, dir, mcDir, tintType, parts);
            if (!direct.isEmpty()) {
                if (tintType == MaterialEntryLayout.TINT_GRASS_SIDE) {
                    overlayUv = findOverlayUv(model, mcDir, parts);
                }
                return new ResolvedFaceMaterial(tintType, emissive, direct, overlayUv);
            }

            Map<VariantKey, Integer> variantCounts = new LinkedHashMap<>();
            for (int probe = 0; probe < 16; probe++) {
                parts.clear();
                model.collectParts(RandomSource.create(0x9E3779B97F4A7C15L * (probe + 1L)), parts);
                BakedQuad primary = null;
                BakedQuad overlay = null;
                for (BlockStateModelPart part : parts) {
                    List<BakedQuad> quads = part.getQuads(mcDir);
                    if (quads.isEmpty()) {
                        quads = part.getQuads(null);
                    }
                    for (BakedQuad q : quads) {
                        if (primary == null) {
                            primary = q;
                        } else if (tintType == MaterialEntryLayout.TINT_GRASS_SIDE
                                && overlay == null
                                && q.materialInfo().isTinted()) {
                            overlay = q;
                        }
                    }
                }
                if (overlayUv == null && overlay != null && overlay.materialInfo().sprite() != null) {
                    TextureAtlasSprite ovSprite = overlay.materialInfo().sprite();
                    overlayUv = new float[]{ovSprite.getU0(), ovSprite.getV0(), ovSprite.getU1(), ovSprite.getV1()};
                }
                VariantKey vk = buildVariantKey(model, primary, dir);
                variantCounts.merge(vk, 1, Integer::sum);
            }

            List<MaterialTable.WeightedVariantInput> variants = new ArrayList<>(variantCounts.size());
            for (Map.Entry<VariantKey, Integer> e : variantCounts.entrySet()) {
                VariantKey vk = e.getKey();
                variants.add(new MaterialTable.WeightedVariantInput(
                        vk.u0(), vk.v0(), vk.u1(), vk.v1(), vk.uvTransform(), 0, e.getValue()));
            }
            if (variants.isEmpty()) {
                return new ResolvedFaceMaterial(tintType, emissive, fallback, overlayUv);
            }
            return new ResolvedFaceMaterial(tintType, emissive, List.copyOf(variants), overlayUv);
        } catch (Throwable ignored) {
            return new ResolvedFaceMaterial(tintType, emissive, fallback, null);
        }
    }

    private static List<MaterialTable.WeightedVariantInput> tryExtractWeightedVariants(
            BlockStateModel model,
            QuadDirection dir,
            Direction mcDir,
            int tintType,
            List<BlockStateModelPart> parts
    ) {
        if (!(model instanceof WeightedVariants weighted) || WEIGHTED_LIST_FIELD == null) {
            return List.of();
        }
        try {
            Object rawList = WEIGHTED_LIST_FIELD.get(weighted);
            if (!(rawList instanceof WeightedList<?> weightedList)) {
                return List.of();
            }
            List<? extends Weighted<?>> entries = weightedList.unwrap();
            if (entries == null || entries.isEmpty()) {
                return List.of();
            }
            List<MaterialTable.WeightedVariantInput> result = new ArrayList<>(entries.size());
            for (Weighted<?> entry : entries) {
                if (!(entry.value() instanceof BlockStateModel sub)) {
                    continue;
                }
                parts.clear();
                sub.collectParts(RandomSource.create(42L), parts);
                BakedQuad primary = findFirstQuad(parts, mcDir);
                VariantKey vk = buildVariantKey(sub, primary, dir);
                result.add(new MaterialTable.WeightedVariantInput(
                        vk.u0(), vk.v0(), vk.u1(), vk.v1(), vk.uvTransform(), 0, Math.max(1, entry.weight())));
            }
            return List.copyOf(result);
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    private static BakedQuad findFirstQuad(List<BlockStateModelPart> parts, Direction mcDir) {
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(mcDir);
            if (quads.isEmpty()) {
                quads = part.getQuads(null);
            }
            if (!quads.isEmpty()) {
                return quads.getFirst();
            }
        }
        return null;
    }

    private static float[] findOverlayUv(BlockStateModel model, Direction mcDir, List<BlockStateModelPart> parts) {
        parts.clear();
        model.collectParts(RandomSource.create(42L), parts);
        boolean seenPrimary = false;
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(mcDir);
            if (quads.isEmpty()) {
                quads = part.getQuads(null);
            }
            for (BakedQuad q : quads) {
                if (!seenPrimary) {
                    seenPrimary = true;
                } else if (q.materialInfo().isTinted() && q.materialInfo().sprite() != null) {
                    TextureAtlasSprite s = q.materialInfo().sprite();
                    return new float[]{s.getU0(), s.getV0(), s.getU1(), s.getV1()};
                }
            }
        }
        return null;
    }

    private static VariantKey buildVariantKey(BlockStateModel model, BakedQuad quad, QuadDirection dir) {
        TextureAtlasSprite sprite = quad != null ? quad.materialInfo().sprite() : null;
        if (sprite == null && model.particleMaterial() != null) {
            sprite = model.particleMaterial().sprite();
        }
        int uvTransform = detectUvTransform(quad, dir);
        if (sprite == null) {
            return new VariantKey(0.0f, 0.0f, 1.0f, 1.0f, uvTransform);
        }
        return new VariantKey(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(), uvTransform);
    }

    private static int detectUvTransform(BakedQuad quad, QuadDirection dir) {
        if (quad == null) {
            return 0;
        }
        Vector3fc p0 = quad.position0();
        float u0 = UVPair.unpackU(quad.packedUV0());
        float v0 = UVPair.unpackV(quad.packedUV0());
        float duDs = 0.0f;
        float dvDs = 0.0f;
        float duDt = 0.0f;
        float dvDt = 0.0f;
        int stSignX = (dir == QuadDirection.EAST || dir == QuadDirection.NORTH) ? -1 : 1;
        int stSignY = (dir == QuadDirection.UP) ? 1 : -1;
        int ux = dir.tangentUX() * stSignX;
        int uy = dir.tangentUY() * stSignX;
        int uz = dir.tangentUZ() * stSignX;
        int vx = dir.tangentVX() * stSignY;
        int vy = dir.tangentVY() * stSignY;
        int vz = dir.tangentVZ() * stSignY;
        for (int i = 1; i < 4; i++) {
            Vector3fc pi = quad.position(i);
            float dx = pi.x() - p0.x();
            float dy = pi.y() - p0.y();
            float dz = pi.z() - p0.z();
            float ds = dx * ux + dy * uy + dz * uz;
            float dt = dx * vx + dy * vy + dz * vz;
            long packed = quad.packedUV(i);
            float du = UVPair.unpackU(packed) - u0;
            float dv = UVPair.unpackV(packed) - v0;
            if (Math.abs(ds) > 0.5f && Math.abs(dt) < 0.25f) {
                duDs = du / ds;
                dvDs = dv / ds;
            } else if (Math.abs(dt) > 0.5f && Math.abs(ds) < 0.25f) {
                duDt = du / dt;
                dvDt = dv / dt;
            }
        }
        return classifyD4Jacobian(duDs, dvDs, duDt, dvDt);
    }

    /** Classifies a 2x2 atlas UV Jacobian into canonical packed D4 {@code uvTransform}. */
    static int classifyD4Jacobian(float duDs, float dvDs, float duDt, float dvDt) {
        boolean uAlongS = Math.abs(duDs) >= Math.abs(dvDs);
        if (uAlongS) {
            boolean flipU = duDs < 0.0f;
            boolean flipV = dvDt < 0.0f;
            return MaterialVariantLayout.packUvTransform(0, flipU, flipV);
        }
        boolean flipU = dvDs < 0.0f;
        boolean flipV = duDt > 0.0f;
        return MaterialVariantLayout.packUvTransform(1, flipU, flipV);
    }

    private static Direction toMcDirection(QuadDirection dir) {
        return switch (dir) {
            case EAST -> Direction.EAST;
            case WEST -> Direction.WEST;
            case UP -> Direction.UP;
            case DOWN -> Direction.DOWN;
            case SOUTH -> Direction.SOUTH;
            case NORTH -> Direction.NORTH;
        };
    }
}
