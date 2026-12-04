package dev.voxelc.adapter;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.function.ToIntFunction;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Thin Mixin anti-corruption layer holding the sole {@code static volatile} reference to the active
 * {@link VoxelCClientRuntime} so every {@code @Mixin} class delegates via 1-line forwarders.
 */
public final class ClientFrameLifecycleBridge {

    private static volatile VoxelCClientRuntime activeRuntime;

    private ClientFrameLifecycleBridge() {
    }

    /** Binds (or clears when {@code null}) the active client runtime instance. */
    public static void bind(VoxelCClientRuntime runtime) {
        activeRuntime = runtime;
    }

    /** Returns the currently bound {@link VoxelCClientRuntime}, or {@code null}. */
    public static VoxelCClientRuntime activeRuntime() {
        return activeRuntime;
    }

    public static void onBeforeLevelRender(
            LevelRenderState levelRenderState,
            CameraRenderState cameraRenderState,
            Vector4f fogColor,
            boolean renderSky
    ) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeforeLevelRender(levelRenderState, cameraRenderState, fogColor, renderSky);
        }
    }

    public static boolean isGpuSkyCloudsSuppressed() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.isGpuSkyCloudsSuppressed();
    }

    public static void onBeforeMainPassExecute() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeforeMainPassExecute();
        }
    }

    public static void onAfterFrameGraphExecute() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onAfterFrameGraphExecute();
        }
    }

    public static void onRendererClose() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            activeRuntime = null;
            rt.onRendererClose();
        }
    }

    public static void onBeginWorldRender() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeginWorldRender();
        }
    }

    public static void onEndWorldRender() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onEndWorldRender();
        }
    }

    public static Matrix4f captureLevelProjectionMatrix(Matrix4f projection) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.captureLevelProjectionMatrix(projection);
        }
        return projection;
    }

    public static Projection captureHudProjection(Projection projection) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.captureHudProjection(projection);
        }
        return projection;
    }

    public static void onBeginFirstPersonHand() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeginFirstPersonHand();
        }
    }

    public static void onEndFirstPersonHand() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onEndFirstPersonHand();
        }
    }

    public static boolean isVanillaTerrainRenderSuppressed() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.isVanillaTerrainRenderSuppressed();
    }

    public static void onChunkUnload(LevelChunk chunk) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && chunk != null) {
            rt.onChunkUnload(chunk.getPos().x(), chunk.getPos().z());
        }
    }

    public static void onWorldUnload() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onWorldUnload();
        }
    }

    public static void onClientLevelChanged(net.minecraft.client.multiplayer.ClientLevel level) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onClientLevelChanged(level);
        }
    }

    public static void appendRightF3Lines(List<String> lines, boolean left, ToIntFunction<String> fontWidth) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && !left && lines != null) {
            rt.appendRightF3Lines(lines, fontWidth);
        }
    }

    public static boolean captureParticles(
            List<QuadParticleFeatureRenderer.Submit> submits,
            List<?> groups
    ) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && rt.captureParticles(submits)) {
            if (submits != null && !submits.isEmpty()) {
                groups.add(null);
            }
            return true;
        }
        return false;
    }

    public static boolean shouldSkipParticleGroup(List<?> groups, int groupIndex) {
        return groupIndex < 0 || groupIndex >= groups.size() || groups.get(groupIndex) == null;
    }

    public static VertexConsumer tryCaptureSuppressed(FeatureRenderer<?> renderer, RenderType renderType) {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null ? rt.tryCaptureSuppressed(renderer, renderType) : null;
    }

    public static VertexConsumer wrapTeeIfActive(
            FeatureRenderer<?> renderer, RenderType renderType, VertexConsumer original) {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null ? rt.wrapTeeIfActive(renderer, renderType, original) : original;
    }

    public static void flushDynamicBatch() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.flushDynamicBatch();
        }
    }

    public static void onSectionCompile(
            SectionPos sectionPos,
            RenderSectionRegion region,
            CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt == null) {
            return;
        }
        rt.onSectionCompile(sectionPos, region);
        if (rt.isVanillaCompileShortCircuited()) {
            cir.setReturnValue(rt.compileLightweightResults(sectionPos, region));
        }
    }
}
