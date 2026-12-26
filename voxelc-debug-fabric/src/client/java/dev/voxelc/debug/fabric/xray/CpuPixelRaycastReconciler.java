package dev.voxelc.debug.fabric.xray;

import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.debug.core.xray.GpuScreenHomographyMath;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Arbitrary top-left screen-pixel {@code (x, y)} long-range CPU raycast reconciler using {@link
 * GpuScreenHomographyMath#unprojectPixelRay} across {@link ClientLevel} blocks and entities,
 * reusing {@link CrosshairRenderInspector} for {@code ModelBlockRenderer} and material parity.
 */
public final class CpuPixelRaycastReconciler {

    /** Default long-range raycast reach in blocks (well beyond the 4.5-block crosshair reach). */
    public static final double DEFAULT_MAX_DISTANCE = 256.0;

    /** Classification of what the CPU ray through pixel {@code (x, y)} intersected. */
    public enum HitKind {
        BLOCK,
        ENTITY,
        MISS
    }

    /** Structured CPU ground-truth raycast hit at screen pixel {@code (x, y)}. */
    public record CpuRaycastHit(
            HitKind kind,
            double rayDirX,
            double rayDirY,
            double rayDirZ,
            double hitX,
            double hitY,
            double hitZ,
            double distance,
            int blockX,
            int blockY,
            int blockZ,
            int sectionX,
            int sectionY,
            int sectionZ,
            String hitFace,
            String blockStateId,
            String streamRoute,
            String renderLayer,
            int expectedMaterialId,
            String entityType,
            int entityId,
            String inspectorDetails) {
        public static CpuRaycastHit miss(double dx, double dy, double dz) {
            return new CpuRaycastHit(
                    HitKind.MISS,
                    dx,
                    dy,
                    dz,
                    0.0,
                    0.0,
                    0.0,
                    0.0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    "",
                    "",
                    "",
                    "",
                    -1,
                    "",
                    -1,
                    "CPU Raycast: MISS (sky / out of range)");
        }
    }

    private CpuPixelRaycastReconciler() {}

    /**
     * Unprojects bottom-up GPU pixel coordinate {@code (pixelX, pixelY)} ({@code pixelY = 0} at
     * viewport bottom, matching {@link GpuScreenHomographyMath#unprojectPixelRay}) using {@code
     * camRelViewProj} and performs a long-range block + entity raycast against {@code mc.level}.
     */
    public static CpuRaycastHit raycastPixel(
            Minecraft mc,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext,
            float[] camRelViewProj,
            double camWorldX,
            double camWorldY,
            double camWorldZ,
            int viewportW,
            int viewportH,
            int pixelX,
            int pixelY,
            double maxDistance) {
        Objects.requireNonNull(camRelViewProj, "camRelViewProj");
        GpuScreenHomographyMath.Ray3D ray =
                GpuScreenHomographyMath.unprojectPixelRay(
                        camRelViewProj, viewportW, viewportH, pixelX, pixelY);
        if (mc == null || mc.level == null) {
            return CpuRaycastHit.miss(ray.dirX(), ray.dirY(), ray.dirZ());
        }
        ClientLevel level = mc.level;
        double reach = maxDistance > 0.0 ? maxDistance : DEFAULT_MAX_DISTANCE;
        Vec3 start = new Vec3(camWorldX, camWorldY, camWorldZ);
        Vec3 end = start.add(ray.dirX() * reach, ray.dirY() * reach, ray.dirZ() * reach);

        BlockHitResult blockHit =
                level.clip(
                        new ClipContext(
                                start,
                                end,
                                ClipContext.Block.OUTLINE,
                                ClipContext.Fluid.ANY,
                                CollisionContext.empty()));
        double blockDistSq =
                blockHit.getType() == HitResult.Type.BLOCK
                        ? start.distanceToSqr(blockHit.getLocation())
                        : reach * reach;

        Entity cameraEntity = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
        EntityHitResult entityHit = null;
        if (cameraEntity != null) {
            AABB searchBox = new AABB(start, end).inflate(1.0);
            entityHit =
                    ProjectileUtil.getEntityHitResult(
                            cameraEntity,
                            start,
                            end,
                            searchBox,
                            e -> !e.isSpectator() && e.isPickable(),
                            blockDistSq);
        }

        if (entityHit != null && start.distanceToSqr(entityHit.getLocation()) < blockDistSq) {
            Entity entity = entityHit.getEntity();
            Vec3 loc = entityHit.getLocation();
            BlockPos bp = entity.blockPosition();
            String details =
                    crosshairInspector != null
                            ? crosshairInspector.inspectEntityAt(level, entity)
                            : "";
            return new CpuRaycastHit(
                    HitKind.ENTITY,
                    ray.dirX(),
                    ray.dirY(),
                    ray.dirZ(),
                    loc.x(),
                    loc.y(),
                    loc.z(),
                    start.distanceTo(loc),
                    bp.getX(),
                    bp.getY(),
                    bp.getZ(),
                    bp.getX() >> 4,
                    bp.getY() >> 4,
                    bp.getZ() >> 4,
                    "",
                    "",
                    "STREAM_2_DYNAMIC",
                    "DYNAMIC",
                    -1,
                    entity.getType().toShortString(),
                    entity.getId(),
                    details);
        }

        if (blockHit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            Direction face = blockHit.getDirection();
            BlockState state = level.getBlockState(pos);
            Vec3 loc = blockHit.getLocation();
            String route = "";
            String layer = "";
            int matId = -1;
            if (assetContext != null) {
                BlockRenderProfile profile = assetContext.blockProfiles().resolve(state);
                route = profile.streamRoute().name();
                layer =
                        switch (profile.renderLayer()) {
                            case 0 -> "OPAQUE";
                            case 1 -> "CUTOUT";
                            case 2 -> "TRANSLUCENT";
                            default -> String.valueOf(profile.renderLayer());
                        };
                matId =
                        assetContext
                                .blockMaterials()
                                .resolveExistingMaterialId(state, toQuadDirection(face));
            }
            String details =
                    crosshairInspector != null
                            ? crosshairInspector.inspectBlockAt(mc, level, pos, face, state)
                            : "";
            return new CpuRaycastHit(
                    HitKind.BLOCK,
                    ray.dirX(),
                    ray.dirY(),
                    ray.dirZ(),
                    loc.x(),
                    loc.y(),
                    loc.z(),
                    start.distanceTo(loc),
                    pos.getX(),
                    pos.getY(),
                    pos.getZ(),
                    pos.getX() >> 4,
                    pos.getY() >> 4,
                    pos.getZ() >> 4,
                    face.name(),
                    state.toString(),
                    route,
                    layer,
                    matId,
                    "",
                    -1,
                    details);
        }

        return CpuRaycastHit.miss(ray.dirX(), ray.dirY(), ray.dirZ());
    }

    private static QuadDirection toQuadDirection(Direction dir) {
        return switch (dir) {
            case EAST -> QuadDirection.EAST;
            case WEST -> QuadDirection.WEST;
            case UP -> QuadDirection.UP;
            case DOWN -> QuadDirection.DOWN;
            case SOUTH -> QuadDirection.SOUTH;
            case NORTH -> QuadDirection.NORTH;
        };
    }
}
