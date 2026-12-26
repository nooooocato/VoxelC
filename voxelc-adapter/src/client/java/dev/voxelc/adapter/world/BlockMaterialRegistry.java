package dev.voxelc.adapter.world;

import dev.voxelc.adapter.lod.FenceLod1SpriteBaker;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.WeightedVariants;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.Weighted;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3fc;

/**
 * Thread-safe registry mapping {@code (BlockState, QuadDirection)} pairs to GPU {@link
 * MaterialTable} IDs with real Minecraft 26.3 block-atlas sprite UVs and biome tint flags.
 */
public final class BlockMaterialRegistry {

    private static final PackedTextureHandle DEFAULT_TIER_B_ATLAS_HANDLE =
            PackedTextureHandle.blockAtlas();
    private static final VarHandle BYTE_ARRAY_VH =
            MethodHandles.arrayElementVarHandle(byte[].class);
    private static final byte FAST_MAT_TIER_B = 1;
    private static final byte FAST_MAT_TIER_A = 2;
    private static final Field WEIGHTED_LIST_FIELD = findWeightedListField();

    private static Field findWeightedListField() {
        try {
            for (Field f : WeightedVariants.class.getDeclaredFields()) {
                if (WeightedList.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
        } catch (Throwable _) {
            // Reflection fallback when WeightedVariants field layout differs
        }
        return null;
    }

    private record Key(BlockState state, int dir) {}

    /**
     * Callback notified when a live face or cutout sprite material registers against a Minecraft
     * {@link TextureAtlasSprite}.
     */
    @FunctionalInterface
    public interface SpriteIngestionListener {
        void onMaterialSpriteResolved(
                TextureAtlasSprite sprite, int materialId, int[] variantIndices, boolean isCutout);
    }

    /**
     * Callback notified when a reload-baked synthetic cutout sprite (e.g. {@code #fence_lod1}) is
     * generated.
     */
    @FunctionalInterface
    public interface SyntheticSpriteIngestionListener {
        void onSyntheticCutoutSpriteResolved(
                String spriteKey,
                TextureAtlasSprite sourcePlankSprite,
                int fallbackArgb,
                int width,
                int height,
                byte[] fallbackRgba8Pixels,
                int materialId,
                int[] variantIndices);
    }

    private final BlockProfileRegistry blockProfiles;
    private final MaterialTable table = new MaterialTable();
    private final ConcurrentHashMap<Key, Integer> idByKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> cutoutSpriteMatIdByKey =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TextureAtlasSprite, Integer> cutoutSpriteMatIdBySprite =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, Integer> tintIndexByKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, VclodCodec.MaterialKey> stableKeyById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<VclodCodec.MaterialKey, Integer> idByStableKey =
            new ConcurrentHashMap<>();
    private final AtomicInteger version = new AtomicInteger(0);
    private final AtomicInteger resetEpoch = new AtomicInteger(0);
    private final AtomicInteger tierAPromotionEpoch = new AtomicInteger(0);
    private volatile SpriteIngestionListener spriteIngestionListener;
    private volatile SyntheticSpriteIngestionListener syntheticSpriteIngestionListener;
    private final ConcurrentHashMap<String, FenceLod1SpriteBaker.BakedFencePanel> bakedFencePanels =
            new ConcurrentHashMap<>();
    private volatile int[] fastMatIdByStateDir = newFilledArray(4096 * 6, -1);
    private volatile int[] fastTintByStateDir = newFilledArray(4096 * 6, Integer.MIN_VALUE);
    private volatile VclodCodec.MaterialKey[] fastStableKeyById = new VclodCodec.MaterialKey[1024];
    private volatile float[] fastFirstVariantUv4ById = new float[1024 * 4];
    private volatile byte[] fastTierStateById = new byte[1024];

    private void recordFastMaterialUv(
            int id, float u0, float v0, float u1, float v1, boolean isTierA) {
        if (id < 0) {
            return;
        }
        float[] uvs = fastFirstVariantUv4ById;
        int uvNeed = (id + 1) * 4;
        if (uvNeed > uvs.length) {
            uvs = Arrays.copyOf(uvs, Math.max(uvNeed, uvs.length * 2));
            fastFirstVariantUv4ById = uvs;
        }
        int base = id * 4;
        uvs[base] = u0;
        uvs[base + 1] = v0;
        uvs[base + 2] = u1;
        uvs[base + 3] = v1;

        byte[] states = fastTierStateById;
        if (id >= states.length) {
            states = Arrays.copyOf(states, Math.max(id + 64, states.length * 2));
            fastTierStateById = states;
        }
        BYTE_ARRAY_VH.setRelease(states, id, isTierA ? FAST_MAT_TIER_A : FAST_MAT_TIER_B);
    }

    private void recordFastMaterialFromTable(int id, boolean isTierA) {
        if (id < 0 || id >= table.entryCount()) {
            return;
        }
        MaterialEntryLayout.MaterialEntry e = table.entry(id);
        if (e != null && e.variantCount() > 0 && e.variantOffset() < table.variantCount()) {
            MaterialVariantLayout.MaterialVariant v = table.variant(e.variantOffset());
            recordFastMaterialUv(id, v.uvMinU(), v.uvMinV(), v.uvMaxU(), v.uvMaxV(), isTierA);
        }
    }

    private static int[] newFilledArray(int len, int fill) {
        int[] arr = new int[len];
        Arrays.fill(arr, fill);
        return arr;
    }

    private void cacheFastStateDir(BlockState state, int dir, int matId, int tintIdx) {
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (stateId < 0) {
            return;
        }
        int slot = stateId * 6 + dir;
        int[] matArr = fastMatIdByStateDir;
        int[] tintArr = fastTintByStateDir;
        if (slot >= matArr.length) {
            int newLen = Math.max(slot + 6, matArr.length * 2);
            int[] nextMat = Arrays.copyOf(matArr, newLen);
            Arrays.fill(nextMat, matArr.length, newLen, -1);
            int[] nextTint = Arrays.copyOf(tintArr, newLen);
            Arrays.fill(nextTint, tintArr.length, newLen, Integer.MIN_VALUE);
            matArr = nextMat;
            tintArr = nextTint;
            fastMatIdByStateDir = matArr;
            fastTintByStateDir = tintArr;
        }
        tintArr[slot] = tintIdx;
        matArr[slot] = matId;
    }

    public BlockMaterialRegistry() {
        this(new BlockProfileRegistry());
    }

    public BlockMaterialRegistry(BlockProfileRegistry blockProfiles) {
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
        registerDefaultSentinelEntry();
        version.incrementAndGet();
    }

    /**
     * Installs an optional listener receiving resolved {@link TextureAtlasSprite}s for Tier A
     * ingestion.
     */
    public void setSpriteIngestionListener(SpriteIngestionListener listener) {
        this.spriteIngestionListener = listener;
    }

    /**
     * Installs an optional listener receiving reload-baked synthetic cutout sprites ({@code
     * #fence_lod1}) for Tier A.
     */
    public void setSyntheticSpriteIngestionListener(SyntheticSpriteIngestionListener listener) {
        this.syntheticSpriteIngestionListener = listener;
    }

    /**
     * Returns the baked {@code K3a} {@code #fence_lod1} panel for {@code spriteKey}, or {@code
     * null}.
     */
    public FenceLod1SpriteBaker.BakedFencePanel bakedFencePanel(String spriteKey) {
        return spriteKey != null ? bakedFencePanels.get(spriteKey) : null;
    }

    private void registerDefaultSentinelEntry() {
        int defaultFlags =
                MaterialEntryLayout.packFlags(false, false, GeneralQuadLayout.ALPHA_CUTOFF_NONE, 0);
        int id =
                table.registerMaterial(
                        MaterialEntryLayout.TINT_NONE,
                        defaultFlags,
                        0,
                        DEFAULT_TIER_B_ATLAS_HANDLE,
                        0,
                        0,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.0f, 0.0f, 1.0f, 1.0f, 0, 1)));
        recordFastMaterialUv(id, 0.0f, 0.0f, 1.0f, 1.0f, false);
    }

