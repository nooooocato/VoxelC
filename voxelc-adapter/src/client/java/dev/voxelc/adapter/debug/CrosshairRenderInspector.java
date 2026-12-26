package dev.voxelc.adapter.debug;

import com.mojang.blaze3d.vertex.QuadInstance;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import org.joml.Vector3fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Interactive crosshair raycast render inspector triggered by {@code Shift+F10} or the Web
 * Inspector {@code GET /api/inspect/crosshair} endpoint. Captures exact Minecraft 26.3 block,
 * fluid, model quad, {@link BlockModelLighter}, {@code BlockColors}, or entity rendering
 * parameters, copies the report to the clipboard, logs it, and posts a chat confirmation.
 */
public final class CrosshairRenderInspector {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final Direction[] ALL_DIRS = Direction.values();

    private final ResourcePackAssetContext assetContext;

    public CrosshairRenderInspector(ResourcePackAssetContext assetContext) {
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
    }

    /**
     * Inspects {@code Minecraft.getInstance().hitResult}, copies the formatted report to the system
     * clipboard, logs it to {@code latest.log}, and posts a brief chat notice.
     *
     * @return formatted diagnostic report
     */
    public String inspectAndPublish() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return "[VoxelC Inspect] No active Minecraft client.";
        }
        if (!mc.isSameThread()) {
            try {
                return mc.submit(() -> inspectAndPublishOnRenderThread(mc))
                        .get(5, TimeUnit.SECONDS);
            } catch (Exception ex) {
                return "[VoxelC Inspect] Failed on render thread: " + ex.getMessage();
            }
        }
        return inspectAndPublishOnRenderThread(mc);
    }

    private String inspectAndPublishOnRenderThread(Minecraft mc) {
        if (mc.level == null) {
            return "[VoxelC Inspect] No active client level.";
        }
        HitResult hit = mc.hitResult;
        String report;
        String summary;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = mc.level.getBlockState(pos);
            report = inspectBlock(mc, mc.level, pos, blockHit.getDirection(), state);
            summary =
                    state.toString()
                            + " @ "
                            + pos.toShortString()
                            + " (face="
                            + blockHit.getDirection()
                            + ")";
        } else if (hit instanceof EntityHitResult entityHit) {
            Entity entity = entityHit.getEntity();
            report = inspectEntity(mc.level, entity);
            summary = entity.getType().toShortString() + " id=" + entity.getId();
        } else {
            report = "[VoxelC Inspect] Crosshair target: MISS (sky / out of reach).";
            summary = "MISS";
        }

        LOGGER.info("\n{}", report);
        try {
            if (mc.keyboardHandler != null) {
                mc.keyboardHandler.setClipboard(report);
            }
        } catch (Throwable _) {
            // Clipboard may be unavailable in headless or unfocused environments
        }
        try {
            if (mc.gui != null && mc.gui.chatListener() != null) {
                mc.gui
                        .chatListener()
                        .handleSystemMessage(
                                Component.literal(
                                        "[VoxelC] Shift+F10 copied render debug: " + summary),
                                false);
            }
        } catch (Throwable _) {
            // Chat HUD may be uninitialized during early client boot
        }
        return report;
    }

    /**
     * Reusable block inspection helper consumed by both {@code Shift+F10} crosshair inspection and
     * dev-only arbitrary-pixel X-ray reconciliation without duplicating {@code ModelBlockRenderer}
     * logic.
     */
    public String inspectBlockAt(
            Minecraft mc, ClientLevel level, BlockPos pos, Direction hitFace, BlockState state) {
        Objects.requireNonNull(mc, "mc");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(hitFace, "hitFace");
        Objects.requireNonNull(state, "state");
        return inspectBlock(mc, level, pos, hitFace, state);
    }

    /** Reusable entity inspection helper consumed by crosshair and pixel X-ray inspectors. */
    public String inspectEntityAt(ClientLevel level, Entity entity) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(entity, "entity");
        return inspectEntity(level, entity);
    }

    private String inspectBlock(
            Minecraft mc, ClientLevel level, BlockPos pos, Direction hitFace, BlockState state) {
        StringBuilder sb = new StringBuilder(1024);
        BlockRenderProfile profile = assetContext.blockProfiles().resolve(state);
        FluidState fluid = state.getFluidState();
        LevelLightEngine light = level.getLightEngine();
        int selfSky = light.getLayerListener(LightLayer.SKY).getLightValue(pos);
        int selfBlk = light.getLayerListener(LightLayer.BLOCK).getLightValue(pos);
        BlockPos adjPos = pos.relative(hitFace);
        int adjSky = light.getLayerListener(LightLayer.SKY).getLightValue(adjPos);
        int adjBlk = light.getLayerListener(LightLayer.BLOCK).getLightValue(adjPos);

        sb.append("=== VoxelC Crosshair Block Inspect ===\n");
        sb.append("Pos: ")
                .append(pos.toShortString())
                .append("  HitFace: ")
                .append(hitFace)
                .append('\n');
        sb.append("State: ").append(state).append('\n');
        sb.append("Fluid: ").append(fluid.isEmpty() ? "EMPTY" : fluid.toString()).append('\n');
        sb.append("Profile: route=")
                .append(profile.streamRoute())
                .append(" layer=")
                .append(profile.renderLayer())
                .append(" emissive=")
                .append(profile.emissive())
                .append(" castsAo=")
                .append(profile.castsAo())
                .append(" lightPermeable=")
                .append(profile.lightPermeable())
                .append('\n');
        sb.append(
                String.format(
                        Locale.ROOT,
                        "Vanilla: solidRender=%s canOcclude=%s isSolid=%s shadeBrightness=%.3f lightEmission=%d emissiveRendering=%s skyDarken=%d\n",
                        state.isSolidRender(),
                        state.canOcclude(),
                        state.isSolid(),
                        state.getShadeBrightness(level, pos),
                        state.getLightEmission(),
                        state.emissiveRendering(),
                        level.getSkyDarken()));
        appendVoxelCMaterialInfo(sb, state, hitFace);
        sb.append(
                String.format(
                        Locale.ROOT,
                        "Light: self(sky=%d,blk=%d) adj[%s](sky=%d,blk=%d)\n",
                        selfSky,
                        selfBlk,
                        hitFace,
                        adjSky,
                        adjBlk));

        CardinalLighting cl = level.cardinalLighting();
        if (cl != null) {
            sb.append(
                    String.format(
                            Locale.ROOT,
                            "CardinalLighting: U=%.2f D=%.2f N=%.2f S=%.2f W=%.2f E=%.2f\n",
                            cl.byFace(Direction.UP),
                            cl.byFace(Direction.DOWN),
                            cl.byFace(Direction.NORTH),
                            cl.byFace(Direction.SOUTH),
                            cl.byFace(Direction.WEST),
                            cl.byFace(Direction.EAST)));
        }

        BlockStateModelSet modelSet =
                mc.getModelManager() != null ? mc.getModelManager().getBlockStateModelSet() : null;
        BlockStateModel model = modelSet != null ? modelSet.get(state) : null;
        if (model == null) {
            sb.append("Model: null\n");
            return sb.toString();
        }

        List<BlockStateModelPart> parts = new ArrayList<>(4);
        model.collectParts(RandomSource.create(state.getSeed(pos)), parts);
        boolean aoEnabled = mc.options == null || mc.options.ambientOcclusion().get();
        boolean firstPartAo = !parts.isEmpty() && parts.getFirst().useAmbientOcclusion();
        boolean useAo = aoEnabled && state.getLightEmission() == 0 && firstPartAo;
        sb.append(
                String.format(
                        Locale.ROOT,
                        "Model: parts=%d aoEnabled=%s part0.useAo=%s -> useAo=%s\n",
                        parts.size(),
                        aoEnabled,
                        firstPartAo,
                        useAo));

        BlockModelLighter lighter = new BlockModelLighter();
        QuadInstance qi = new QuadInstance();
        int quadIndex = 0;
        for (int pIdx = 0; pIdx < parts.size(); pIdx++) {
            BlockStateModelPart part = parts.get(pIdx);
            quadIndex =
                    appendQuads(
                            sb,
                            mc,
                            level,
                            pos,
                            state,
                            lighter,
                            qi,
                            useAo,
                            pIdx,
                            "null",
                            part.getQuads(null),
                            quadIndex);
            for (Direction dir : ALL_DIRS) {
                List<BakedQuad> faceQuads = part.getQuads(dir);
                if (!faceQuads.isEmpty()) {
                    quadIndex =
                            appendQuads(
                                    sb,
                                    mc,
                                    level,
                                    pos,
                                    state,
                                    lighter,
                                    qi,
                                    useAo,
                                    pIdx,
                                    dir.name(),
                                    faceQuads,
                                    quadIndex);
                }
            }
        }
        sb.append("TotalQuads: ").append(quadIndex).append('\n');

        // Capture vanilla ModelBlockRenderer.tesselateBlock output directly for 1:1 comparison.
        if (mc.getBlockColors() != null) {
            sb.append("VanillaModelBlockRenderer (culled, exact ARGB & smooth light):\n");
            ModelBlockRenderer vanillaRenderer =
                    new ModelBlockRenderer(aoEnabled, true, mc.getBlockColors());
            int[] vIdx = {0};
            vanillaRenderer.tesselateBlock(
                    (ox, oy, oz, bq, vqi) -> {
                        int qEmit = bq.materialInfo().lightEmission();
                        sb.append(
                                String.format(
                                        Locale.ROOT,
                                        "  V%d[dir=%s] argb=[#%08X,#%08X,#%08X,#%08X] light=[%s,%s,%s,%s] "
                                                + "p0=(%.2f,%.2f,%.2f) p2=(%.2f,%.2f,%.2f)\n",
                                        vIdx[0]++,
                                        bq.direction(),
                                        vqi.getColor(0),
                                        vqi.getColor(1),
                                        vqi.getColor(2),
                                        vqi.getColor(3),
                                        fmtLight(vqi.getLightCoordsWithEmission(0, qEmit)),
                                        fmtLight(vqi.getLightCoordsWithEmission(1, qEmit)),
                                        fmtLight(vqi.getLightCoordsWithEmission(2, qEmit)),
                                        fmtLight(vqi.getLightCoordsWithEmission(3, qEmit)),
                                        bq.position(0).x(),
                                        bq.position(0).y(),
                                        bq.position(0).z(),
                                        bq.position(2).x(),
                                        bq.position(2).y(),
                                        bq.position(2).z()));
                    },
                    0f,
                    0f,
                    0f,
                    level,
                    pos,
                    state,
                    model,
                    state.getSeed(pos));
            if (vIdx[0] == 0) {
                sb.append("  (0 emitted quads)\n");
            }
        }

        // Dump immediate 6 cardinal neighbors' AO/light flags.
        sb.append("Neighbors:");
        for (Direction d : ALL_DIRS) {
            BlockPos np = pos.relative(d);
            BlockState ns = level.getBlockState(np);
            int nSky = light.getLayerListener(LightLayer.SKY).getLightValue(np);
            int nBlk = light.getLayerListener(LightLayer.BLOCK).getLightValue(np);
            sb.append(
                    String.format(
                            Locale.ROOT,
                            " %s=%s(sb=%.1f,lp=%s,em=%d,s%db%d)",
                            d.getName().substring(0, 1).toUpperCase(Locale.ROOT),
                            ns.getBlock().getDescriptionId().replace("block.minecraft.", ""),
                            ns.getShadeBrightness(level, np),
                            ns.isLightPermeable() ? "T" : "F",
                            ns.getLightEmission(),
                            nSky,
                            nBlk));
        }
        return sb.toString();
    }

    private void appendVoxelCMaterialInfo(StringBuilder sb, BlockState state, Direction hitFace) {
        BlockMaterialRegistry matReg = assetContext.blockMaterials();
        QuadDirection hitQDir = toQuadDirection(hitFace);
        int cachedId = matReg.resolveExistingMaterialId(state, hitQDir);
        int matId = cachedId >= 0 ? cachedId : matReg.resolveMaterialId(state, hitQDir);
        MaterialEntryLayout.MaterialEntry entry = matReg.entry(matId);
        if (entry != null) {
            sb.append(
                    String.format(
                            Locale.ROOT,
                            "VoxelCMaterial[hit=%s]: cachedId=%d matId=%d entries=%d ver=%d flags=0x%X "
                                    + "matEmissive=%s doubleSided=%s tintType=%d overlay=%d vars=%d..+%d\n",
                            hitFace,
                            cachedId,
                            matId,
                            matReg.entryCount(),
                            matReg.version(),
                            entry.flags(),
                            MaterialEntryLayout.isEmissive(entry.flags()),
                            MaterialEntryLayout.isDoubleSided(entry.flags()),
                            entry.tintType(),
                            entry.overlayMatId(),
                            entry.variantOffset(),
                            entry.variantCount()));
        } else {
            sb.append(
                    String.format(
                            Locale.ROOT,
                            "VoxelCMaterial[hit=%s]: cachedId=%d matId=%d entries=%d ver=%d entry=null\n",
                            hitFace,
                            cachedId,
                            matId,
                            matReg.entryCount(),
                            matReg.version()));
        }
        sb.append("VoxelCFaceMaterials:");
        for (Direction d : ALL_DIRS) {
            int fId = matReg.resolveExistingMaterialId(state, toQuadDirection(d));
            MaterialEntryLayout.MaterialEntry fe = matReg.entry(fId);
            boolean em = fe != null && MaterialEntryLayout.isEmissive(fe.flags());
            sb.append(
                    String.format(
                            Locale.ROOT,
                            " %s=%d(em=%s)",
                            d.getName().substring(0, 1).toUpperCase(Locale.ROOT),
                            fId,
                            em ? "T" : "F"));
        }
        sb.append('\n');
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

    private static int appendQuads(
            StringBuilder sb,
            Minecraft mc,
            ClientLevel level,
            BlockPos pos,
            BlockState state,
            BlockModelLighter lighter,
            QuadInstance qi,
            boolean useAo,
            int partIdx,
            String cullFace,
            List<BakedQuad> quads,
            int startIdx) {
        int idx = startIdx;
        for (BakedQuad q : quads) {
            if (useAo) {
                lighter.prepareQuadAmbientOcclusion(level, state, pos, q, qi);
            } else {
                lighter.prepareQuadFlat(level, state, pos, BlockModelLighter.CHECK_LIGHT, q, qi);
            }
            BakedQuad.MaterialInfo mi = q.materialInfo();
            int tintIdx = mi.tintIndex();
            String tintHex = "none";
            if (mi.isTinted() && mc.getBlockColors() != null) {
                BlockTintSource src = mc.getBlockColors().getTintSource(state, tintIdx);
                tintHex =
                        src != null
                                ? String.format(
                                        Locale.ROOT,
                                        "#%06X",
                                        src.colorInWorld(state, level, pos) & 0xFFFFFF)
                                : "null(white)";
            }
            int qEmit = mi.lightEmission();
            float minX = Float.POSITIVE_INFINITY;
            float minY = Float.POSITIVE_INFINITY;
            float minZ = Float.POSITIVE_INFINITY;
            float maxX = Float.NEGATIVE_INFINITY;
            float maxY = Float.NEGATIVE_INFINITY;
            float maxZ = Float.NEGATIVE_INFINITY;
            for (int c = 0; c < 4; c++) {
                Vector3fc p = q.position(c);
                minX = Math.min(minX, p.x());
                minY = Math.min(minY, p.y());
                minZ = Math.min(minZ, p.z());
                maxX = Math.max(maxX, p.x());
                maxY = Math.max(maxY, p.y());
                maxZ = Math.max(maxZ, p.z());
            }
            sb.append(
                    String.format(
                            Locale.ROOT,
                            "  Q%d[p%d cull=%s dir=%s override=%s layer=%s tint=%d(%s) emit=%d] "
                                    + "shade=[%d,%d,%d,%d] light=[%s,%s,%s,%s] box=[%.2f..%.2f,%.2f..%.2f,%.2f..%.2f]\n",
                            idx++,
                            partIdx,
                            cullFace,
                            q.direction(),
                            mi.shadeDirectionOverride(),
                            mi.layer(),
                            tintIdx,
                            tintHex,
                            qEmit,
                            qi.getColor(0) & 0xFF,
                            qi.getColor(1) & 0xFF,
                            qi.getColor(2) & 0xFF,
                            qi.getColor(3) & 0xFF,
                            fmtLight(qi.getLightCoordsWithEmission(0, qEmit)),
                            fmtLight(qi.getLightCoordsWithEmission(1, qEmit)),
                            fmtLight(qi.getLightCoordsWithEmission(2, qEmit)),
                            fmtLight(qi.getLightCoordsWithEmission(3, qEmit)),
                            minX,
                            maxX,
                            minY,
                            maxY,
                            minZ,
                            maxZ));
        }
        return idx;
    }

    private static String fmtLight(int lc) {
        int sl = Math.clamp((LightCoordsUtil.smoothSky(lc) + 8) >> 4, 0, 15);
        int bl = Math.clamp((LightCoordsUtil.smoothBlock(lc) + 8) >> 4, 0, 15);
        return "s" + sl + "b" + bl;
    }

    private static String inspectEntity(ClientLevel level, Entity entity) {
        BlockPos pos = entity.blockPosition();
        LevelLightEngine light = level.getLightEngine();
        int sky = light.getLayerListener(LightLayer.SKY).getLightValue(pos);
        int blk = light.getLayerListener(LightLayer.BLOCK).getLightValue(pos);
        AABB box = entity.getBoundingBox();
        return String.format(
                Locale.ROOT,
                "=== VoxelC Crosshair Entity Inspect ===\n"
                        + "Type: %s  Id: %d  Class: %s\n"
                        + "Pos: (%.3f, %.3f, %.3f)  BlockPos: %s\n"
                        + "AABB: [%.2f..%.2f, %.2f..%.2f, %.2f..%.2f]\n"
                        + "Light: sky=%d blk=%d  Invisible: %s  Glowing: %s",
                entity.getType().toShortString(),
                entity.getId(),
                entity.getClass().getSimpleName(),
                entity.getX(),
                entity.getY(),
                entity.getZ(),
                pos.toShortString(),
                box.minX,
                box.maxX,
                box.minY,
                box.maxY,
                box.minZ,
                box.maxZ,
                sky,
                blk,
                entity.isInvisible(),
                entity.isCurrentlyGlowing());
    }
}
