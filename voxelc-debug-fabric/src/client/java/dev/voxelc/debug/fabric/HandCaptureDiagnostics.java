package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;

import net.minecraft.client.Minecraft;

/**
 * Render-thread snapshot and pure diagnostic classifier explaining why a {@code /api/capture}
 * request did or did not capture the first-person hand sub-frame (avoids off-thread {@link
 * Minecraft} reads and TOCTOU on {@code IO_EXECUTOR}).
 */
final class HandCaptureDiagnostics {

    record HandCaptureContext(
            boolean freeCamActive,
            boolean firstPersonCamera,
            String cameraTypeName,
            boolean spectator) {
        static final HandCaptureContext DEFAULT =
                new HandCaptureContext(false, true, "FIRST_PERSON", false);
    }

    private HandCaptureDiagnostics() {}

    static HandCaptureContext snapshotOnRenderThread() {
        boolean freeCam = DebugAutomationMixinBridge.isInspectionFreeCamActive();
        Minecraft mc = safeMinecraft();
        boolean firstPerson = true;
        String camType = "FIRST_PERSON";
        boolean spectator = false;
        if (mc != null) {
            if (mc.options != null && mc.options.getCameraType() != null) {
                firstPerson = mc.options.getCameraType().isFirstPerson();
                camType = mc.options.getCameraType().name();
            }
            if (mc.player != null) {
                spectator = mc.player.isSpectator();
            }
        }
        return new HandCaptureContext(freeCam, firstPerson, camType, spectator);
    }

    static String diagnoseReason(
            boolean handCaptured, boolean requestedIncludeHand, HandCaptureContext ctx) {
        if (handCaptured) {
            return "captured";
        }
        if (!requestedIncludeHand) {
            return "includeHand_disabled";
        }
        HandCaptureContext safeCtx = ctx != null ? ctx : HandCaptureContext.DEFAULT;
        if (safeCtx.freeCamActive()) {
            return "suppressed_by_freecam";
        }
        if (!safeCtx.firstPersonCamera()) {
            return "suppressed_by_camera_type:" + safeCtx.cameraTypeName();
        }
        if (safeCtx.spectator()) {
            return "suppressed_by_spectator_mode";
        }
        return "hand_subframe_not_invoked";
    }
}
