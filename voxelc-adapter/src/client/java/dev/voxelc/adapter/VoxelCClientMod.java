package dev.voxelc.adapter;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.control.VoxelCKeybinds;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.hud.F3LinePadder;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.TerrainConfig;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric client entrypoint for VoxelC bridging Minecraft 26.3 mixins, keybinds (F7–F10),
 * compact/detailed F3 HUD formatting, and {@link DiagnosticsSpi}.
 */
public final class VoxelCClientMod implements ClientModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private static volatile VoxelCControlController controller;
    private static volatile VoxelCKeybinds keybinds;
    private static volatile boolean inWorldRender;
    private static volatile boolean pendingShaderReload;

    @Override
    public void onInitializeClient() {
        TerrainConfig config = new TerrainConfig();
        VoxelCControlController ctrl = new VoxelCControlController(config, createRuntimeHooks());
        controller = ctrl;

        DiagnosticsSpi.registerControlHost(ctrl);
        DiagnosticsSpi.discoverFromServiceLoader();

        VoxelCKeybinds registeredKeys = VoxelCKeybinds.register();
        keybinds = registeredKeys;

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            VoxelCControlController active = controller;
            if (active != null) {
                registeredKeys.poll(active, client.hasShiftDown());
            }
        });

        LOGGER.info(
                "VoxelC client adapter initialized (mod id: {}, agent attached: {}).",
                VoxelCCore.modId(),
                DiagnosticsSpi.isAgentAttached()
        );
    }

    /**
     * Returns the active {@link VoxelCControlController}, if initialized.
     *
     * @return control controller, or {@code null} before client init
     */
    public static VoxelCControlController controller() {
        return controller;
    }

    /**
     * Appends pixel-width-padded VoxelC F3 lines (4 compact lines, or detailed F7 lines when
     * enabled and {@code voxelc-agent} is attached) to the right F3 column.
     *
     * @param rightColumnLines mutable F3 right-column line list
     * @param fontWidth        proportional pixel width provider ({@code Font::width})
     */
    public static void appendRightF3Lines(List<String> rightColumnLines, ToIntFunction<String> fontWidth) {
        Objects.requireNonNull(rightColumnLines, "rightColumnLines");
        Objects.requireNonNull(fontWidth, "fontWidth");
        VoxelCControlController active = controller;
        if (active == null) {
            return;
        }
        CompactF3HudFormatter.CompactHudSnapshot snapshot = new CompactF3HudFormatter.CompactHudSnapshot(
                active.backendStatus(),
                active.viewMode(),
                active.isVanillaSuppressionEffective(),
                0.0,
                Double.NaN,
                Double.NaN,
                0,
                active.config().maxResidentSections(),
                0
        );
        List<String> rawLines = CompactF3HudFormatter.buildHudLines(snapshot, active.config().detailedF3Mode());
        List<String> padded = F3LinePadder.padLines(rawLines, fontWidth);
        if (!rightColumnLines.isEmpty()) {
            rightColumnLines.add("");
        }
        rightColumnLines.addAll(padded);
    }

    /** Called at {@code GameRenderer.renderLevel} HEAD. */
    public static void onBeginWorldRender() {
        inWorldRender = true;
    }

    /** Called at {@code GameRenderer.renderLevel} RETURN. */
    public static void onEndWorldRender() {
        inWorldRender = false;
    }

    /** Returns whether execution is currently inside 3D world rendering. */
    public static boolean isInWorldRender() {
        return inWorldRender;
    }

    /** Called at {@code LevelRenderer.render} HEAD. */
    public static void onLevelRenderFrame() {
        if (pendingShaderReload) {
            pendingShaderReload = false;
            LOGGER.info("VoxelC executing queued shader reload on active frame.");
        }
    }

    /** Called on {@code ClientLevel.unload(LevelChunk)}. */
    public static void onChunkUnload(int chunkX, int chunkZ) {
        // Forwarded to arena residency manager once live GPU pipeline is attached.
    }

    /** Called on {@code ClientLevel.disconnect(Component)}. */
    public static void onWorldUnload() {
        inWorldRender = false;
    }

    /** Called on {@code LevelRenderer.close()}. */
    public static void onRendererClose() {
        inWorldRender = false;
    }

    private static VoxelCControlController.ClientRuntimeHooks createRuntimeHooks() {
        return new VoxelCControlController.ClientRuntimeHooks() {
            @Override
            public boolean rebuildSections() {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.level == null || mc.levelRenderer == null) {
                    return false;
                }
                mc.execute(() -> {
                    if (mc.levelRenderer != null) {
                        mc.levelRenderer.clearVisibleSections();
                    }
                });
                return true;
            }

            @Override
            public boolean reloadShadersImmediate() {
                pendingShaderReload = false;
                LOGGER.info("VoxelC immediate shader reload requested (viewMode=OFF).");
                return true;
            }

            @Override
            public boolean queueShaderReloadNextFrame() {
                pendingShaderReload = true;
                LOGGER.info("VoxelC queued asynchronous shader reload for next active frame.");
                return true;
            }
        };
    }
}
