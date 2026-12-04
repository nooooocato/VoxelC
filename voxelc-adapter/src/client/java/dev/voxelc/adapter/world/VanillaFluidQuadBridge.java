package dev.voxelc.adapter.world;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * Bridges Minecraft 26.3's native {@link FluidRenderer} into VoxelC Stream 1 {@link GeneralQuadLayout.GeneralQuad}
 * primitives so vanilla water, lava, and arbitrary modded fluids render with 100% vanilla fidelity
 * (sprites, tints, flow UVs, face occlusion, lighting, and layer routing) with zero fluid-type hardcoding.
 */
final class VanillaFluidQuadBridge implements FluidRenderer.Output, VertexConsumer {

    private static final float SPLIT_EPSILON = 1e-4f;

    private FluidStateModelSet cachedModelSet;
    private FluidRenderer cachedRenderer;

    private final float[] vx = new float[4];
    private final float[] vy = new float[4];
    private final float[] vz = new float[4];
    private final float[] vu = new float[4];
    private final float[] vv = new float[4];
    private final int[] vColor = new int[4];
    private final int[] vLight = new int[4];
    private int vertexCount;

    private int activeLayer = GeneralQuadLayout.LAYER_TRANSLUCENT;
    private List<GeneralQuadLayout.GeneralQuad> targetOut;
    private List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> targetSidecars;
    private int targetMaxQuads;
    private CompiledLodTable activeLodTable = MicroLodGsonLoader.shared().activeTable();
    private String activeBlockId = "";
    private Set<String> activeBlockTags = Set.of();

    /**
     * Tesselates {@code fluidState} at {@code pos} using Minecraft's {@link FluidRenderer}.
     *
     * @return {@code true} if handled by the native fluid renderer, {@code false} if unavailable
     */
    boolean extractFluidQuads(
            RenderSectionRegion region,
            BlockPos pos,
            BlockState blockState,
            FluidState fluidState,
            CompiledLodTable lodTable,
            String blockId,
            Set<String> blockTags,
            List<GeneralQuadLayout.GeneralQuad> out,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> outSidecars,
            int maxQuads
    ) {
        FluidRenderer renderer = resolveFluidRenderer();
        if (renderer == null) {
            return false;
        }
        this.targetOut = out;
        this.targetSidecars = outSidecars;
        this.targetMaxQuads = maxQuads;
        this.activeLodTable = lodTable != null ? lodTable : MicroLodGsonLoader.shared().activeTable();
        this.activeBlockId = blockId != null ? blockId : "";
        this.activeBlockTags = blockTags != null ? blockTags : Set.of();
        this.vertexCount = 0;
        try {
            renderer.tesselate(region, pos, this, blockState, fluidState);
        } finally {
            this.vertexCount = 0;
            this.targetOut = null;
            this.targetSidecars = null;
        }
        return true;
    }