    /**
     * Resolves or registers a GPU material ID for {@code (state, dir)}, extracting real block-atlas
     * UVs from Minecraft's active {@link BlockStateModelSet} when available.
     */
    public int resolveMaterialId(BlockState state, QuadDirection dir) {
        if (state == null || state.isAir() || dir == null) {
            return 0;
        }
        int dirId = dir.dir();
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (stateId >= 0) {
            int slot = stateId * 6 + dirId;
            int[] matArr = fastMatIdByStateDir;
            if (slot < matArr.length) {
                int cached = matArr[slot];
                if (cached >= 0) {
                    return cached;
                }
            }
        }
        Key key = new Key(state, dirId);
        for (; ; ) {
            Integer existing = idByKey.get(key);
            if (existing != null) {
                return existing;
            }
            int epoch = resetEpoch.get();
            ResolvedFaceMaterial resolved = resolveFaceMaterial(state, dir);
            synchronized (this) {
                if (resetEpoch.get() == epoch) {
                    return registerOrGet(key, resolved);
                }
            }
        }
    }

    /**
     * Resolves the registered Minecraft {@code BlockColors} tint index for {@code (state, dir)}, or
     * {@code -1} if this face is not tinted. Works for any vanilla or modded solid block.
     */
    public int resolveFaceTintIndex(BlockState state, QuadDirection dir) {
        if (state == null || state.isAir() || dir == null) {
            return -1;
        }
        int dirId = dir.dir();
        int stateId = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (stateId >= 0) {
            int slot = stateId * 6 + dirId;
            int[] tintArr = fastTintByStateDir;
            if (slot < tintArr.length) {
                int cached = tintArr[slot];
                if (cached != Integer.MIN_VALUE) {
                    return cached;
                }
            }
        }
        Key key = new Key(state, dirId);
        Integer existing = tintIndexByKey.get(key);
        if (existing != null) {
            return existing;
        }
        resolveMaterialId(state, dir);
        return tintIndexByKey.getOrDefault(key, -1);
    }

    /** Returns whether {@code (state, dir)} requires per-biome tinting. */
    public boolean isTintedFace(BlockState state, QuadDirection dir) {
        return resolveFaceTintIndex(state, dir) >= 0;
    }

    /** Returns whether {@code state} uses foliage colormap rather than grass colormap. */
    public boolean isFoliageTinted(BlockState state) {
        return state != null && blockProfiles.resolve(state).isFoliageTint();
    }

    /**
     * Registers a material entry with explicit UVs (used for headless testing and custom blocks).
     */
    public synchronized int registerDirect(int tintType, float u0, float v0, float u1, float v1) {
        return registerDirect(
                tintType,
                false,
                0,
                List.of(MaterialTable.WeightedVariantInput.blockAtlas(u0, v0, u1, v1, 0, 1)));
    }

    /** Registers a material entry with explicit variants and optional overlay material ID. */
    public synchronized int registerDirect(
            int tintType, int overlayMatId, List<MaterialTable.WeightedVariantInput> variants) {
        return registerDirect(tintType, false, overlayMatId, variants);
    }

    /**
     * Registers a material entry with explicit emissive flag, variants, and optional overlay
     * material ID.
     */
    public synchronized int registerDirect(
            int tintType,
            boolean emissive,
            int overlayMatId,
            List<MaterialTable.WeightedVariantInput> variants) {
        return registerDirect(tintType, emissive, emissive ? 15 : 0, overlayMatId, variants);
    }

    /**
     * Registers a material entry with explicit emissive flag, intrinsic block light emission,
     * variants, and optional overlay material ID.
     */
    public synchronized int registerDirect(
            int tintType,
            boolean emissive,
            int lightEmission,
            int overlayMatId,
            List<MaterialTable.WeightedVariantInput> variants) {
        int matClass =
                (tintType == MaterialEntryLayout.TINT_WATER)
                        ? MaterialEntryLayout.MAT_CLASS_WATER
                        : MaterialEntryLayout.MAT_CLASS_DEFAULT;
        return registerDirect(tintType, emissive, lightEmission, matClass, overlayMatId, variants);
    }

    private synchronized int registerDirect(
            int tintType,
            boolean emissive,
            int lightEmission,
            int matClass,
            int overlayMatId,
            List<MaterialTable.WeightedVariantInput> variants) {
        int clampedEmit = Math.clamp(lightEmission, 0, 15);
        int flags =
                MaterialEntryLayout.packFlags(
                        emissive,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        matClass,
                        clampedEmit);
        int id =
                table.registerMaterial(
                        tintType, flags, overlayMatId, DEFAULT_TIER_B_ATLAS_HANDLE, 0, 0, variants);
        recordFastMaterialFromTable(id, false);
        version.incrementAndGet();
        return id;
    }

