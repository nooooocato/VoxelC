package dev.voxelc.adapter.world;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3fc;

/**
 * Resource-pack-scoped O(1) cache detecting full-solid blocks whose active resource pack replaced
 * the standard 6-face unit cube with a custom 3D multi-element or emissive-overlay JSON model
 * (e.g., 3D crafting tables, bookshelves, note block overlays, emissive ores).
 *
 * <p>Standard full-cube blocks stay on Stream 0 greedy meshing (8B/quad); custom 3D models
 * automatically route to Stream 1 ({@code GeneralQuad}) so all 3D geometry and overlays render.
 */
public final class Custom3DModelCache {

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final float PLANE_EPS = 1e-3f;

    private final ConcurrentHashMap<BlockState, Boolean> custom3dByState =
            new ConcurrentHashMap<>();
    private final AtomicLong lookupCounter = new AtomicLong();

    /** Returns the number of runtime CHM lookups executed against this cache. */
    public long lookupCount() {
        return lookupCounter.get();
    }

    /** Clears all cached model geometry classifications on resource-pack reload. */
    public void clearCache() {
        custom3dByState.clear();
    }

    /**
     * Returns {@code true} if {@code state}'s active baked model contains non-cube 3D elements,
     * multi-quad custom overlays (other than standard 2-quad grass-side tint overlay), or per-quad
     * light emission exceeding {@code state.getLightEmission()}.
     */
    public boolean isCustom3DModel(
            BlockState state,
            BlockStateModelSet modelSet,
            RandomSource scratchRandom,
            List<BlockStateModelPart> scratchParts) {
        if (state == null || modelSet == null) {
            return false;
        }
        lookupCounter.incrementAndGet();
        Boolean cached = custom3dByState.get(state);
        if (cached != null) {
            return cached;
        }
        boolean result = inspectModel(state, modelSet, scratchRandom, scratchParts);
        custom3dByState.putIfAbsent(state, result);
        return result;
    }

    private static boolean inspectModel(
            BlockState state,
            BlockStateModelSet modelSet,
            RandomSource scratchRandom,
            List<BlockStateModelPart> scratchParts) {
        try {
            BlockStateModel model = modelSet.get(state);
            if (model == null) {
                return false;
            }
            scratchParts.clear();
            scratchRandom.setSeed(42L);
            model.collectParts(scratchRandom, scratchParts);
            if (scratchParts.isEmpty()) {
                return false;
            }
            int stateEmission = state.getLightEmission();
            int[] dirQuadCounts = new int[6];
            boolean[] dirHasTinted = new boolean[6];
            boolean[] dirHasUntinted = new boolean[6];

            for (BlockStateModelPart part : scratchParts) {
                if (!part.getQuads(null).isEmpty()) {
                    return true;
                }
                for (int d = 0; d < 6; d++) {
                    Direction dir = DIRECTIONS[d];
                    List<BakedQuad> quads = part.getQuads(dir);
                    for (BakedQuad q : quads) {
                        dirQuadCounts[d]++;
                        if (q.materialInfo().lightEmission() > stateEmission) {
                            return true;
                        }
                        if (q.materialInfo().isTinted()) {
                            dirHasTinted[d] = true;
                        } else {
                            dirHasUntinted[d] = true;
                        }
                        if (!isFullOuterUnitFace(q, dir)) {
                            return true;
                        }
                    }
                }
            }
            for (int d = 0; d < 6; d++) {
                if (dirQuadCounts[d] > 2) {
                    return true;
                }
                if (dirQuadCounts[d] == 2) {
                    boolean horizontal = DIRECTIONS[d].getAxis().isHorizontal();
                    if (!horizontal || !dirHasTinted[d] || !dirHasUntinted[d]) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Throwable _) {
            return false;
        }
    }

    private static boolean isFullOuterUnitFace(BakedQuad q, Direction dir) {
        float minX = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY;
        float minY = Float.POSITIVE_INFINITY;
        float maxY = Float.NEGATIVE_INFINITY;
        float minZ = Float.POSITIVE_INFINITY;
        float maxZ = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < 4; i++) {
            Vector3fc p = q.position(i);
            minX = Math.min(minX, p.x());
            maxX = Math.max(maxX, p.x());
            minY = Math.min(minY, p.y());
            maxY = Math.max(maxY, p.y());
            minZ = Math.min(minZ, p.z());
            maxZ = Math.max(maxZ, p.z());
        }
        return switch (dir) {
            case DOWN ->
                    near(minY, 0f) && near(maxY, 0f) && span01(minX, maxX) && span01(minZ, maxZ);
            case UP -> near(minY, 1f) && near(maxY, 1f) && span01(minX, maxX) && span01(minZ, maxZ);
            case NORTH ->
                    near(minZ, 0f) && near(maxZ, 0f) && span01(minX, maxX) && span01(minY, maxY);
            case SOUTH ->
                    near(minZ, 1f) && near(maxZ, 1f) && span01(minX, maxX) && span01(minY, maxY);
            case WEST ->
                    near(minX, 0f) && near(maxX, 0f) && span01(minY, maxY) && span01(minZ, maxZ);
            case EAST ->
                    near(minX, 1f) && near(maxX, 1f) && span01(minY, maxY) && span01(minZ, maxZ);
        };
    }

    private static boolean span01(float min, float max) {
        return near(min, 0f) && near(max, 1f);
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) <= PLANE_EPS;
    }
}