    private FluidRenderer resolveFluidRenderer() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getModelManager() == null) {
            return null;
        }
        FluidStateModelSet modelSet = mc.getModelManager().getFluidStateModelSet();
        if (modelSet == null) {
            return null;
        }
        if (cachedRenderer == null || cachedModelSet != modelSet) {
            cachedModelSet = modelSet;
            cachedRenderer = new FluidRenderer(modelSet);
        }
        return cachedRenderer;
    }

    @Override
    public VertexConsumer getBuilder(ChunkSectionLayer layer) {
        this.vertexCount = 0;
        if (layer == null) {
            this.activeLayer = GeneralQuadLayout.LAYER_TRANSLUCENT;
        } else {
            this.activeLayer = switch (layer) {
                case SOLID -> GeneralQuadLayout.LAYER_OPAQUE;
                case CUTOUT -> GeneralQuadLayout.LAYER_CUTOUT;
                case TRANSLUCENT -> GeneralQuadLayout.LAYER_TRANSLUCENT;
            };
        }
        return this;
    }

    @Override
    public void addVertex(
            float x, float y, float z,
            int colorArgb,
            float u, float v,
            int overlay,
            int packedLight,
            float nx, float ny, float nz
    ) {
        int i = vertexCount;
        vx[i] = x;
        vy[i] = y;
        vz[i] = z;
        vu[i] = u;
        vv[i] = v;
        vColor[i] = colorArgb;
        vLight[i] = packedLight;
        vertexCount = i + 1;
        if (vertexCount == 4) {
            vertexCount = 0;
            flushQuad();
        }
    }

    private void flushQuad() {
        if (targetOut == null || targetOut.size() >= targetMaxQuads) {
            return;
        }

        // Convert MC ARGB (already scaled by CardinalLighting.byFace) into little-endian RGBA8.
        int argb = vColor[0];
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        int packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;

        int lightWord = pack4CornerLights(vLight[0], vLight[1], vLight[2], vLight[3]);
        // Non-emissive fluids (e.g. water) route to the GPU 3x3 Quadratic B-Spline LightGrid
        // smoother instead of FluidRenderer's flat per-cell light, eliminating water light seams.
        // Emissive fluids (e.g. lava, block light == 15) keep full-bright baked vertex light.
        boolean isEmissiveFluid = ((vLight[0] >>> 4) & 0xF) >= 15;
        boolean useSmoothGrid = !isEmissiveFluid;
        int shadeWord = isEmissiveFluid ? 0xFFFFFFFF : 0;
        int quadLightWord = isEmissiveFluid ? lightWord : 0;

        float euX = vx[1] - vx[0];
        float euY = vy[1] - vy[0];
        float euZ = vz[1] - vz[0];
        float evX = vx[3] - vx[0];
        float evY = vy[3] - vy[0];
        float evZ = vz[3] - vz[0];

        int packedLightOct = encodeOct16Normal(
                euY * evZ - euZ * evY,
                euZ * evX - euX * evZ,
                euX * evY - euY * evX);
        if (activeLayer == GeneralQuadLayout.LAYER_TRANSLUCENT && ((packedColor >>> 24) & 0xFF) != 0) {
            packedLightOct |= GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG;
        }

        boolean nonPlanar = Math.abs((vx[0] + vx[2]) - (vx[1] + vx[3])) > SPLIT_EPSILON
                || Math.abs((vy[0] + vy[2]) - (vy[1] + vy[3])) > SPLIT_EPSILON
                || Math.abs((vz[0] + vz[2]) - (vz[1] + vz[3])) > SPLIT_EPSILON;
        boolean nonAffineUv = Math.abs((vu[0] + vu[2]) - (vu[1] + vu[3])) > SPLIT_EPSILON
                || Math.abs((vv[0] + vv[2]) - (vv[1] + vv[3])) > SPLIT_EPSILON;

        int fluidLodSlot = activeLayer == GeneralQuadLayout.LAYER_TRANSLUCENT
                ? activeLodTable.resolveSlot(new CompiledLodTable.MatchInput(
                        activeBlockId, activeBlockTags, ModelPrototype.FLUID_TRANSLUCENT,
                        "TRANSLUCENT", false, false, 0))
                : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        boolean solidifyPreblend = activeLodTable.isSolidifyPreblend(fluidLodSlot);
        boolean hasSidecar = fluidLodSlot != GeneralQuadLayout.CUTOUT_LOD_PROTECTED || solidifyPreblend;
        int lodMeta = hasSidecar
                ? StaticGeneralLodSidecarLayout.packLodMeta(
                        fluidLodSlot, 0, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, 0, false, solidifyPreblend, true)
                : 0;
        if (!nonPlanar && !nonAffineUv) {
            int meta = GeneralQuadLayout.packMeta(
                    activeLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, false, false, useSmoothGrid,
                    true, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, isEmissiveFluid, false, hasSidecar, 0);
            emitFluidQuad(new GeneralQuadLayout.GeneralQuad(
                    vx[0], vy[0], vz[0], meta,
                    euX, euY, euZ, packedColor,
                    evX, evY, evZ, packedLightOct,
                    vu[0], vv[0],
                    vu[1] - vu[0], vv[1] - vv[0],
                    vu[3] - vu[0], vv[3] - vv[0],
                    shadeWord, quadLightWord), lodMeta);
            return;
        }

        int triMeta = GeneralQuadLayout.packMeta(
                activeLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, false, false, useSmoothGrid,
                true, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, isEmissiveFluid, true, hasSidecar, 0);
        // Triangle 1: (v0, v1, v2)
        emitFluidQuad(new GeneralQuadLayout.GeneralQuad(
                vx[0], vy[0], vz[0], triMeta,
                vx[1] - vx[0], vy[1] - vy[0], vz[1] - vz[0], packedColor,
                vx[2] - vx[0], vy[2] - vy[0], vz[2] - vz[0], packedLightOct,
                vu[0], vv[0],
                vu[1] - vu[0], vv[1] - vv[0],
                vu[2] - vu[0], vv[2] - vv[0],
                shadeWord, isEmissiveFluid ? packTriLights(vLight[0], vLight[1], vLight[2]) : 0), lodMeta);
        if (targetOut.size() < targetMaxQuads) {
            // Triangle 2: (v0, v2, v3)
            emitFluidQuad(new GeneralQuadLayout.GeneralQuad(
                    vx[0], vy[0], vz[0], triMeta,
                    vx[2] - vx[0], vy[2] - vy[0], vz[2] - vz[0], packedColor,
                    vx[3] - vx[0], vy[3] - vy[0], vz[3] - vz[0], packedLightOct,
                    vu[0], vv[0],
                    vu[2] - vu[0], vv[2] - vv[0],
                    vu[3] - vu[0], vv[3] - vv[0],
                    shadeWord, isEmissiveFluid ? packTriLights(vLight[0], vLight[2], vLight[3]) : 0), lodMeta);
        }
    }

    private void emitFluidQuad(GeneralQuadLayout.GeneralQuad quad, int lodMeta) {
        targetOut.add(quad);
        if (targetSidecars != null) {
            targetSidecars.add(lodMeta != 0
                    ? new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(lodMeta, 0)
                    : StaticGeneralLodSidecarLayout.EMPTY);
        }
    }

    private static int packLightByte(int mcLightCoords) {
        int blk = (mcLightCoords >>> 4) & 0xF;
        int sky = (mcLightCoords >>> 20) & 0xF;
        return (sky << 4) | blk;
    }

    private static int pack4CornerLights(int l0, int l1, int l2, int l3) {
        return packLightByte(l0)
                | (packLightByte(l1) << 8)
                | (packLightByte(l2) << 16)
                | (packLightByte(l3) << 24);
    }

    private static int packTriLights(int l0, int l1, int l2) {
        int b2 = packLightByte(l2);
        return packLightByte(l0) | (packLightByte(l1) << 8) | (b2 << 16) | (b2 << 24);
    }

    private static int encodeOct16Normal(float nx, float ny, float nz) {
        float l1 = Math.abs(nx) + Math.abs(ny) + Math.abs(nz);
        if (l1 < 1e-6f) {
            return GeneralQuadLayout.packCutoutMaskAndOct16(0, 128, 128);
        }
        float ox = nx / l1;
        float oy = ny / l1;
        if (nz < 0.0f) {
            float tx = (1.0f - Math.abs(oy)) * (ox >= 0.0f ? 1.0f : -1.0f);
            float ty = (1.0f - Math.abs(ox)) * (oy >= 0.0f ? 1.0f : -1.0f);
            ox = tx;
            oy = ty;
        }
        int octX = Math.max(0, Math.min(255, Math.round((ox * 0.5f + 0.5f) * 255.0f)));
        int octY = Math.max(0, Math.min(255, Math.round((oy * 0.5f + 0.5f) * 255.0f)));
        return GeneralQuadLayout.packCutoutMaskAndOct16(0, octX, octY);
    }

    // --- Unused VertexConsumer builder methods (FluidRenderer only calls 11-arg addVertex) ---

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        return this;
    }

    @Override
    public VertexConsumer setColor(int r, int g, int b, int a) {
        return this;
    }

    @Override
    public VertexConsumer setColor(int argb) {
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        return this;
    }

    @Override
    public VertexConsumer setNormal(float nx, float ny, float nz) {
        return this;
    }

    @Override
    public VertexConsumer setLineWidth(float width) {
        return this;
    }
}
