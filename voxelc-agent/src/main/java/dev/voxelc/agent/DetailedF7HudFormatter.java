package dev.voxelc.agent;

import dev.voxelc.agent.analysis.BandwidthEstimator;
import dev.voxelc.agent.analysis.BottleneckClassifier;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.HardwareSnapshot;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Formats the 18-20 line tagged {@code [VoxelC|*]} detailed F7 diagnostic HUD view, strictly
 * rendering unmeasured GPU timings and counters as {@code n/a} rather than {@code 0} (Spec Sections
 * 3.1, 3.3).
 */
public final class DetailedF7HudFormatter implements DetailedHudProvider {

    private static final String NA = "n/a";

    private final FrameTelemetryRing ring;

    /**
     * Creates a formatter backed by {@code ring}.
     *
     * @param ring rolling telemetry history ring
     */
    public DetailedF7HudFormatter(FrameTelemetryRing ring) {
        this.ring = Objects.requireNonNull(ring, "ring");
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public List<String> buildDetailedLines() {
        FrameTelemetryRecord r = ring.latest().orElse(null);
        if (r == null) {
            return buildEmptyLines();
        }

        boolean active = r.viewMode().isEnabled();
        BottleneckClassifier.BottleneckKind bottleneck = BottleneckClassifier.classify(r);
        BandwidthEstimator.BandwidthEstimate bw = BandwidthEstimator.estimate(r);
        HardwareSnapshot hw = r.hardwareSnapshot();

        String intervalStr = r.frameIntervalMs() > 0.0 ? fmtMs(r.frameIntervalMs()) : NA;
        String gpuTotalStr = active && Double.isFinite(r.gpuTotalMs()) ? fmtMs(r.gpuTotalMs()) : NA;
        String gpuSpanStr = active && Double.isFinite(r.gpuSpanMs()) ? fmtMs(r.gpuSpanMs()) : NA;
        String unattributedStr =
                active && Double.isFinite(r.gpuSpanMs()) && Double.isFinite(r.gpuTotalMs())
                        ? fmtMs(Math.max(0.0, r.gpuSpanMs() - r.gpuTotalMs()))
                        : NA;

        int visibleSec = r.diagnosticCounter(1);
        int culledSec = r.diagnosticCounter(2);
        int hiZCulled = r.diagnosticCounter(8);
        int hiZResurrected = r.diagnosticCounter(9);
        int netHiZCulled = Math.max(0, hiZCulled - hiZResurrected);
        String hiZRateStr =
                active && (visibleSec + netHiZCulled) > 0
                        ? String.format(
                                Locale.ROOT,
                                "%.1f%%",
                                (netHiZCulled * 100.0) / (visibleSec + netHiZCulled))
                        : NA;

        int activeTiles = r.diagnosticCounter(6);
        int maxTileQuads = r.diagnosticCounter(5);
        int totalTileQuads = r.diagnosticCounter(7);
        String avgTileStr =
                active && activeTiles > 0
                        ? String.format(Locale.ROOT, "%.1f", totalTileQuads / (double) activeTiles)
                        : NA;

        boolean occAvail = active && r.rasterCountersAvailable();
        int minTileQuads =
                FfmGpuDiagnosticsReader.decodeMinActiveTileQuads(r.diagnosticCounter(15));
        int heaviestTileId = FfmGpuDiagnosticsReader.decodeHeaviestTileId(r.diagnosticCounter(16));
        String minTileStr = occAvail ? Integer.toString(minTileQuads) : NA;
        String heaviestTileStr =
                occAvail && heaviestTileId >= 0 ? Integer.toString(heaviestTileId) : NA;
        String imbalanceStr =
                occAvail ? Integer.toString(Math.max(0, maxTileQuads - minTileQuads)) : NA;

        int slotsTested = r.diagnosticCounter(18);
        int slotsAccepted = r.diagnosticCounter(19);
        String subblockAcceptStr =
                occAvail && slotsTested > 0
                        ? String.format(
                                Locale.ROOT, "%.1f%%", (slotsAccepted * 100.0) / slotsTested)
                        : NA;

        return List.of(
                "[VoxelC|Status] Mode=" + r.viewMode().displayLabel() + " Bottleneck=" + bottleneck,
                "[VoxelC|Frame] Index="
                        + r.frameIndex()
                        + " Interval="
                        + intervalStr
                        + " Viewport="
                        + r.viewportWidth()
                        + "x"
                        + r.viewportHeight(),
                "[VoxelC|CPU] Total="
                        + fmtMs(r.cpuTotalMs())
                        + " Staging="
                        + r.stagingUploadBytes()
                        + "B"
                        + " UpCopies="
                        + r.pcieCopyCount(),
                "[VoxelC|GPU] Total="
                        + gpuTotalStr
                        + " Span="
                        + gpuSpanStr
                        + " Unattributed="
                        + unattributedStr,
                "[VoxelC|Pass0] Clear="
                        + passStr(r, GpuPassId.CLEAR, active)
                        + " QuadSetup="
                        + passStr(r, GpuPassId.QUAD_SETUP, active)
                        + " QsGen="
                        + passStr(r, GpuPassId.QUAD_SETUP_GENERAL, active)
                        + " QsDyn="
                        + passStr(r, GpuPassId.QUAD_SETUP_DYNAMIC, active),
                "[VoxelC|Pass2] PrefixSum="
                        + passStr(r, GpuPassId.TILE_PREFIX_SUM, active)
                        + " Scatter="
                        + passStr(r, GpuPassId.TILE_SCATTER, active),
                "[VoxelC|Pass3] Larrabee="
                        + passStr(r, GpuPassId.RASTER_LARRABEE, active)
                        + " HiZ="
                        + passStr(r, GpuPassId.HIZ_BUILD, active)
                        + " Phase2="
                        + passStr(r, GpuPassId.PHASE2, active),
                "[VoxelC|Pass4] TileCls="
                        + passStr(r, GpuPassId.TILE_CLASSIFY, active)
                        + " SeedVanilla="
                        + passStr(r, GpuPassId.SEED_VANILLA_SOLID, active)
                        + " BlitVoxel="
                        + passStr(r, GpuPassId.BLIT_VOXEL, active)
                        + " BlitGeneral="
                        + passStr(r, GpuPassId.BLIT_GENERAL, active)
                        + " Sky="
                        + passStr(r, GpuPassId.ENV_SKY_CLOUDS, active)
                        + " DebugBlit="
                        + passStr(r, GpuPassId.DEBUG_BLIT, active),
                "[VoxelC|Pass5] Translucent="
                        + passStr(r, GpuPassId.TRANSLUCENT, active)
                        + " Resolve="
                        + passStr(r, GpuPassId.RESOLVE, active)
                        + " Hand="
                        + passStr(r, GpuPassId.HAND_SUBFRAME, active),
                "[VoxelC|Culling] VisSec="
                        + activeInt(active, visibleSec)
                        + " Culled="
                        + activeInt(active, culledSec)
                        + " HiZRate="
                        + hiZRateStr,
                "[VoxelC|HiZ] Culled="
                        + activeInt(active, hiZCulled)
                        + " Resurrected="
                        + activeInt(active, hiZResurrected),
                "[VoxelC|Routing] MicroQuads="
                        + activeInt(active, r.diagnosticCounter(11))
                        + " SplitTiles="
                        + activeInt(active, r.diagnosticCounter(12))
                        + " CutoutHits="
                        + activeInt(active, r.diagnosticCounter(13)),
                "[VoxelC|EarlyZ] SubblockPruned="
                        + activeInt(active, r.diagnosticCounter(14))
                        + " RasterQuads="
                        + activeInt(active, r.diagnosticCounter(4)),
                "[VoxelC|Tiles] Active="
                        + activeInt(active, activeTiles)
                        + " Avg="
                        + avgTileStr
                        + " Max="
                        + activeInt(active, maxTileQuads)
                        + " Min="
                        + minTileStr,
                "[VoxelC|Hotspot] HeaviestTile="
                        + heaviestTileStr
                        + " Imbalance="
                        + imbalanceStr
                        + " Overflows="
                        + activeInt(active, r.diagnosticCounter(0))
                        + "/"
                        + activeInt(active, r.diagnosticCounter(10)),
                "[VoxelC|Subblock] Accept="
                        + subblockAcceptStr
                        + " LdsWrites="
                        + (occAvail ? Integer.toString(r.diagnosticCounter(17)) : NA),
                "[VoxelC|Arena] Resident="
                        + r.residentSections()
                        + " SlotBound="
                        + r.activeSectionSlotBound(),
                "[VoxelC|PCIe] Upload="
                        + (active ? r.stagingUploadBytes() + "B" : NA)
                        + " Readback="
                        + (active ? r.pcieReadbackBytes() + "B" : NA)
                        + " UpCopies="
                        + (active ? Integer.toString(r.pcieCopyCount()) : NA)
                        + " RbCopies="
                        + (active ? Integer.toString(r.pcieReadbackCopyCount()) : NA)
                        + " UpBW="
                        + (active && bw.pcieUploadBytes() > 0L ? fmtMbps(bw.pcieUploadGbps()) : NA)
                        + " Transfer="
                        + passStr(r, GpuPassId.TRANSFER, active),
                "[VoxelC|Bandwidth] Est="
                        + String.format(Locale.ROOT, "%.2f GB/s", bw.gbps())
                        + " ("
                        + bw.estimatedBytes()
                        + "B)",
                "[VoxelC|Hardware] "
                        + hw.gpuName()
                        + " ["
                        + hw.architectureTier()
                        + " CU="
                        + hw.computeUnits()
                        + "]");
    }

    private static List<String> buildEmptyLines() {
        return List.of(
                "[VoxelC|Status] Mode=n/a Bottleneck=INACTIVE",
                "[VoxelC|Frame] Index=n/a Interval=n/a Viewport=n/a",
                "[VoxelC|CPU] Total=n/a Staging=n/a UpCopies=n/a",
                "[VoxelC|GPU] Total=n/a Span=n/a Unattributed=n/a",
                "[VoxelC|Pass0] Clear=n/a QuadSetup=n/a QsGen=n/a QsDyn=n/a",
                "[VoxelC|Pass2] PrefixSum=n/a Scatter=n/a",
                "[VoxelC|Pass3] Larrabee=n/a HiZ=n/a Phase2=n/a",
                "[VoxelC|Pass4] TileCls=n/a SeedVanilla=n/a BlitVoxel=n/a BlitGeneral=n/a Sky=n/a DebugBlit=n/a",
                "[VoxelC|Pass5] Translucent=n/a Resolve=n/a Hand=n/a",
                "[VoxelC|Culling] VisSec=n/a Culled=n/a HiZRate=n/a",
                "[VoxelC|HiZ] Culled=n/a Resurrected=n/a",
                "[VoxelC|Routing] MicroQuads=n/a SplitTiles=n/a CutoutHits=n/a",
                "[VoxelC|EarlyZ] SubblockPruned=n/a RasterQuads=n/a",
                "[VoxelC|Tiles] Active=n/a Avg=n/a Max=n/a Min=n/a",
                "[VoxelC|Hotspot] HeaviestTile=n/a Imbalance=n/a Overflows=n/a",
                "[VoxelC|Subblock] Accept=n/a LdsWrites=n/a",
                "[VoxelC|Arena] Resident=n/a SlotBound=n/a",
                "[VoxelC|PCIe] Upload=n/a Readback=n/a UpCopies=n/a RbCopies=n/a UpBW=n/a Transfer=n/a",
                "[VoxelC|Bandwidth] Est=n/a",
                "[VoxelC|Hardware] unknown [OTHER]");
    }

    private static String passStr(FrameTelemetryRecord record, GpuPassId pass, boolean active) {
        if (!active || !record.isPassMeasured(pass)) {
            return NA;
        }
        double value = record.passTimingMs(pass);
        return Double.isFinite(value) ? fmtMs(value) : NA;
    }

    private static String activeInt(boolean active, int value) {
        return active ? Integer.toString(value) : NA;
    }

    private static String fmtMs(double ms) {
        return String.format(Locale.ROOT, "%.2fms", ms);
    }

    private static String fmtMbps(double gbps) {
        return Double.isFinite(gbps) ? String.format(Locale.ROOT, "%.1fMB/s", gbps * 1000.0) : NA;
    }
}
