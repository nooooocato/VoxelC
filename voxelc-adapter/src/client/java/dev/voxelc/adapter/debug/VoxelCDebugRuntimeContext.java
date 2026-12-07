package dev.voxelc.adapter.debug;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.host.HostClientPort;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Infrastructure context handed by {@code VoxelCClientRuntime} to an optional dev-only
 * {@link VoxelCDebugExtension} so {@code voxelc-debug-fabric} strictly consumes existing
 * {@code voxelc-adapter} and {@code voxelc-api} facilities rather than duplicating them.
 *
 * @param gameDir            Minecraft game directory (nullable in synthetic tests)
 * @param controlController  runtime config/view-mode controller
 * @param terrainCoordinator section extraction and residency coordinator
 * @param shaderManager      async Slang hot-reload pipeline manager
 * @param framePipeline      client frame orchestration pipeline
 * @param hostClientPort     host client capability/environment port
 * @param resourcePackAssets resource-pack material/profile asset context
 * @param crosshairInspector shared block/entity CPU inspection helper
 */
public record VoxelCDebugRuntimeContext(
        Path gameDir,
        VoxelCControlController controlController,
        TerrainCoordinator terrainCoordinator,
        ShaderPipelineManager shaderManager,
        ClientFramePipeline framePipeline,
        HostClientPort hostClientPort,
        ResourcePackAssetContext resourcePackAssets,
        CrosshairRenderInspector crosshairInspector
) {
    public VoxelCDebugRuntimeContext {
        Objects.requireNonNull(controlController, "controlController");
        Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        Objects.requireNonNull(shaderManager, "shaderManager");
        Objects.requireNonNull(framePipeline, "framePipeline");
        Objects.requireNonNull(hostClientPort, "hostClientPort");
        Objects.requireNonNull(resourcePackAssets, "resourcePackAssets");
        Objects.requireNonNull(crosshairInspector, "crosshairInspector");
    }
}
