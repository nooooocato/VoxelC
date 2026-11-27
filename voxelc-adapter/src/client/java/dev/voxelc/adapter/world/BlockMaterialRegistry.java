package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.material.MaterialTable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Thread-safe registry mapping {@code (BlockState, QuadDirection)} pairs to GPU {@link MaterialTable}
 * IDs with real Minecraft 26.3 block-atlas sprite UVs and biome tint flags.
 */
public final class BlockMaterialRegistry {

    private static final BlockMaterialRegistry SHARED = new BlockMaterialRegistry();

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
        float[] uv = resolveAtlasUv(state, dir);
        int tintType = resolveTintType(state);
        return registerOrGet(key, tintType, uv[0], uv[1], uv[2], uv[3]);
    }

    /**
     * Registers a material entry with explicit UVs (used for headless testing and custom blocks).
     */
    public synchronized int registerDirect(int tintType, float u0, float v0, float u1, float v1) {
        int flags = MaterialEntryLayout.packFlags(false, false, GeneralQuadLayout.ALPHA_CUTOFF_NONE, 0);
        int id = table.registerMaterial(
                tintType, flags, 0, 0, 0, 0,
                List.of(new MaterialTable.WeightedVariantInput(u0, v0, u1, v1, 0, 0, 1)));
        version.incrementAndGet();
        return id;
    }

    private synchronized int registerOrGet(Key key, int tintType, float u0, float v0, float u1, float v1) {
        Integer existing = idByKey.get(key);
        if (existing != null) {
            return existing;
        }
        if (table.entryCount() >= MaterialEntryLayout.MAX_ENTRIES - 1) {
            return 0;
        }
        int id = registerDirect(tintType, u0, v0, u1, v1);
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

    private static int resolveTintType(BlockState state) {
        if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)) {
            return MaterialEntryLayout.TINT_GRASS;
        }
        if (state.is(BlockTags.LEAVES) || state.is(Blocks.VINE)) {
            return MaterialEntryLayout.TINT_FOLIAGE;
        }
        return MaterialEntryLayout.TINT_NONE;
    }

    private static float[] resolveAtlasUv(BlockState state, QuadDirection dir) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getModelManager() == null) {
                return new float[]{0.0f, 0.0f, 1.0f, 1.0f};
            }
            BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
            if (modelSet == null) {
                return new float[]{0.0f, 0.0f, 1.0f, 1.0f};
            }
            BlockStateModel model = modelSet.get(state);
            if (model == null) {
                return new float[]{0.0f, 0.0f, 1.0f, 1.0f};
            }
            Direction mcDir = toMcDirection(dir);
            List<BlockStateModelPart> parts = new ArrayList<>(2);
            model.collectParts(RandomSource.create(42L), parts);
            for (BlockStateModelPart part : parts) {
                List<BakedQuad> quads = part.getQuads(mcDir);
                if (quads.isEmpty()) {
                    quads = part.getQuads(null);
                }
                if (!quads.isEmpty()) {
                    TextureAtlasSprite sprite = quads.getFirst().materialInfo().sprite();
                    if (sprite != null) {
                        return new float[]{sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1()};
                    }
                }
            }
            if (model.particleMaterial() != null && model.particleMaterial().sprite() != null) {
                TextureAtlasSprite fallback = model.particleMaterial().sprite();
                return new float[]{fallback.getU0(), fallback.getV0(), fallback.getU1(), fallback.getV1()};
            }
        } catch (Throwable ignored) {
            // Fall back to full atlas UV if called before model manager is ready.
        }
        return new float[]{0.0f, 0.0f, 1.0f, 1.0f};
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
