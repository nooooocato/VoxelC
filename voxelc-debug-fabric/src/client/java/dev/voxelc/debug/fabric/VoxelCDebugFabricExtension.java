package dev.voxelc.debug.fabric;

import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.debug.VoxelCDebugExtension;
import dev.voxelc.adapter.debug.VoxelCDebugRuntimeContext;
import dev.voxelc.api.DiagnosticsSpi;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkDevice;

/**
 * {@link java.util.ServiceLoader}-discovered dev-only {@link VoxelCDebugExtension} provider living
 * inside {@code voxelc-debug-fabric}. Strictly consumes {@code voxelc-adapter} and {@code voxelc-api}
 * infrastructure via {@link VoxelCDebugRuntimeContext}.
 */
public final class VoxelCDebugFabricExtension implements VoxelCDebugExtension {

    private ClientAutomationController automationController;
    private VoxelCDebugKeybinds debugKeybinds;
    private boolean commandsRegistered;

    @Override
    public void attach(VoxelCDebugRuntimeContext context) {
        Objects.requireNonNull(context, "context");
        RenderpearlResolveBridge.setDebugCopySrcEnabled(true);
        this.automationController = new ClientAutomationController(
                AutomationBootConfig.fromSystemProperties(),
                context.gameDir(),
                context.controlController(),
                context.terrainCoordinator(),
                context.shaderManager(),
                context.framePipeline(),
                context.hostClientPort(),
                context.crosshairInspector(),
                context.resourcePackAssets());
        context.framePipeline().setElapsedSecondsFilter(
                live -> this.automationController.puppetController().poseLockState()
                        .resolveElapsedSeconds((float) live));
        DebugAutomationMixinBridge.bind(this.automationController);
        DiagnosticsSpi.registerAutomationHost(this.automationController);
        this.debugKeybinds = VoxelCDebugKeybinds.register();
        if (!commandsRegistered) {
            commandsRegistered = true;
            VoxelCClientCommands.register(() -> this.automationController);
        }
    }

    @Override
    public void onClientTick(Minecraft client, boolean shiftHeld) {
        ClientAutomationController ctrl = automationController;
        if (ctrl == null) {
            return;
        }
        if (debugKeybinds != null && client != null) {
            debugKeybinds.poll(
                    shiftHeld,
                    () -> ctrl.quickSaveBookmark(client),
                    () -> ctrl.toggleTraceRecording(client));
        }
        ctrl.onClientTick(client);
    }

    @Override
    public void onBeginWorldRender() {
        ClientAutomationController ctrl = automationController;
        if (ctrl != null) {
            ctrl.onBeginWorldRender();
        }
    }

    @Override
    public void onWorldFrameCompleted(Minecraft client, VkDevice vkDevice, boolean sectionsUploadedThisFrame) {
        ClientAutomationController ctrl = automationController;
        if (ctrl != null) {
            ctrl.onWorldFrameCompleted(client, vkDevice, sectionsUploadedThisFrame);
        }
    }

    @Override
    public boolean isPoseLockActive() {
        ClientAutomationController ctrl = automationController;
        return ctrl != null && ctrl.puppetController().poseLockState().isLocked();
    }

    @Override
    public void close() {
        ClientAutomationController ctrl = automationController;
        automationController = null;
        if (ctrl != null) {
            DebugAutomationMixinBridge.unbind(ctrl);
            ctrl.close();
        }
    }
}