    synchronized int registerFaceForTest(
            BlockState state, QuadDirection dir, int tintType, int tintIndex, String spriteKey) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(dir, "dir");
        ResolvedFaceMaterial resolved =
                new ResolvedFaceMaterial(
                        tintType,
                        tintIndex,
                        false,
                        0,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.0f, 0.0f, 1.0f, 1.0f, 0, 1)),
                        null,
                        null,
                        List.of(),
                        spriteKey);
        return registerOrGet(new Key(state, dir.dir()), resolved);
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
            overlayMatId =
                    registerDirect(MaterialEntryLayout.TINT_GRASS, ov[0], ov[1], ov[2], ov[3]);
            if (resolved.overlaySprite() != null) {
                notifyVariantSpritesIngestion(
                        overlayMatId, new int[] {1}, List.of(resolved.overlaySprite()));
            }
        }
        int matClass =
                (resolved.tintType() == MaterialEntryLayout.TINT_WATER)
                        ? MaterialEntryLayout.MAT_CLASS_WATER
                        : (BlockStateDescriptorBaker.isGlassBlock(key.state().getBlock())
                                ? MaterialEntryLayout.MAT_CLASS_GLASS
                                : (BlockStateDescriptorBaker.isFoliageCanopyBlock(
                                                key.state().getBlock())
                                        ? MaterialEntryLayout.MAT_CLASS_FOLIAGE
                                        : MaterialEntryLayout.MAT_CLASS_DEFAULT));
        int id =
                registerDirect(
                        resolved.tintType(),
                        resolved.emissive(),
                        resolved.lightEmission(),
                        matClass,
                        overlayMatId,
                        resolved.variants());
        tintIndexByKey.put(key, resolved.tintIndex());
        cacheFastStateDir(key.state(), key.dir(), id, resolved.tintIndex());
        idByKey.put(key, id);
        VclodCodec.MaterialKey stableKey = buildStableMaterialKey(key, resolved, overlayMatId != 0);
        stableKeyById.put(id, stableKey);
        registerStableKeyMapping(stableKey, id, resolved.tintType());
        if (id >= 0) {
            VclodCodec.MaterialKey[] skArr = fastStableKeyById;
            if (id >= skArr.length) {
                skArr = Arrays.copyOf(skArr, Math.max(id + 1, skArr.length * 2));
                fastStableKeyById = skArr;
            }
            skArr[id] = stableKey;
        }
        boolean isCutout =
                blockProfiles.resolve(key.state()).renderLayer() == GeneralQuadLayout.LAYER_CUTOUT;
        notifyVariantSpritesIngestion(
                id,
                MaterialTable.expandedVariantCounts(resolved.variants()),
                resolved.variantSprites(),
                isCutout);
        return id;
    }

    private void registerStableKeyMapping(VclodCodec.MaterialKey stableKey, int id, int tintType) {
        Integer existingId = idByStableKey.get(stableKey);
        if (existingId == null) {
            idByStableKey.put(stableKey, id);
            return;
        }
        if (tintType != MaterialEntryLayout.TINT_NONE) {
            MaterialEntryLayout.MaterialEntry existingEntry = entry(existingId);
            if (existingEntry != null
                    && existingEntry.tintType() == MaterialEntryLayout.TINT_NONE) {
                idByStableKey.put(stableKey, id);
            }
        }
    }

    /**
     * Returns {@code true} strictly for pure fluid blocks ({@link LiquidBlock}), never waterlogged
     * blocks.
     */
    public static boolean isPureFluidBlock(BlockState state) {
        return state != null
                && state.getBlock() instanceof LiquidBlock
                && !state.getFluidState().isEmpty();
    }

    /**
     * Returns the stable {@code .vclod} v3 {@code (spriteKey, faceRole)} for runtime {@code
     * materialId}.
     */
    public VclodCodec.MaterialKey stableKeyForMaterialId(int materialId) {
        if (materialId <= 0) {
            return VclodCodec.MaterialKey.SENTINEL;
        }
        VclodCodec.MaterialKey[] skArr = fastStableKeyById;
        if (materialId < skArr.length) {
            VclodCodec.MaterialKey fast = skArr[materialId];
            if (fast != null) {
                return fast;
            }
        }
        return stableKeyById.getOrDefault(materialId, VclodCodec.MaterialKey.SENTINEL);
    }

    /**
     * Resolves a stable {@code .vclod} v3 {@code (spriteKey, faceRole)} to the current runtime
     * {@code materialId} ({@code -1} if absent).
     */
    public int resolveMaterialIdByStableKey(VclodCodec.MaterialKey key) {
        if (key == null || key.spriteKey().isEmpty()) {
            return 0;
        }
        return idByStableKey.getOrDefault(key, -1);
    }

    /**
     * Computes a deterministic 64-bit FNV-1a signature over all currently registered stable
     * material keys.
     */
    public long computeResourcePackHash() {
        long h = 0xcbf29ce484222325L;
        List<VclodCodec.MaterialKey> keys = new ArrayList<>(idByStableKey.keySet());
        keys.sort(
                Comparator.comparing(VclodCodec.MaterialKey::spriteKey)
                        .thenComparingInt(VclodCodec.MaterialKey::faceRole));
        for (VclodCodec.MaterialKey mk : keys) {
            String s = mk.spriteKey();
            for (int i = 0; i < s.length(); i++) {
                h = (h ^ s.charAt(i)) * 0x100000001b3L;
            }
            h = (h ^ (mk.faceRole() & 0xFF)) * 0x100000001b3L;
        }
        return h == 0L ? 1L : h;
    }

    private static VclodCodec.MaterialKey buildStableMaterialKey(
            Key key, ResolvedFaceMaterial resolved, boolean hasOverlay) {
        String spriteKey = resolved.explicitSpriteKey();
        if ((spriteKey == null || spriteKey.isEmpty()) && resolved.variantSprites() != null) {
            for (TextureAtlasSprite s : resolved.variantSprites()) {
                if (s != null && s.contents() != null) {
                    spriteKey = s.contents().name().toString();
                    break;
                }
            }
        }
        if (spriteKey == null || spriteKey.isEmpty()) {
            spriteKey = BuiltInRegistries.BLOCK.getKey(key.state().getBlock()).toString();
        }
        byte role;
        if (isPureFluidBlock(key.state())) {
            role = VclodCodec.MaterialKey.ROLE_FLUID;
        } else if (hasOverlay) {
            role = VclodCodec.MaterialKey.ROLE_OVERLAY;
        } else if (key.dir() == QuadDirection.UP.dir() || key.dir() == QuadDirection.DOWN.dir()) {
            role = VclodCodec.MaterialKey.ROLE_TOP;
        } else {
            role = VclodCodec.MaterialKey.ROLE_SIDE;
        }
        return new VclodCodec.MaterialKey(spriteKey, role);
    }

    void notifyVariantSpritesIngestion(
            int materialId, int[] expandedCounts, List<TextureAtlasSprite> variantSprites) {
        notifyVariantSpritesIngestion(materialId, expandedCounts, variantSprites, false);
    }

    void notifyVariantSpritesIngestion(
            int materialId,
            int[] expandedCounts,
            List<TextureAtlasSprite> variantSprites,
            boolean isCutout) {
        SpriteIngestionListener listener = this.spriteIngestionListener;
        if (listener == null
                || variantSprites == null
                || variantSprites.isEmpty()
                || materialId <= 0) {
            return;
        }
        MaterialEntryLayout.MaterialEntry entry = table.entry(materialId);
        List<String> spriteNames = new ArrayList<>(variantSprites.size());
        Map<String, TextureAtlasSprite> spriteByName = new LinkedHashMap<>();
        for (TextureAtlasSprite sprite : variantSprites) {
            if (sprite != null && sprite.contents() != null) {
                String spriteName = sprite.contents().name().toString();
                spriteNames.add(spriteName);
                spriteByName.putIfAbsent(spriteName, sprite);
            } else {
                spriteNames.add(null);
            }
        }
        Map<String, int[]> grouped =
                groupExpandedVariantIndices(
                        entry.variantOffset(), entry.variantCount(), expandedCounts, spriteNames);
        for (Map.Entry<String, int[]> group : grouped.entrySet()) {
            listener.onMaterialSpriteResolved(
                    spriteByName.get(group.getKey()), materialId, group.getValue(), isCutout);
        }
    }

    public static Map<String, int[]> groupExpandedVariantIndices(
            int variantOffset, int variantCount, int[] expandedCounts, List<String> spriteNames) {
        if (expandedCounts == null
                || spriteNames == null
                || spriteNames.isEmpty()
                || variantCount <= 0) {
            return Map.of();
        }
        int groupCount = Math.min(expandedCounts.length, spriteNames.size());
        int cursor = variantOffset;
        int limit = variantOffset + variantCount;
        Map<String, List<Integer>> indicesBySpriteName = new LinkedHashMap<>();
        for (int i = 0; i < groupCount && cursor < limit; i++) {
            int span = Math.max(0, expandedCounts[i]);
            String spriteName = spriteNames.get(i);
            if (spriteName != null && span > 0) {
                List<Integer> idxs =
                        indicesBySpriteName.computeIfAbsent(spriteName, _ -> new ArrayList<>());
                for (int r = 0; r < span && cursor + r < limit; r++) {
                    idxs.add(cursor + r);
                }
            }
            cursor += span;
        }
        Map<String, int[]> result = new LinkedHashMap<>(indicesBySpriteName.size());
        for (Map.Entry<String, List<Integer>> group : indicesBySpriteName.entrySet()) {
            List<Integer> list = group.getValue();
            int[] indices = new int[list.size()];
            for (int i = 0; i < list.size(); i++) {
                indices[i] = list.get(i);
            }
            result.put(group.getKey(), indices);
        }
        return result;
    }

    /**
     * @return monotonic epoch incremented whenever a Tier-B material promotes to Tier-A.
     */
    public int tierAPromotionEpoch() {
        return tierAPromotionEpoch.get();
    }

    /**
     * @return monotonic version incremented whenever a new material is registered.
     */
    public int version() {
        return version.get();
    }

    /**
     * Returns cached material ID for {@code (state, dir)} without mutating the registry, or {@code
     * -1}.
     */
    public int resolveExistingMaterialId(BlockState state, QuadDirection dir) {
        if (state == null || state.isAir() || dir == null) {
            return -1;
        }
        Integer existing = idByKey.get(new Key(state, dir.dir()));
        return existing != null ? existing : -1;
    }

    /**
     * Returns the registered {@link MaterialEntryLayout.MaterialEntry} for {@code materialId}, or
     * {@code null}.
     */
    public synchronized MaterialEntryLayout.MaterialEntry entry(int materialId) {
        if (materialId < 0 || materialId >= table.entryCount()) {
            return null;
        }
        return table.entry(materialId);
    }

    /**
     * Returns the registered {@link MaterialVariantLayout.MaterialVariant} for {@code
     * variantIndex}, or {@code null}.
     */
    public synchronized MaterialVariantLayout.MaterialVariant variant(int variantIndex) {
        if (variantIndex < 0 || variantIndex >= table.variantCount()) {
            return null;
        }
        return table.variant(variantIndex);
    }

    /**
     * @return current entry count in the backing {@link MaterialTable}.
     */
    public synchronized int entryCount() {
        return table.entryCount();
    }

    /**
     * Atomically promotes an existing material entry and its specified variant indices from Tier B
     * block-atlas fallback to Tier A {@code Sampler2DArray} handles at Stage-0 frame boundary,
     * bumping {@link #version()} so {@code GpuRenderSession.syncMaterials()} uploads the change.
     */
    public synchronized boolean upgradeMaterialToTierA(
            int materialId,
            int[] variantIndices,
            PackedTextureHandle colorHandle,
            PackedTextureHandle alphaHandle,
            int animSlot,
            int macroMaskId) {
        if (materialId <= 0 || materialId >= table.entryCount()) {
            return false;
        }
        MaterialEntryLayout.MaterialEntry existing = table.entry(materialId);
        boolean includesFirstVariant = variantIndices == null || variantIndices.length == 0;
        if (variantIndices != null) {
            for (int varIdx : variantIndices) {
                if (varIdx == existing.variantOffset()) {
                    includesFirstVariant = true;
                }
                if (varIdx >= 0 && varIdx < table.variantCount()) {
                    table.updateVariantColorHandle(varIdx, colorHandle);
                }
            }
        }
        boolean promotedFromTierB = existing.colorTexHandle().isTierB();
        if (includesFirstVariant || promotedFromTierB) {
            int existingAnim = existing.animAndMacroId() & 0xFFFF;
            int existingMacro = existing.animAndMacroId() >>> 16;
            int effectiveAnimSlot = animSlot != 0 ? animSlot : existingAnim;
            int effectiveMacroMaskId = macroMaskId != 0 ? macroMaskId : existingMacro;
            table.updateMaterialHandles(
                    materialId, colorHandle, alphaHandle, effectiveAnimSlot, effectiveMacroMaskId);
            if (!colorHandle.isTierB()) {
                byte[] states = fastTierStateById;
                if (materialId < states.length) {
                    BYTE_ARRAY_VH.setRelease(states, materialId, FAST_MAT_TIER_A);
                } else {
                    recordFastMaterialFromTable(materialId, true);
                }
            }
        }
        if (promotedFromTierB && !colorHandle.isTierB()) {
            tierAPromotionEpoch.incrementAndGet();
        }
        version.incrementAndGet();
        return true;
    }

    /**
     * Wait-free check whether {@code materialId} is already promoted to a Tier-A color texture
     * array handle.
     */
    public boolean isTierAMaterial(int materialId) {
        if (materialId <= 0) {
            return false;
        }
        byte[] states = fastTierStateById;
        return materialId < states.length
                && ((byte) BYTE_ARRAY_VH.getAcquire(states, materialId)) == FAST_MAT_TIER_A;
    }

    /**
     * Wait-free first-variant atlas UV lookup for hot Render-Thread / background {@code
     * MacroCard16} expansion ({@code 0} monitor acquisitions): returns {@code [0, 0, 1, 1]} for
     * Tier-A materials and the registered Tier-B atlas rect for unpromoted materials.
     */
    public boolean resolveFirstVariantAtlasUv(int materialId, float[] outUv4) {
        if (materialId <= 0 || outUv4 == null || outUv4.length < 4) {
            return false;
        }
        byte[] states = fastTierStateById;
        if (materialId >= states.length) {
            return false;
        }
        byte state = (byte) BYTE_ARRAY_VH.getAcquire(states, materialId);
        if (state == FAST_MAT_TIER_A) {
            outUv4[0] = 0.0f;
            outUv4[1] = 0.0f;
            outUv4[2] = 1.0f;
            outUv4[3] = 1.0f;
            return true;
        }
        if (state == FAST_MAT_TIER_B) {
            float[] uvs = fastFirstVariantUv4ById;
            int base = materialId * 4;
            if (base + 3 < uvs.length) {
                outUv4[0] = uvs[base];
                outUv4[1] = uvs[base + 1];
                outUv4[2] = uvs[base + 2];
                outUv4[3] = uvs[base + 3];
                return true;
            }
        }
        return false;
    }

    /**
     * Registers or looks up a sprite-keyed {@code K3a} static cutout material entry (vanilla or
     * custom resource pack) and triggers Tier-A {@code K3a} cutout mip dilation ingestion.
     */
    public int resolveCutoutSpriteMaterialId(
            TextureAtlasSprite sprite, int matClass, int lightEmission, int cutoffMode) {
        if (sprite == null || sprite.contents() == null) {
            return 0;
        }
        String spriteKey = sprite.contents().name().toString();
        if (spriteKey.isEmpty()) {
            return 0;
        }
        Integer existing = cutoutSpriteMatIdByKey.get(spriteKey);
        if (existing != null) {
            return existing;
        }
        int id;
        int varOffset;
        synchronized (this) {
            existing = cutoutSpriteMatIdByKey.get(spriteKey);
            if (existing != null) {
                return existing;
            }
            if (table.entryCount() >= MaterialEntryLayout.MAX_ENTRIES - 2) {
                return 0;
            }
            int clampedEmit = Math.clamp(lightEmission, 0, 15);
            int flags =
                    MaterialEntryLayout.packFlags(
                            clampedEmit >= 15, false, cutoffMode, matClass, clampedEmit);
            id =
                    table.registerMaterial(
                            MaterialEntryLayout.TINT_NONE,
                            flags,
                            0,
                            DEFAULT_TIER_B_ATLAS_HANDLE,
                            0,
                            0,
                            List.of(
                                    MaterialTable.WeightedVariantInput.blockAtlas(
                                            sprite.getU0(),
                                            sprite.getV0(),
                                            sprite.getU1(),
                                            sprite.getV1(),
                                            0,
                                            1)));
            varOffset = table.entry(id).variantOffset();
            recordFastMaterialUv(
                    id, sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(), false);
            cutoutSpriteMatIdByKey.put(spriteKey, id);
            cutoutSpriteMatIdBySprite.clear();
            version.incrementAndGet();
        }
        SpriteIngestionListener listener = this.spriteIngestionListener;
        if (listener != null) {
            listener.onMaterialSpriteResolved(sprite, id, new int[] {varOffset}, true);
        }
        return id;
    }

    /**
     * Returns the promoted Tier-A material ID for a static cutout sprite, or {@code 0} while the
     * sprite remains on Tier-B (preventing atlas vs sprite-local UV mismatches).
     */
    public int resolvePromotedTierACutoutMaterialId(TextureAtlasSprite sprite) {
        if (sprite == null || sprite.contents() == null) {
            return 0;
        }
        Integer cached = cutoutSpriteMatIdBySprite.get(sprite);
        int id;
        if (cached != null) {
            id = cached;
        } else {
            Integer byKey = cutoutSpriteMatIdByKey.get(sprite.contents().name().toString());
            id = byKey != null ? byKey : 0;
            if (id > 0) {
                cutoutSpriteMatIdBySprite.put(sprite, id);
            }
        }
        if (id <= 0) {
            return 0;
        }
        return isTierAMaterial(id) ? id : 0;
    }

    /** Returns the number of registered sprite-keyed {@code K3a} static cutout entries. */
    public int cutoutSpriteMaterialCount() {
        return cutoutSpriteMatIdByKey.size();
    }

    /**
     * Resolves or registers a {@code K3a} {@code 1.0 m} wooden fence panel cutout material keyed by
     * {@code MaterialKey("<plankSprite>#fence_lod1", ROLE_SIDE)} for {@code LOD 1..2} {@code
     * MacroCard16} proxies.
     */
    public int resolveFenceLod1MaterialId(BlockState state, String fallbackBlockId) {
        if (state == null || state.isAir()) {
            return 0;
        }
        int baseMatId = resolveMaterialId(state, QuadDirection.EAST);
        VclodCodec.MaterialKey baseKey = stableKeyForMaterialId(baseMatId);
        String baseSprite =
                (baseKey != null && !baseKey.spriteKey().isEmpty())
                        ? baseKey.spriteKey()
                        : (fallbackBlockId != null
                                ? fallbackBlockId
                                : "minecraft:block/oak_planks");
        VclodCodec.MaterialKey fenceKey =
                FenceLod1SpriteBaker.materialKeyForPlankSprite(baseSprite);
        Integer existing = idByStableKey.get(fenceKey);
        if (existing != null) {
            return existing;
        }
        int id;
        int varOffset;
        int fallbackRgb = 0xFF000000 | state.getBlock().defaultMapColor().col;
        TextureAtlasSprite sourcePlankSprite = null;
        FenceLod1SpriteBaker.BakedFencePanel bakedPanel;
        synchronized (this) {
            existing = idByStableKey.get(fenceKey);
            if (existing != null) {
                return existing;
            }
            if (table.entryCount() >= MaterialEntryLayout.MAX_ENTRIES - 2) {
                return baseMatId;
            }
            MaterialEntryLayout.MaterialEntry baseEntry =
                    baseMatId > 0 && baseMatId < table.entryCount() ? table.entry(baseMatId) : null;
            float u0 = 0.0f, v0 = 0.0f, u1 = 1.0f, v1 = 1.0f;
            if (baseEntry != null && baseEntry.variantCount() > 0) {
                MaterialVariantLayout.MaterialVariant v = table.variant(baseEntry.variantOffset());
                u0 = v.uvMinU();
                v0 = v.uvMinV();
                u1 = v.uvMaxU();
                v1 = v.uvMaxV();
            }
            try {
                ResolvedFaceMaterial resolvedBase = resolveFaceMaterial(state, QuadDirection.EAST);
                if (resolvedBase.variantSprites() != null
                        && !resolvedBase.variantSprites().isEmpty()) {
                    sourcePlankSprite = resolvedBase.variantSprites().getFirst();
                }
            } catch (Throwable _) {
                // Headless test without active Minecraft texture atlas: use MapColor fallback.
            }
            bakedPanel = FenceLod1SpriteBaker.bakePanel(baseSprite, null, 0, 0, fallbackRgb);
            bakedFencePanels.put(fenceKey.spriteKey(), bakedPanel);
            int flags =
                    MaterialEntryLayout.packFlags(
                            false,
                            false,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                            MaterialEntryLayout.MAT_CLASS_DEFAULT,
                            0);
            id =
                    table.registerMaterial(
                            MaterialEntryLayout.TINT_NONE,
                            flags,
                            0,
                            DEFAULT_TIER_B_ATLAS_HANDLE,
                            0,
                            0,
                            List.of(
                                    MaterialTable.WeightedVariantInput.blockAtlas(
                                            u0, v0, u1, v1, 0, 1)));
            varOffset = table.entry(id).variantOffset();
            recordFastMaterialUv(id, u0, v0, u1, v1, false);
            stableKeyById.put(id, fenceKey);
            idByStableKey.put(fenceKey, id);
            cutoutSpriteMatIdByKey.put(fenceKey.spriteKey(), id);
            cutoutSpriteMatIdBySprite.clear();
            VclodCodec.MaterialKey[] skArr = fastStableKeyById;
            if (id >= skArr.length) {
                skArr = Arrays.copyOf(skArr, Math.max(id + 64, skArr.length * 2));
                fastStableKeyById = skArr;
            }
            skArr[id] = fenceKey;
            version.incrementAndGet();
        }
        SyntheticSpriteIngestionListener synthListener = this.syntheticSpriteIngestionListener;
        if (synthListener != null) {
            synthListener.onSyntheticCutoutSpriteResolved(
                    fenceKey.spriteKey(),
                    sourcePlankSprite,
                    fallbackRgb,
                    bakedPanel.width(),
                    bakedPanel.height(),
                    bakedPanel.rgbaBase(),
                    id,
                    new int[] {varOffset});
        }
        return id;
    }

    /** Clears all cached material mappings on resource-pack reload and bumps {@link #version()}. */
    public synchronized void reset() {
        resetEpoch.incrementAndGet();
        table.reset();
        fastFirstVariantUv4ById = new float[fastFirstVariantUv4ById.length];
        fastTierStateById = new byte[fastTierStateById.length];
        registerDefaultSentinelEntry();
        idByKey.clear();
        cutoutSpriteMatIdByKey.clear();
        cutoutSpriteMatIdBySprite.clear();
        bakedFencePanels.clear();
        tintIndexByKey.clear();
        fastMatIdByStateDir = newFilledArray(fastMatIdByStateDir.length, -1);
        fastTintByStateDir = newFilledArray(fastTintByStateDir.length, Integer.MIN_VALUE);
        stableKeyById.clear();
        idByStableKey.clear();
        fastStableKeyById = new VclodCodec.MaterialKey[fastStableKeyById.length];
        version.incrementAndGet();
    }

    /** Uploads the current {@link MaterialTable} entries and variants to {@code backend}. */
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

    private record VariantKey(float u0, float v0, float u1, float v1, int uvTransform) {}

    private record ExtractedVariants(
            List<MaterialTable.WeightedVariantInput> variants,
            List<TextureAtlasSprite> variantSprites) {
        static final ExtractedVariants EMPTY = new ExtractedVariants(List.of(), List.of());
    }

    private record ResolvedFaceMaterial(
            int tintType,
            int tintIndex,
            boolean emissive,
            int lightEmission,
            List<MaterialTable.WeightedVariantInput> variants,
            float[] overlayUv,
            TextureAtlasSprite overlaySprite,
            List<TextureAtlasSprite> variantSprites,
            String explicitSpriteKey) {
        ResolvedFaceMaterial(
                int tintType,
                int tintIndex,
                boolean emissive,
                int lightEmission,
                List<MaterialTable.WeightedVariantInput> variants,
                float[] overlayUv) {
            this(
                    tintType,
                    tintIndex,
                    emissive,
                    lightEmission,
                    variants,
                    overlayUv,
                    null,
                    List.of(),
                    null);
        }

        ResolvedFaceMaterial(
                int tintType,
                int tintIndex,
                boolean emissive,
                int lightEmission,
                List<MaterialTable.WeightedVariantInput> variants,
                float[] overlayUv,
                TextureAtlasSprite overlaySprite,
                List<TextureAtlasSprite> variantSprites) {
            this(
                    tintType,
                    tintIndex,
                    emissive,
                    lightEmission,
                    variants,
                    overlayUv,
                    overlaySprite,
                    variantSprites,
                    null);
        }
    }

    private ResolvedFaceMaterial resolveFaceMaterial(BlockState state, QuadDirection dir) {
        BlockRenderProfile profile = blockProfiles.resolve(state);
        int fallbackTintType = profile.tintTypeForDirection(dir);
        int fallbackTintIndex = fallbackTintType != MaterialEntryLayout.TINT_NONE ? 0 : -1;
        boolean emissive = profile.emissive();
        int lightEmission = Math.clamp(state.getLightEmission(), 0, 15);
        List<MaterialTable.WeightedVariantInput> fallback =
                List.of(
                        MaterialTable.WeightedVariantInput.blockAtlas(
                                0.0f, 0.0f, 1.0f, 1.0f, 0, 1));
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getModelManager() == null) {
                if (fallbackTintType == MaterialEntryLayout.TINT_NONE
                        && state.getBlock() instanceof LeavesBlock
                        && !state.is(Blocks.CHERRY_LEAVES)
                        && !state.is(Blocks.AZALEA_LEAVES)
                        && !state.is(Blocks.FLOWERING_AZALEA_LEAVES)) {
                    fallbackTintType = MaterialEntryLayout.TINT_FOLIAGE;
                    fallbackTintIndex = 0;
                }
                return new ResolvedFaceMaterial(
                        fallbackTintType,
                        fallbackTintIndex,
                        emissive,
                        lightEmission,
                        fallback,
                        null);
            }
            if (isPureFluidBlock(state)) {
                var fluidModelSet = mc.getModelManager().getFluidStateModelSet();
                if (fluidModelSet != null) {
                    var fm = fluidModelSet.get(state.getFluidState());
                    var stillMat = fm != null ? fm.stillMaterial() : null;
                    TextureAtlasSprite fluidSprite = stillMat != null ? stillMat.sprite() : null;
                    if (fluidSprite != null) {
                        List<MaterialTable.WeightedVariantInput> fluidVar =
                                List.of(
                                        MaterialTable.WeightedVariantInput.blockAtlas(
                                                fluidSprite.getU0(),
                                                fluidSprite.getV0(),
                                                fluidSprite.getU1(),
                                                fluidSprite.getV1(),
                                                0,
                                                1));
                        boolean hasTint = fm.tintSource() != null;
                        boolean biomeWaterTint =
                                hasTint
                                        && ((fm.tintSource().color(state) & 0xFFFFFF) == 0xFFFFFF
                                                || BlockStateDescriptorBaker.safeIsWaterTagged(
                                                        state.getFluidState()));
                        int fluidTintType =
                                biomeWaterTint
                                        ? MaterialEntryLayout.TINT_WATER
                                        : MaterialEntryLayout.TINT_NONE;
                        int fluidTintIndex = hasTint ? 0 : -1;
                        return new ResolvedFaceMaterial(
                                fluidTintType,
                                fluidTintIndex,
                                emissive,
                                lightEmission,
                                fluidVar,
                                null,
                                null,
                                List.of(fluidSprite));
                    }
                }
            }
            BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
            if (modelSet == null) {
                return new ResolvedFaceMaterial(
                        fallbackTintType,
                        fallbackTintIndex,
                        emissive,
                        lightEmission,
                        fallback,
                        null);
            }
            BlockStateModel model = modelSet.get(state);
            if (model == null) {
                return new ResolvedFaceMaterial(
                        fallbackTintType,
                        fallbackTintIndex,
                        emissive,
                        lightEmission,
                        fallback,
                        null);
            }
            Direction mcDir = toMcDirection(dir);
            List<BlockStateModelPart> parts = new ArrayList<>(2);
            DetectedFaceTint detectedTint = detectFaceTint(mc, state, model, mcDir, parts);
            int tintType = detectedTint.tintType();
            int tintIndex = detectedTint.tintIndex();
            float[] overlayUv = detectedTint.overlayUv();
            TextureAtlasSprite overlaySprite = detectedTint.overlaySprite();

            ExtractedVariants direct =
                    tryExtractWeightedVariants(model, dir, mcDir, tintType, parts);
            if (!direct.variants().isEmpty()) {
                return new ResolvedFaceMaterial(
                        tintType,
                        tintIndex,
                        emissive,
                        lightEmission,
                        direct.variants(),
                        overlayUv,
                        overlaySprite,
                        direct.variantSprites());
            }

            Map<VariantKey, Integer> variantCounts = new LinkedHashMap<>();
            Map<VariantKey, TextureAtlasSprite> variantSpriteMap = new LinkedHashMap<>();
            for (int probe = 0; probe < 16; probe++) {
                parts.clear();
                model.collectParts(RandomSource.create(0x9E3779B97F4A7C15L * (probe + 1L)), parts);
                BakedQuad primary = findFirstQuad(parts, mcDir, tintType);
                TextureAtlasSprite sprite = extractSprite(model, primary);
                VariantKey vk = buildVariantKey(model, primary, dir);
                variantCounts.merge(vk, 1, Integer::sum);
                if (sprite != null) {
                    variantSpriteMap.putIfAbsent(vk, sprite);
                }
            }

            List<MaterialTable.WeightedVariantInput> variants =
                    new ArrayList<>(variantCounts.size());
            List<TextureAtlasSprite> variantSprites = new ArrayList<>(variantCounts.size());
            for (Map.Entry<VariantKey, Integer> e : variantCounts.entrySet()) {
                VariantKey vk = e.getKey();
                variants.add(
                        MaterialTable.WeightedVariantInput.blockAtlas(
                                vk.u0(),
                                vk.v0(),
                                vk.u1(),
                                vk.v1(),
                                vk.uvTransform(),
                                e.getValue()));
                variantSprites.add(variantSpriteMap.get(vk));
            }
            if (variants.isEmpty()) {
                return new ResolvedFaceMaterial(
                        tintType, tintIndex, emissive, lightEmission, fallback, overlayUv);
            }
            return new ResolvedFaceMaterial(
                    tintType,
                    tintIndex,
                    emissive,
                    lightEmission,
                    List.copyOf(variants),
                    overlayUv,
                    overlaySprite,
                    variantSprites);
        } catch (Throwable _) {
            return new ResolvedFaceMaterial(
                    fallbackTintType, fallbackTintIndex, emissive, lightEmission, fallback, null);
        }
    }

    record DetectedFaceTint(
            int tintType, int tintIndex, float[] overlayUv, TextureAtlasSprite overlaySprite) {
        static final DetectedFaceTint NONE =
                new DetectedFaceTint(MaterialEntryLayout.TINT_NONE, -1, null, null);
    }

    private static DetectedFaceTint detectFaceTint(
            Minecraft mc,
            BlockState state,
            BlockStateModel model,
            Direction mcDir,
            List<BlockStateModelPart> parts) {
        parts.clear();
        model.collectParts(RandomSource.create(42L), parts);
        return detectFaceTint(
                parts,
                mcDir,
                idx ->
                        mc.getBlockColors() == null
                                || mc.getBlockColors().getTintSource(state, idx) != null);
    }

    static DetectedFaceTint detectFaceTint(
            List<BlockStateModelPart> parts, Direction mcDir, IntPredicate isValidTint) {
        BakedQuad firstUntinted = null;
        BakedQuad firstTinted = null;
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(mcDir);
            if (quads.isEmpty()) {
                quads = part.getQuads(null);
            }
            for (BakedQuad q : quads) {
                if (q.materialInfo().isTinted()) {
                    if (firstTinted == null && isValidTint.test(q.materialInfo().tintIndex())) {
                        firstTinted = q;
                    }
                } else if (firstUntinted == null) {
                    firstUntinted = q;
                }
            }
        }
        if (firstTinted == null && firstUntinted == null) {
            for (Direction fallbackDir : Direction.values()) {
                if (fallbackDir == mcDir) {
                    continue;
                }
                for (BlockStateModelPart part : parts) {
                    for (BakedQuad q : part.getQuads(fallbackDir)) {
                        if (q.materialInfo().isTinted()) {
                            if (firstTinted == null
                                    && isValidTint.test(q.materialInfo().tintIndex())) {
                                firstTinted = q;
                            }
                        } else if (firstUntinted == null) {
                            firstUntinted = q;
                        }
                    }
                }
                if (firstTinted != null || firstUntinted != null) {
                    break;
                }
            }
        }
        if (firstTinted == null) {
            return DetectedFaceTint.NONE;
        }
        int idx = firstTinted.materialInfo().tintIndex();
        if (firstUntinted == null) {
            return new DetectedFaceTint(MaterialEntryLayout.TINT_GRASS, idx, null, null);
        }
        TextureAtlasSprite s = firstTinted.materialInfo().sprite();
        float[] ovUv = s != null ? new float[] {s.getU0(), s.getV0(), s.getU1(), s.getV1()} : null;
        return new DetectedFaceTint(MaterialEntryLayout.TINT_GRASS_SIDE, idx, ovUv, s);
    }

    private static ExtractedVariants tryExtractWeightedVariants(
            BlockStateModel model,
            QuadDirection dir,
            Direction mcDir,
            int tintType,
            List<BlockStateModelPart> parts) {
        if (!(model instanceof WeightedVariants weighted) || WEIGHTED_LIST_FIELD == null) {
            return ExtractedVariants.EMPTY;
        }
        try {
            Object rawList = WEIGHTED_LIST_FIELD.get(weighted);
            if (!(rawList instanceof WeightedList<?> weightedList)) {
                return ExtractedVariants.EMPTY;
            }
            List<? extends Weighted<?>> entries = weightedList.unwrap();
            if (entries == null || entries.isEmpty()) {
                return ExtractedVariants.EMPTY;
            }
            List<MaterialTable.WeightedVariantInput> result = new ArrayList<>(entries.size());
            List<TextureAtlasSprite> sprites = new ArrayList<>(entries.size());
            for (Weighted<?> entry : entries) {
                if (!(entry.value() instanceof BlockStateModel sub)) {
                    continue;
                }
                parts.clear();
                sub.collectParts(RandomSource.create(42L), parts);
                BakedQuad primary = findFirstQuad(parts, mcDir, tintType);
                VariantKey vk = buildVariantKey(sub, primary, dir);
                result.add(
                        MaterialTable.WeightedVariantInput.blockAtlas(
                                vk.u0(),
                                vk.v0(),
                                vk.u1(),
                                vk.v1(),
                                vk.uvTransform(),
                                Math.max(1, entry.weight())));
                sprites.add(extractSprite(sub, primary));
            }
            return new ExtractedVariants(List.copyOf(result), sprites);
        } catch (Throwable _) {
            return ExtractedVariants.EMPTY;
        }
    }

    private static TextureAtlasSprite extractSprite(BlockStateModel model, BakedQuad quad) {
        if (quad != null && quad.materialInfo().sprite() != null) {
            return quad.materialInfo().sprite();
        }
        return model != null && model.particleMaterial() != null
                ? model.particleMaterial().sprite()
                : null;
    }

    static BakedQuad findFirstQuad(List<BlockStateModelPart> parts, Direction mcDir, int tintType) {
        BakedQuad fallback = null;
        boolean preferUntinted = tintType == MaterialEntryLayout.TINT_GRASS_SIDE;
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(mcDir);
            if (quads.isEmpty()) {
                quads = part.getQuads(null);
            }
            for (BakedQuad q : quads) {
                if (!preferUntinted || !q.materialInfo().isTinted()) {
                    return q;
                }
                if (fallback == null) {
                    fallback = q;
                }
            }
        }
        if (fallback != null) {
            return fallback;
        }
        for (Direction fallbackDir : Direction.values()) {
            if (fallbackDir == mcDir) {
                continue;
            }
            for (BlockStateModelPart part : parts) {
                for (BakedQuad q : part.getQuads(fallbackDir)) {
                    if (!preferUntinted || !q.materialInfo().isTinted()) {
                        return q;
                    }
                    if (fallback == null) {
                        fallback = q;
                    }
                }
            }
        }
        return fallback;
    }

    private static VariantKey buildVariantKey(
            BlockStateModel model, BakedQuad quad, QuadDirection dir) {
        TextureAtlasSprite sprite = quad != null ? quad.materialInfo().sprite() : null;
        if (sprite == null && model.particleMaterial() != null) {
            sprite = model.particleMaterial().sprite();
        }
        int uvTransform = detectUvTransform(quad, dir);
        if (sprite == null) {
            return new VariantKey(0.0f, 0.0f, 1.0f, 1.0f, uvTransform);
        }
        return new VariantKey(
                sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(), uvTransform);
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
