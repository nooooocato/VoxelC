package dev.voxelc.adapter.registry;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

/**
 * Thread-safe, flat O(1) lookup table mapping {@link BlockState} instances to immutable {@link
 * BlockRenderProfile} descriptors with extensible startup-registered {@link BlockProfileRule}s.
 *
 * <p>Safe for concurrent reads/lazy population from {@code voxelc-mesher-1/2} background threads
 * and supports instant {@link #clearCache()} invalidation on resource-pack reloads ({@code F3+T}).
 */
public final class BlockProfileRegistry {

    /**
     * Custom classification rule evaluated in registration order before built-in defaults. Return
     * {@code null} to fall through to the next rule.
     */
    @FunctionalInterface
    public interface BlockProfileRule {
        BlockRenderProfile classify(BlockState state, FluidState fluid);
    }

    private final List<BlockProfileRule> customRules = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<Object, BlockRenderProfile> cache = new ConcurrentHashMap<>();
    private final Object fastTableWriteLock = new Object();
    private volatile IdentityProfileTable fastTable = IdentityProfileTable.EMPTY;

    /**
     * Wait-free open-addressed identity hash table ({@code ==} key equality, {@code <= 50%} load)
     * using acquire/release publication for O(1) lookups and O(1) amortized in-place inserts
     * (resizing only on 2× capacity growth rather than copying on every miss).
     */
    static final class IdentityProfileTable {
        private static final VarHandle KEYS_VH =
                MethodHandles.arrayElementVarHandle(Object[].class);
        static final IdentityProfileTable EMPTY =
                new IdentityProfileTable(new Object[16], new BlockRenderProfile[16], 0);

        private final Object[] keys;
        private final BlockRenderProfile[] values;
        private final int mask;
        private int size;

        private IdentityProfileTable(Object[] keys, BlockRenderProfile[] values, int size) {
            this.keys = keys;
            this.values = values;
            this.mask = keys.length - 1;
            this.size = size;
        }

        private static int smear(int h) {
            int x = h * 0x9E3779B9;
            return x ^ (x >>> 16);
        }

        BlockRenderProfile get(Object key) {
            Object[] ks = this.keys;
            int m = this.mask;
            int idx = smear(System.identityHashCode(key)) & m;
            while (true) {
                Object k = KEYS_VH.getAcquire(ks, idx);
                if (k == key) {
                    return this.values[idx];
                }
                if (k == null) {
                    return null;
                }
                idx = (idx + 1) & m;
            }
        }

        IdentityProfileTable with(Object key, BlockRenderProfile value) {
            if (get(key) != null) {
                return this;
            }
            int nextSize = this.size + 1;
            int cap = this.keys.length;
            if (this != EMPTY && (nextSize << 1) < cap) {
                int idx = smear(System.identityHashCode(key)) & this.mask;
                while (this.keys[idx] != null) {
                    idx = (idx + 1) & this.mask;
                }
                this.values[idx] = value;
                KEYS_VH.setRelease(this.keys, idx, key);
                this.size = nextSize;
                return this;
            }
            if ((nextSize << 1) >= cap) {
                cap <<= 1;
            }
            Object[] nextKeys = new Object[cap];
            BlockRenderProfile[] nextVals = new BlockRenderProfile[cap];
            int nextMask = cap - 1;
            for (int i = 0; i < this.keys.length; i++) {
                Object k = this.keys[i];
                if (k != null) {
                    insertInto(nextKeys, nextVals, nextMask, k, this.values[i]);
                }
            }
            insertInto(nextKeys, nextVals, nextMask, key, value);
            return new IdentityProfileTable(nextKeys, nextVals, nextSize);
        }

        private static void insertInto(
                Object[] keys,
                BlockRenderProfile[] values,
                int mask,
                Object key,
                BlockRenderProfile value) {
            int idx = smear(System.identityHashCode(key)) & mask;
            while (keys[idx] != null) {
                idx = (idx + 1) & mask;
            }
            values[idx] = value;
            keys[idx] = key;
        }

        int size() {
            return size;
        }
    }

    /**
     * Creates a fresh registry discovering {@link VoxelCRenderModule} extensions via {@link
     * ServiceLoader}.
     */
    public static BlockProfileRegistry createWithServiceLoader() {
        List<VoxelCRenderModule> discovered = new ArrayList<>();
        ServiceLoader.load(VoxelCRenderModule.class, BlockProfileRegistry.class.getClassLoader())
                .forEach(discovered::add);
        return create(discovered);
    }

    /** Creates a fresh registry applying explicit startup {@link VoxelCRenderModule} extensions. */
    public static BlockProfileRegistry create(List<VoxelCRenderModule> modules) {
        Objects.requireNonNull(modules, "modules");
        BlockProfileRegistry registry = new BlockProfileRegistry();
        for (VoxelCRenderModule module : modules) {
            if (module != null) {
                module.registerBlockRules(registry);
            }
        }
        return registry;
    }

