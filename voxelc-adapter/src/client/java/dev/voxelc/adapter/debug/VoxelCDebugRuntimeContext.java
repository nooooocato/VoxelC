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
