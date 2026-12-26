package dev.voxelc.debug.core.watch;

import dev.voxelc.debug.core.probe.TemporalOscilloscope;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Optional;

/**
 * Pure stateless edge-trigger evaluator and HiZ-grid visual statistics analyzer for {@link
 * BlackBoxFlightRecorder}.
 */
public final class BlackBoxTriggerEvaluator {

    private static final float Z_EPS = 1e-6f;
    private static final double DARK_TERRAIN_LUMA_THRESHOLD = 0.04;

    private BlackBoxTriggerEvaluator() {}

    /** Compact visual summary computed over the {@code HIZ_PYRAMID} Mip-3 grid (~6,400 samples). */
    public record VisualStats(
            boolean valid, double skyFrac, double darkTerrainFrac, double meanLuma) {
        public static final VisualStats INVALID = new VisualStats(false, 0.0, 0.0, 0.0);
    }

    /** Evaluates 0-frame synchronous engine/residency event triggers on the Render Thread. */
    public static Optional<String> evaluateEventTrigger(
            BlackBoxWatchSpec spec,
            BlackBoxFrameMeta prev,
            BlackBoxFrameMeta cur,
            boolean worldJoinPending) {
        if (spec == null || cur == null) {
            return Optional.empty();
        }
        if (worldJoinPending && spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_WORLD_JOIN)) {
            return Optional.of(
                    "world_join(f=" + cur.frameIndex() + ",epoch=" + cur.worldEpoch() + ")");
        }
        if (prev == null || prev.worldEpoch() != cur.worldEpoch()) {
            return Optional.empty();
        }
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_DISK_FLUSH)
                && cur.vclodDiskWrites() > prev.vclodDiskWrites()) {
            return Optional.of(
                    "disk_flush("
                            + prev.vclodDiskWrites()
                            + "->"
                            + cur.vclodDiskWrites()
                            + ",rev="
                            + cur.dataRevision()
                            + ")");
        }
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_VIEW_JUMP)) {
            int dx = Math.abs(cur.camChunkX() - prev.camChunkX());
            int dz = Math.abs(cur.camChunkZ() - prev.camChunkZ());
            int cheb = Math.max(dx, dz);
            if (cheb >= spec.viewJumpChunks()) {
                return Optional.of(
                        "view_center_jump(cheb="
                                + cheb
                                + ","
                                + prev.camChunkX()
                                + ","
                                + prev.camChunkZ()
                                + "->"
                                + cur.camChunkX()
                                + ","
                                + cur.camChunkZ()
                                + ")");
            }
        }
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_RETIRE_SPIKE)
                && cur.cutSetRetires() >= spec.retireSpikeMin()) {
            return Optional.of(
                    "retire_spike(retires="
                            + cur.cutSetRetires()
                            + ",up="
                            + cur.cutSetUploads()
                            + ")");
        }
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_CAPACITY_ROLLBACK)
                && (cur.uploadFailedCount() > prev.uploadFailedCount()
                        || (cur.arenaPaused() && !prev.arenaPaused()))) {
            return Optional.of(
                    "capacity_rollback(fail="
                            + cur.uploadFailedCount()
                            + ",paused="
                            + cur.arenaPaused()
                            + ")");
        }
        return Optional.empty();
    }

    /**
     * Evaluates {@code N+3} completed visual edge triggers ({@code dark_spike}, {@code sky_spike},
     * {@code luma_flash}).
     */
    public static Optional<String> evaluateVisualTrigger(
            BlackBoxWatchSpec spec, VisualStats prev, VisualStats cur) {
        if (spec == null || prev == null || cur == null || !prev.valid() || !cur.valid()) {
            return Optional.empty();
        }
        double dDark = cur.darkTerrainFrac() - prev.darkTerrainFrac();
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_DARK_SPIKE)
                && dDark >= spec.darkSpikeDelta()) {
            return Optional.of(
                    String.format(
                            Locale.ROOT,
                            "dark_spike(%.3f->%.3f,+%.3f)",
                            prev.darkTerrainFrac(),
                            cur.darkTerrainFrac(),
                            dDark));
        }
        double dSky = cur.skyFrac() - prev.skyFrac();
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_SKY_SPIKE) && dSky >= spec.skySpikeDelta()) {
            return Optional.of(
                    String.format(
                            Locale.ROOT,
                            "sky_spike(%.3f->%.3f,+%.3f)",
                            prev.skyFrac(),
                            cur.skyFrac(),
                            dSky));
        }
        double dLuma = Math.abs(cur.meanLuma() - prev.meanLuma());
        if (spec.hasTrigger(BlackBoxWatchSpec.TRIGGER_LUMA_FLASH)
                && dLuma >= spec.lumaFlashDelta()) {
            return Optional.of(
                    String.format(
                            Locale.ROOT,
                            "luma_flash(%.3f->%.3f,d=%.3f)",
                            prev.meanLuma(),
                            cur.meanLuma(),
                            dLuma));
        }
        return Optional.empty();
    }

    /**
     * Computes {@link VisualStats} over the {@code hizW * hizH} mip-3 HiZ grid directly from the
     * mapped staging slab (zero heap buffer copies, {@code < 0.05 ms} CPU).
     */
    public static VisualStats computeVisualStats(
            ByteBuffer slab,
            int colorOff,
            int colorBpp,
            int width,
            int height,
            int hizOff,
            int hizW,
            int hizH,
            boolean bottomUp) {
        if (slab == null || width <= 0 || height <= 0 || hizW <= 0 || hizH <= 0) {
            return VisualStats.INVALID;
        }
        int total = hizW * hizH;
        int skyCount = 0;
        int darkTerrainCount = 0;
        double lumaSum = 0.0;
        TemporalOscilloscope.FrameSample view =
                new TemporalOscilloscope.FrameSample(
                        0, width, height, slab, colorOff, colorBpp, slab, hizOff, bottomUp, null);
        for (int hy = 0; hy < hizH; hy++) {
            int cy = Math.min(height - 1, (hy * height) / hizH);
            int hizRow = hizOff + hy * hizW * Float.BYTES;
            int colorRow = cy * width;
            for (int hx = 0; hx < hizW; hx++) {
                float z = slab.getFloat(hizRow + hx * Float.BYTES);
                int cx = Math.min(width - 1, (hx * width) / hizW);
                int rgb = TemporalOscilloscope.rgb8At(view, colorRow + cx);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                double luma = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0;
                lumaSum += luma;
                if (!Float.isFinite(z) || z <= Z_EPS) {
                    skyCount++;
                } else if (luma < DARK_TERRAIN_LUMA_THRESHOLD) {
                    darkTerrainCount++;
                }
            }
        }
        return new VisualStats(
                true,
                (double) skyCount / total,
                (double) darkTerrainCount / total,
                lumaSum / total);
    }
}
