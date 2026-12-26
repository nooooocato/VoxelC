package dev.voxelc.adapter;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.function.ToIntFunction;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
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

    private ClientFrameLifecycleBridge() {}

    /** Binds (or clears when {@code null}) the active client runtime instance. */
    public static void bind(VoxelCClientRuntime runtime) {
        activeRuntime = runtime;
    }

    /** Returns the currently bound {@link VoxelCClientRuntime}, or {@code null}. */
    public static VoxelCClientRuntime activeRuntime() {
        return activeRuntime;
    }

    /** Forwards {@code LevelRenderer.render} pre-pass camera/sky/world-3D capture setup. */
    public static void onBeforeLevelRender(
            LevelRenderState levelRenderState,
            CameraRenderState cameraRenderState,
            Vector4f fogColor,
            boolean renderSky) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeforeLevelRender(levelRenderState, cameraRenderState, fogColor, renderSky);
        }
    }

    /** Returns whether VoxelC GPU sky/cloud rendering currently suppresses Vanilla sky passes. */
    public static boolean isGpuSkyCloudsSuppressed() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.isGpuSkyCloudsSuppressed();
    }

    /**
     * Returns whether Vanilla cloud draws should be suppressed (shaded GPU sky or active Debug
     * View).
     */
    public static boolean isVanillaCloudsSuppressed() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.isVanillaCloudsSuppressed();
    }

    /**
     * Executes VoxelC terrain/compute dispatch right before Vanilla's main render pass when not in
     * Diff mode.
     */
    public static void onBeforeMainPassExecute() {
        onBeforeMainPassExecute(null);
    }

    /**
     * Executes VoxelC terrain/compute dispatch with optional Vanilla solid prepass before Vanilla's
     * main pass.
     */
    public static void onBeforeMainPassExecute(
            FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeforeMainPassExecute(preparedFrame);
        }
    }

    /**
     * Returns and clears whether Vanilla {@code executeSolid} already ran in VoxelC's prepass this
     * frame.
     */
    public static boolean consumeVanillaSolidPrepassed() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.consumeVanillaSolidPrepassed();
    }

    /**
     * Executes VoxelC compute dispatch after Vanilla framegraph completion during {@code F10} Diff
     * View.
     */
    public static void onAfterFrameGraphExecute() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onAfterFrameGraphExecute();
        }
    }

    /**
     * Unbinds the active runtime and tears down GPU resources when {@code LevelRenderer} closes.
     */
    public static void onRendererClose() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            activeRuntime = null;
            rt.onRendererClose();
        }
    }

    /** Forwards entry into {@code GameRenderer.renderLevel}. */
    public static void onBeginWorldRender() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeginWorldRender();
        }
    }

    /** Ensures fail-safe teardown of any active Stream 2 dynamic capture at world-render exit. */
    public static void onEndWorldRender() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onEndWorldRender();
        }
    }

    /**
     * Captures and returns the active level projection matrix without allocating inside the Mixin.
     */
    public static Matrix4f captureLevelProjectionMatrix(Matrix4f projection) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.captureLevelProjectionMatrix(projection);
        }
        return projection;
    }

    /** Captures and returns the first-person 3D HUD projection provider. */
    public static Projection captureHudProjection(Projection projection) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.captureHudProjection(projection);
        }
        return projection;
    }

    /** Opens Stream 2 dynamic capture before {@code GameRenderer.renderItemInHand} draws items. */
    public static void onBeginFirstPersonHand() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBeginFirstPersonHand();
        }
    }

    /** Flushes Stream 2 hand capture and executes the isolated hand compute sub-frame. */
    public static void onEndFirstPersonHand() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onEndFirstPersonHand();
        }
    }

    /**
     * Returns whether Vanilla world terrain rendering is currently suppressed by VoxelC takeover.
     */
    public static boolean isVanillaTerrainRenderSuppressed() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.isVanillaTerrainRenderSuppressed();
    }

    /** Notifies VoxelC's streaming scheduler when a chunk column finishes loading on the client. */
    public static void onChunkLoaded(ClientLevel level, ChunkPos chunkPos) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && chunkPos != null) {
            rt.onChunkLoaded(level, chunkPos.x(), chunkPos.z());
        }
    }

    /** Evicts (or transitions to {@code .vclod} horizon) an unloading chunk column. */
    public static void onChunkUnload(LevelChunk chunk) {
        onChunkUnload(
                chunk != null && chunk.getLevel() instanceof ClientLevel cl ? cl : null, chunk);
    }

    /**
     * Evicts or transitions an unloading {@link ClientLevel} chunk column to {@code .vclod} horizon
     * LOD.
     */
    public static void onChunkUnload(ClientLevel level, LevelChunk chunk) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && chunk != null) {
            rt.onChunkUnload(level, chunk);
        }
    }

    /**
     * Read-only pre-teleport archive hook invoked before {@code ClientChunkCache.updateViewCenter}
     * shifts {@code viewCenterX/Z} (never evicts {@code L0} slots prematurely).
     */
    public static void onChunkPreTeleportArchive(ClientLevel level, LevelChunk chunk) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && chunk != null) {
            rt.onChunkPreTeleportArchive(level, chunk);
        }
    }

    /**
     * Marks the section (and boundary neighbors) containing an edited block dirty for COW
     * streaming.
     */
    public static void onBlockDirty(BlockPos pos) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && pos != null) {
            rt.onBlockDirty(pos);
        }
    }

    /** Marks a section and its 26 neighbors dirty for COW streaming. */
    public static void onSectionDirtyWithNeighbors(int sx, int sy, int sz) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onSectionDirtyWithNeighbors(sx, sy, sz);
        }
    }

    /** Marks an inclusive 3D section range dirty for COW streaming. */
    public static void onSectionRangeDirty(
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onSectionRangeDirty(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    /** Marks a section light-dirty when client light propagation completes. */
    public static void onLightUpdate(SectionPos pos) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && pos != null) {
            rt.onLightUpdate(pos.x(), pos.y(), pos.z());
        }
    }

    /** Marks a chunk's 3×3 neighborhood biome-dirty when client biome packets arrive. */
    public static void onBiomesReplaced(int chunkX, int chunkZ) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onBiomesReplaced(chunkX, chunkZ);
        }
    }

    /** Resets VoxelC world/GPU state on client world teardown or disconnect. */
    public static void onWorldUnload() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onWorldUnload();
        }
    }

    /**
     * Proactively triggers background {@code L4} skeleton pre-warm when the initial view center
     * packet arrives.
     */
    public static void onInitialViewCenter(int chunkX, int chunkZ) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onInitialViewCenter(chunkX, chunkZ);
        }
    }

    /**
     * Synchronously resets VoxelC GPU state upon {@code GameRenderer.resetData} or level change.
     */
    public static void onClientLevelChanged(ClientLevel level) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.onClientLevelChanged(level);
        }
    }

    /** Appends VoxelC telemetry lines to the right-hand F3 debug overlay column. */
    public static void appendRightF3Lines(
            List<String> lines, boolean left, ToIntFunction<String> fontWidth) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && !left && lines != null) {
            rt.appendRightF3Lines(lines, fontWidth);
        }
    }

    /**
     * Intercepts Vanilla particle submissions into Stream 2 and inserts a placeholder group when
     * captured.
     */
    public static boolean captureParticles(
            List<QuadParticleFeatureRenderer.Submit> submits, List<?> groups) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null && rt.captureParticles(submits)) {
            if (submits != null && !submits.isEmpty()) {
                groups.add(null);
            }
            return true;
        }
        return false;
    }

    /**
     * Returns {@code true} when a particle group slot was replaced by a Stream 2 capture sentinel.
     */
    public static boolean shouldSkipParticleGroup(List<?> groups, int groupIndex) {
        return groupIndex < 0 || groupIndex >= groups.size() || groups.get(groupIndex) == null;
    }

    /**
     * Returns a Stream 2 capturing consumer when Vanilla feature rendering is suppressed, else
     * {@code null}.
     */
    public static VertexConsumer tryCaptureSuppressed(
            FeatureRenderer<?> renderer, RenderType renderType) {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null ? rt.tryCaptureSuppressed(renderer, renderType) : null;
    }

    /**
     * Wraps {@code original} in a Stream 2 tee consumer when active (used during {@code F10} Diff
     * View).
     */
    public static VertexConsumer wrapTeeIfActive(
            FeatureRenderer<?> renderer, RenderType renderType, VertexConsumer original) {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null ? rt.wrapTeeIfActive(renderer, renderType, original) : original;
    }

    /** Finalizes and resets the current Stream 2 dynamic capture batch at batch-submission exit. */
    public static void flushDynamicBatch() {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt != null) {
            rt.flushDynamicBatch();
        }
    }

    /**
     * Short-circuits Vanilla {@link SectionCompiler#compile} when VoxelC takeover is active;
     * parasitic {@code region} extraction is removed ({@code FR-4}).
     */
    public static void onSectionCompile(
            SectionPos sectionPos,
            RenderSectionRegion region,
            CallbackInfoReturnable<SectionCompiler.Results> cir) {
        VoxelCClientRuntime rt = activeRuntime;
        if (rt == null) {
            return;
        }
        if (rt.isVanillaCompileShortCircuited()) {
            cir.setReturnValue(rt.compileLightweightResults(sectionPos, region));
        } else {
            rt.onVanillaSectionCompiled(sectionPos);
        }
    }

    /**
     * Returns whether deterministic Pose Lock is currently active (always {@code false} in release
     * builds).
     */
    public static boolean isPoseLockActive() {
        VoxelCClientRuntime rt = activeRuntime;
        return rt != null && rt.isPoseLockActive();
    }
}
