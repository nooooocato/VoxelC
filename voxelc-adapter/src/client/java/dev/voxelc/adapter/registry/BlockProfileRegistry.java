package dev.voxelc.adapter.registry;

import dev.voxelc.core.layout.GeneralQuadLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

/**
 * Thread-safe, flat O(1) lookup table mapping {@link BlockState} instances to immutable
 * {@link BlockRenderProfile} descriptors with extensible startup-registered {@link BlockProfileRule}s.
 *
 * <p>Safe for concurrent reads/lazy population from {@code voxelc-mesher-1/2} background threads
 * and supports instant {@link #clearCache()} invalidation on resource-pack reloads ({@code F3+T}).
 */
public final class BlockProfileRegistry {

    /**
     * Custom classification rule evaluated in registration order before built-in defaults.
     * Return {@code null} to fall through to the next rule.
     */
    @FunctionalInterface
    public interface BlockProfileRule {
        BlockRenderProfile classify(BlockState state, FluidState fluid);
    }

    private final List<BlockProfileRule> customRules = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<Object, BlockRenderProfile> cache = new ConcurrentHashMap<>();

    /** Creates a fresh registry discovering {@link VoxelCRenderModule} extensions via {@link ServiceLoader}. */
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
        cache.clear();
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
        BlockRenderProfile cached = cache.get(state);
        if (cached != null) {
            return cached;
        }
        return cache.computeIfAbsent(state, _ -> evaluateRules(state));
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
        cache.clear();
    }

    /** @return number of cached profiles currently in the flat table. */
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
                    isLava ? BlockRenderProfile.StreamRoute.FLUID_LAVA : BlockRenderProfile.StreamRoute.FLUID_WATER,
                    isLava ? GeneralQuadLayout.LAYER_OPAQUE : GeneralQuadLayout.LAYER_TRANSLUCENT,
                    isLava ? BlockRenderProfile.TintChannel.NONE : BlockRenderProfile.TintChannel.WATER,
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

        int layer = fullSolid || state.canOcclude()
                ? GeneralQuadLayout.LAYER_OPAQUE
                : GeneralQuadLayout.LAYER_CUTOUT;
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

    private static boolean isLavaFluid(FluidState fluid) {
        try {
            return fluid.is(FluidTags.LAVA);
        } catch (IllegalStateException _) {
            return fluid.is(Fluids.LAVA) || fluid.is(Fluids.FLOWING_LAVA);
        }
    }
}