    /** Registers a custom block classification rule (evaluated before built-in defaults). */
    public void registerRule(BlockProfileRule rule) {
        customRules.add(Objects.requireNonNull(rule, "rule"));
        clearCache();
    }

    /**
     * Resolves or lazily computes the {@link BlockRenderProfile} for {@code state}.
     *
     * @param state Minecraft block state (may be {@code null})
     * @return immutable {@link BlockRenderProfile}
     */
    public BlockRenderProfile resolve(BlockState state) {
        if (state == null || state.isAir()) {
            return BlockRenderProfile.AIR;
        }
        BlockRenderProfile cached = fastTable.get(state);
        if (cached != null) {
            return cached;
        }
        return resolveSlow(state);
    }

    private BlockRenderProfile resolveSlow(BlockState state) {
        synchronized (fastTableWriteLock) {
            BlockRenderProfile hit = fastTable.get(state);
            if (hit != null) {
                return hit;
            }
            BlockRenderProfile computed = cache.computeIfAbsent(state, _ -> evaluateRules(state));
            fastTable = fastTable.with(state, computed);
            return computed;
        }
    }

    /**
     * Generic flat-cache lookup helper supporting headless unit tests without Minecraft registries.
     */
    public BlockRenderProfile resolveOrCompute(Object key, Supplier<BlockRenderProfile> supplier) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(supplier, "supplier");
        return cache.computeIfAbsent(key, _ -> Objects.requireNonNull(supplier.get(), "profile"));
    }

    /** Clears all cached profiles (e.g., on resource-pack or datapack reload). */
    public void clearCache() {
        synchronized (fastTableWriteLock) {
            cache.clear();
            fastTable = IdentityProfileTable.EMPTY;
        }
    }

    /**
     * @return number of cached profiles currently in the flat table.
     */
    public int cachedCount() {
        return cache.size();
    }

    private BlockRenderProfile evaluateRules(BlockState state) {
        FluidState fluid = state.getFluidState();
        for (BlockProfileRule rule : customRules) {
            BlockRenderProfile profile = rule.classify(state, fluid);
            if (profile != null) {
                return profile;
            }
        }
        return defaultClassify(state, fluid);
    }

    private static BlockRenderProfile defaultClassify(BlockState state, FluidState fluid) {
        boolean emissive = state.getLightEmission() >= 15 || state.is(Blocks.MAGMA_BLOCK);
        boolean lightPermeable = state.isLightPermeable();
        if (!fluid.isEmpty()) {
            boolean isLava = isLavaFluid(fluid);
            return new BlockRenderProfile(
                    isLava
                            ? BlockRenderProfile.StreamRoute.FLUID_LAVA
                            : BlockRenderProfile.StreamRoute.FLUID_WATER,
                    isLava ? GeneralQuadLayout.LAYER_OPAQUE : GeneralQuadLayout.LAYER_TRANSLUCENT,
                    isLava
                            ? BlockRenderProfile.TintChannel.NONE
                            : BlockRenderProfile.TintChannel.WATER,
                    isLava || emissive,
                    false,
                    lightPermeable,
                    state.getRenderShape() == RenderShape.MODEL);
        }

        boolean hasBe = state.hasBlockEntity();
        RenderShape shape = state.getRenderShape();
        boolean fullSolid = !hasBe && shape == RenderShape.MODEL && state.isSolidRender();
        BlockRenderProfile.StreamRoute route;
        if (hasBe) {
            route = BlockRenderProfile.StreamRoute.BLOCK_ENTITY;
        } else if (fullSolid) {
            route = BlockRenderProfile.StreamRoute.STREAM0_SOLID;
        } else if (shape == RenderShape.MODEL) {
            route = BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL;
        } else {
            route = BlockRenderProfile.StreamRoute.AIR;
        }

        int layer =
                fullSolid || state.canOcclude()
                        ? GeneralQuadLayout.LAYER_OPAQUE
                        : (isTranslucentBlock(state)
                                ? GeneralQuadLayout.LAYER_TRANSLUCENT
                                : GeneralQuadLayout.LAYER_CUTOUT);
        return new BlockRenderProfile(
                route,
                layer,
                BlockRenderProfile.TintChannel.NONE,
                emissive,
                fullSolid,
                lightPermeable,
                !fullSolid && shape == RenderShape.MODEL,
                -1);
    }

    private static boolean isTranslucentBlock(BlockState state) {
        Block block = state.getBlock();
        return block instanceof IceBlock
                || block instanceof SlimeBlock
                || block instanceof HoneyBlock
                || block instanceof StainedGlassBlock
                || block instanceof StainedGlassPaneBlock
                || block instanceof TintedGlassBlock
                || block instanceof NetherPortalBlock;
    }

    private static boolean isLavaFluid(FluidState fluid) {
        try {
            return fluid.is(FluidTags.LAVA);
        } catch (IllegalStateException _) {
            return fluid.is(Fluids.LAVA) || fluid.is(Fluids.FLOWING_LAVA);
        }
    }
}
