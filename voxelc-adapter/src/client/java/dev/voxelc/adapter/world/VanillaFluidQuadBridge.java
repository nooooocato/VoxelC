package dev.voxelc.adapter.world;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.Oct16NormalCodec;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.Stream1QuadList;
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

    private final float[] pvx = new float[4];
    private final float[] pvy = new float[4];
    private final float[] pvz = new float[4];
    private final float[] pvu = new float[4];
    private final float[] pvv = new float[4];
    private final int[] pvColor = new int[4];
    private final int[] pvLight = new int[4];
    private int pendingLayer;
    private boolean pendingEmissive;
    private boolean hasPendingQuad;

    private int activeLayer = GeneralQuadLayout.LAYER_TRANSLUCENT;
    private boolean activeBlockEmissive;
    private Stream1QuadList.Builder targetOut;
    private int targetMaxQuads;
    private CompiledLodTable activeLodTable = MicroLodGsonLoader.shared().activeTable();
    private String activeBlockId = "";
    private Set<String> activeBlockTags = Set.of();

    /** Returns whether a fluid block itself emits light (preventing torch-lit water false positives). */
    static boolean isFluidBlockEmissive(int lightEmission) {
        return lightEmission > 0;
    }

    /** Configures test-only fluid quad capture into {@code out} with explicit block light emission. */
    void beginTestCapture(Stream1QuadList.Builder out, int maxQuads, int lightEmission) {
        this.targetOut = out;
        this.targetMaxQuads = maxQuads;
        this.activeBlockEmissive = isFluidBlockEmissive(lightEmission);
        this.activeLodTable = MicroLodGsonLoader.shared().activeTable();
        this.activeBlockId = "minecraft:water";
        this.activeBlockTags = Set.of("#minecraft:water");
        this.activeLayer = GeneralQuadLayout.LAYER_TRANSLUCENT;
        this.vertexCount = 0;
        this.hasPendingQuad = false;
    }

    /** Flushes any buffered pending quad cleanly at the end of test capture. */
    void finishTestCapture() {
        flushPendingQuad(false);
        this.vertexCount = 0;
        this.targetOut = null;
        this.activeBlockEmissive = false;
    }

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
            Stream1QuadList.Builder out,
            int maxQuads
    ) {
        FluidRenderer renderer = resolveFluidRenderer();
        if (renderer == null) {
            return false;
        }
        this.targetOut = out;
        this.targetMaxQuads = maxQuads;
        this.activeBlockEmissive = isFluidBlockEmissive(blockState != null ? blockState.getLightEmission() : 0);
        this.activeLodTable = lodTable != null ? lodTable : MicroLodGsonLoader.shared().activeTable();
        this.activeBlockId = blockId != null ? blockId : "";
        this.activeBlockTags = blockTags != null ? blockTags : Set.of();
        this.vertexCount = 0;
        this.vertexCount = 0;
        this.hasPendingQuad = false;
        try {
            renderer.tesselate(region, pos, this, blockState, fluidState);
        } finally {
            flushPendingQuad(false);
            this.vertexCount = 0;
            this.targetOut = null;
            this.activeBlockEmissive = false;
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
        flushPendingQuad(false);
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
        if (hasPendingQuad) {
            if (isReversedPendingMatch()) {
                flushPendingQuad(true);
                return;
            }
            flushPendingQuad(false);
        }
        System.arraycopy(vx, 0, pvx, 0, 4);
        System.arraycopy(vy, 0, pvy, 0, 4);
        System.arraycopy(vz, 0, pvz, 0, 4);
        System.arraycopy(vu, 0, pvu, 0, 4);
        System.arraycopy(vv, 0, pvv, 0, 4);
        System.arraycopy(vColor, 0, pvColor, 0, 4);
        System.arraycopy(vLight, 0, pvLight, 0, 4);
        this.pendingLayer = this.activeLayer;
        this.pendingEmissive = this.activeBlockEmissive;
        this.hasPendingQuad = true;
    }

    private boolean isReversedPendingMatch() {
        if (pendingLayer != activeLayer || pendingEmissive != activeBlockEmissive) {
            return false;
        }
        final float eps = 1.0e-4f;
        for (int rot = 0; rot < 4; rot++) {
            boolean allMatch = true;
            for (int i = 0; i < 4; i++) {
                int j = (rot - i) & 3;
                if (Math.abs(vx[i] - pvx[j]) > eps
                        || Math.abs(vy[i] - pvy[j]) > eps
                        || Math.abs(vz[i] - pvz[j]) > eps) {
                    allMatch = false;
                    break;
                }
            }
            if (allMatch) {
                return true;
            }
        }
        return false;
    }

    private void flushPendingQuad(boolean doubleSided) {
        if (!hasPendingQuad) {
            return;
        }
        hasPendingQuad = false;
        if (targetOut == null || targetOut.size() >= targetMaxQuads) {
            return;
        }

        // Convert MC ARGB (already scaled by CardinalLighting.byFace) into little-endian RGBA8.
        int argb = pvColor[0];
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        int packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;

        int lightWord = pack4CornerLights(pvLight[0], pvLight[1], pvLight[2], pvLight[3]);
        // Non-emissive fluids (e.g. water even next to torches/lava) use the GPU LightGrid smoother
        // so water light seams disappear and flat surfaces stay eligible for FluidQuadGreedyMerger.
        boolean isEmissiveFluid = pendingEmissive;
        boolean useSmoothGrid = !isEmissiveFluid;
        int shadeWord = isEmissiveFluid ? 0xFFFFFFFF : 0;
        int quadLightWord = isEmissiveFluid ? lightWord : 0;

        float euX = pvx[1] - pvx[0];
        float euY = pvy[1] - pvy[0];
        float euZ = pvz[1] - pvz[0];
        float evX = pvx[3] - pvx[0];
        float evY = pvy[3] - pvy[0];
        float evZ = pvz[3] - pvz[0];

        int oct16 = Oct16NormalCodec.encodeOct16FromEdges(euX, euY, euZ, evX, evY, evZ);
        int packedLightOct = GeneralQuadLayout.packCutoutMaskAndOct16(
                0, Oct16NormalCodec.octX(oct16), Oct16NormalCodec.octY(oct16));
        if (pendingLayer == GeneralQuadLayout.LAYER_TRANSLUCENT && ((packedColor >>> 24) & 0xFF) != 0) {
            packedLightOct |= GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG;
        }

        boolean nonPlanar = Math.abs((pvx[0] + pvx[2]) - (pvx[1] + pvx[3])) > SPLIT_EPSILON
                || Math.abs((pvy[0] + pvy[2]) - (pvy[1] + pvy[3])) > SPLIT_EPSILON
                || Math.abs((pvz[0] + pvz[2]) - (pvz[1] + pvz[3])) > SPLIT_EPSILON;
        boolean nonAffineUv = Math.abs((pvu[0] + pvu[2]) - (pvu[1] + pvu[3])) > SPLIT_EPSILON
                || Math.abs((pvv[0] + pvv[2]) - (pvv[1] + pvv[3])) > SPLIT_EPSILON;

        int fluidLodSlot = pendingLayer == GeneralQuadLayout.LAYER_TRANSLUCENT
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
                    pendingLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, doubleSided, false, useSmoothGrid,
                    true, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, isEmissiveFluid, false, hasSidecar, 0);
            emitFluidQuad(new GeneralQuadLayout.GeneralQuad(
                    pvx[0], pvy[0], pvz[0], meta,
                    euX, euY, euZ, packedColor,
                    evX, evY, evZ, packedLightOct,
                    pvu[0], pvv[0],
                    pvu[1] - pvu[0], pvv[1] - pvv[0],
                    pvu[3] - pvu[0], pvv[3] - pvv[0],
                    shadeWord, quadLightWord), lodMeta);
            return;
        }

        int triMeta = GeneralQuadLayout.packMeta(
                pendingLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, doubleSided, false, useSmoothGrid,
                true, GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, isEmissiveFluid, true, hasSidecar, 0);
        // Triangle 1: (v0, v1, v2)
        emitFluidQuad(new GeneralQuadLayout.GeneralQuad(
                pvx[0], pvy[0], pvz[0], triMeta,
                pvx[1] - pvx[0], pvy[1] - pvy[0], pvz[1] - pvz[0], packedColor,
                pvx[2] - pvx[0], pvy[2] - pvy[0], pvz[2] - pvz[0], packedLightOct,
                pvu[0], pvv[0],
                pvu[1] - pvu[0], pvv[1] - pvv[0],
                pvu[2] - pvu[0], pvv[2] - pvv[0],
                shadeWord, isEmissiveFluid ? packTriLights(pvLight[0], pvLight[1], pvLight[2]) : 0), lodMeta);
        if (targetOut.size() < targetMaxQuads) {
            // Triangle 2: (v0, v2, v3)
            emitFluidQuad(new GeneralQuadLayout.GeneralQuad(
                    pvx[0], pvy[0], pvz[0], triMeta,
                    pvx[2] - pvx[0], pvy[2] - pvy[0], pvz[2] - pvz[0], packedColor,
                    pvx[3] - pvx[0], pvy[3] - pvy[0], pvz[3] - pvz[0], packedLightOct,
                    pvu[0], pvv[0],
                    pvu[2] - pvu[0], pvv[2] - pvv[0],
                    pvu[3] - pvu[0], pvv[3] - pvv[0],
                    shadeWord, isEmissiveFluid ? packTriLights(pvLight[0], pvLight[2], pvLight[3]) : 0), lodMeta);
        }
    }

    private void emitFluidQuad(GeneralQuadLayout.GeneralQuad quad, int lodMeta) {
        targetOut.add(
                quad,
                lodMeta != 0
                        ? new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(lodMeta, 0)
                        : StaticGeneralLodSidecarLayout.EMPTY);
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
