package dev.voxelc.debug.fabric;

import dev.voxelc.adapter.debug.VoxelCDebugExtension;
import dev.voxelc.adapter.debug.VoxelCDebugRuntimeContext;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkDevice;

/**
 * {@link java.util.ServiceLoader}-discovered dev-only {@link VoxelCDebugExtension} provider living
 * inside {@code voxelc-debug-fabric}. Strictly consumes {@code voxelc-adapter} and {@code
 * voxelc-api} infrastructure via {@link VoxelCDebugRuntimeContext}.
 */
public final class VoxelCDebugFabricExtension implements VoxelCDebugExtension {

    private ClientAutomationController automationController;
    private ClientFramePipeline attachedFramePipeline;
    private VoxelCDebugKeybinds debugKeybinds;
    private boolean commandsRegistered;

    @Override
    public void attach(VoxelCDebugRuntimeContext context) {
        Objects.requireNonNull(context, "context");
        this.attachedFramePipeline = context.framePipeline();
        context.framePipeline().gpuSession().setDebugCopySrcEnabled(true);
        this.automationController =
                new ClientAutomationController(
                        AutomationBootConfig.fromSystemProperties(),
                        context.gameDir(),
                        context.controlController(),
                        context.terrainCoordinator(),
                        context.shaderManager(),
                        context.framePipeline(),
                        context.hostClientPort(),
                        context.crosshairInspector(),
                        context.resourcePackAssets());
        context.framePipeline()
                .setElapsedSecondsFilter(live -> {
                    ClientAutomationController ctrl = this.automationController;
                    return ctrl != null
                            ? ctrl.puppetController()
                                    .poseLockState()
                                    .resolveElapsedSeconds((float) live)
                            : live;
                });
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
        onClientTick(client, () -> shiftHeld);
    }

    @Override
    public void onClientTick(Minecraft client, BooleanSupplier shiftHeldSupplier) {
        ClientAutomationController ctrl = automationController;
        if (ctrl == null) {
            return;
        }
        if (debugKeybinds != null && client != null) {
            debugKeybinds.poll(
                    () -> ctrl.quickSaveBookmark(client),
                    () -> ctrl.freeCamController().toggleFreezeAndFreeCam(client),
                    reverse -> ctrl.freeCamController().cycleLodMaskPreset(client, reverse),
                    () -> ctrl.triggerCrosshairLodXRay(client),
                    shiftHeldSupplier);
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
    public void onBeforeFrameIntervalSample(long frameIndex) {
        ClientAutomationController ctrl = automationController;
        if (ctrl != null) {
            ctrl.onBeforeFrameIntervalSample(frameIndex);
        }
    }

    @Override
    public void onWorldFrameCompleted(
            Minecraft client, VkDevice vkDevice, boolean sectionsUploadedThisFrame) {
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
        ClientFramePipeline pipeline = attachedFramePipeline;
        automationController = null;
        attachedFramePipeline = null;
        if (pipeline != null) {
            pipeline.setElapsedSecondsFilter(null);
            pipeline.gpuSession().setDebugCopySrcEnabled(false);
        }
        if (ctrl != null) {
            if (DiagnosticsSpi.automationHostBridge() == ctrl) {
                DiagnosticsSpi.registerAutomationHost(AutomationHostBridge.NO_OP);
            }
            ctrl.close();
            DebugAutomationMixinBridge.unbind(ctrl);
        }
    }
}
