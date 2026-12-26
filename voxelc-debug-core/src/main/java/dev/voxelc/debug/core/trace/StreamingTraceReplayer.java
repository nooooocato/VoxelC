package dev.voxelc.debug.core.trace;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * {@code L1.5} deterministic headless streaming and {@link VmaRegionArena} replay benchmark ({@code
 * <= 1.5s}, zero Minecraft boot, zero Vulkan GPU required).
 *
 * <p>Drives real {@link WorldStreamingScheduler}, {@link WorldSectionResidencyTable}, and {@link
 * VmaRegionArena} instances across a {@link StreamingTrace} and reports exact pool pressure,
 * admission pause streaks, in-frustum {@code LOD 0} eviction violations, tick latency percentiles,
 * and steady-state heap allocation bytes/tick via {@code com.sun.management.ThreadMXBean}.
 */
public final class StreamingTraceReplayer {

    private static final int MAX_SYNTH_VOXEL_QUADS = 8_192;
    private static final int MAX_SYNTH_GENERAL_QUADS = 1_024;
    private static final float FRUSTUM_COS_HALF_FOV = 0.42f; // ~65 deg half-cone
    private static final String TSV_HEADER =
            String.join(
                    "\t",
                    "timestamp",
                    "label",
                    "scenario",
                    "rd",
                    "ticks",
                    "passed",
                    "inFrustumLod0Evictions",
                    "admissionPauseTicks",
                    "maxConsecutivePauseTicks",
                    "peakMaxPoolUtil",
                    "totalUploads",
                    "failedUploads",
                    "totalEvictions",
                    "readmittedCount",
                    "tickMedianMs",
                    "tickP99Ms",
                    "steadyAllocBytesPerTick",
                    "elapsedMs");

    private StreamingTraceReplayer() {}

    /** Immutable summary produced by {@link #replay(StreamingTrace)}. */
    public record ReplayMetrics(
            String scenario,
            int renderDistance,
            int ticks,
            long elapsedMs,
            int totalUploads,
            int failedUploads,
            int totalEvictions,
            int readmittedCount,
            int inFrustumLod0Evictions,
            int peakResidentSections,
            double peakMaxPoolUtil,
            int admissionPauseTicks,
            int maxConsecutivePauseTicks,
            int logicalVoxelQuadsEnd,
            long totalUploadedBytes,
            double tickMedianMs,
            double tickP99Ms,
            long steadyAllocBytesPerTick,
            String finalPoolSummary,
            boolean passed) {
        /** Formats metrics as a single-line JSON object for CLI and agent consumption. */
        public String toJson() {
            return String.format(
                    Locale.ROOT,
                    "{\"passed\":%s,\"scenario\":\"%s\",\"rd\":%d,\"ticks\":%d,\"elapsedMs\":%d,"
                            + "\"inFrustumLod0Evictions\":%d,\"admissionPauseTicks\":%d,\"maxConsecutivePauseTicks\":%d,"
                            + "\"peakResidentSections\":%d,\"peakMaxPoolUtil\":%.4f,"
                            + "\"totalUploads\":%d,\"failedUploads\":%d,\"totalEvictions\":%d,\"readmittedCount\":%d,"
                            + "\"logicalVoxelQuadsEnd\":%d,\"totalUploadedBytes\":%d,"
                            + "\"tickMedianMs\":%.4f,\"tickP99Ms\":%.4f,\"steadyAllocBytesPerTick\":%d,"
                            + "\"finalPoolSummary\":\"%s\"}",
                    passed,
                    escapeJson(scenario),
                    renderDistance,
                    ticks,
                    elapsedMs,
                    inFrustumLod0Evictions,
                    admissionPauseTicks,
                    maxConsecutivePauseTicks,
                    peakResidentSections,
                    peakMaxPoolUtil,
                    totalUploads,
                    failedUploads,
                    totalEvictions,
                    readmittedCount,
                    logicalVoxelQuadsEnd,
                    totalUploadedBytes,
                    tickMedianMs,
                    tickP99Ms,
                    steadyAllocBytesPerTick,
                    escapeJson(finalPoolSummary));
        }

        /**
         * Appends a tab-separated experiment row to {@code tsvPath} (creating header if absent).
         */
        public void appendTsv(Path tsvPath, String label) throws IOException {
            Path normalized = tsvPath.toAbsolutePath().normalize();
            if (normalized.getParent() != null) {
                Files.createDirectories(normalized.getParent());
            }
            boolean writeHeader = !Files.exists(normalized) || Files.size(normalized) == 0L;
            StringBuilder sb = new StringBuilder();
            if (writeHeader) {
                sb.append(TSV_HEADER).append('\n');
            }
            String cleanLabel = sanitizeTsv(label == null ? "run" : label);
            sb.append(Instant.now())
                    .append('\t')
                    .append(cleanLabel)
                    .append('\t')
                    .append(sanitizeTsv(scenario))
                    .append('\t')
                    .append(renderDistance)
                    .append('\t')
                    .append(ticks)
                    .append('\t')
                    .append(passed)
                    .append('\t')
                    .append(inFrustumLod0Evictions)
                    .append('\t')
                    .append(admissionPauseTicks)
                    .append('\t')
                    .append(maxConsecutivePauseTicks)
                    .append('\t')
                    .append(String.format(Locale.ROOT, "%.4f", peakMaxPoolUtil))
                    .append('\t')
                    .append(totalUploads)
                    .append('\t')
                    .append(failedUploads)
                    .append('\t')
                    .append(totalEvictions)
                    .append('\t')
                    .append(readmittedCount)
                    .append('\t')
                    .append(String.format(Locale.ROOT, "%.4f", tickMedianMs))
                    .append('\t')
                    .append(String.format(Locale.ROOT, "%.4f", tickP99Ms))
                    .append('\t')
                    .append(steadyAllocBytesPerTick)
                    .append('\t')
                    .append(elapsedMs)
                    .append('\n');
            Files.writeString(
                    normalized,
                    sb.toString(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }

    /** Replays {@code trace} against real VoxelC streaming &amp; Arena components headlessly. */
    public static ReplayMetrics replay(StreamingTrace trace) {
        Objects.requireNonNull(trace, "trace");
        long wallStartNs = System.nanoTime();
        StreamingTrace.TraceHeader hdr = trace.header();
        NoOpArenaPoolBackend backend = new NoOpArenaPoolBackend();
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        scheduler.setMaxStreamingDistanceSections(hdr.renderDistance() + 1);
        ReusableBuffers bufs = new ReusableBuffers();

        try (VmaRegionArena arena = new VmaRegionArena(backend, hdr.toArenaCapacityConfig())) {
            arena.setEvictionListener(k -> scheduler.onArenaSectionEvicted(k.sx(), k.sy(), k.sz()));
            ReplayState st = new ReplayState(hdr, scheduler, arena, bufs);
            return st.run(trace, backend, wallStartNs);
        }
    }

    private static final class ReplayState {
        private final StreamingTrace.TraceHeader hdr;
        private final WorldStreamingScheduler scheduler;
        private final VmaRegionArena arena;
        private final ReusableBuffers bufs;
        private final Map<Long, Long> sectionMeshHints = new HashMap<>(8_192);

        private final long[] batchKeys = new long[WorldStreamingScheduler.MAX_POLL_BATCH];
        private final byte[] batchLods = new byte[WorldStreamingScheduler.MAX_POLL_BATCH];
        private final int[] batchFlags = new int[WorldStreamingScheduler.MAX_POLL_BATCH];
        private final long[] batchGens = new long[WorldStreamingScheduler.MAX_POLL_BATCH];
        private int[] visibleLod0SlotsScratch = new int[2_048];
        private long[] visibleLod0KeysScratch = new long[2_048];

        private double camX;
        private double camZ;
        private int camSecX;
        private int camSecZ;
        private float fwdX;
        private float fwdZ;

        private final Predicate<VmaRegionArena.SectionKey> inFrustumObj =
                k -> isInFrustum(k.sx(), k.sy(), k.sz());
        private final ToIntFunction<VmaRegionArena.SectionKey> chebyshevObj =
                k -> Math.max(Math.abs(k.sx() - camSecX), Math.abs(k.sz() - camSecZ));
        private final VmaRegionArena.SectionCoordPredicate inFrustumCoords = this::isInFrustum;
        private final VmaRegionArena.SectionCoordToInt chebyshevCoords =
                (sx, sy, sz) -> Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
        private final LongPredicate inFrustumNodeKey =
                nk ->
                        isInFrustum(
                                PackedNodeKey.originSectionX(nk),
                                PackedNodeKey.originSectionY(nk),
                                PackedNodeKey.originSectionZ(nk));

        ReplayState(
                StreamingTrace.TraceHeader hdr,
                WorldStreamingScheduler scheduler,
                VmaRegionArena arena,
                ReusableBuffers bufs) {
            this.hdr = hdr;
            this.scheduler = scheduler;
            this.arena = arena;
            this.bufs = bufs;
        }

        ReplayMetrics run(StreamingTrace trace, NoOpArenaPoolBackend backend, long wallStartNs) {
            int tickCount = trace.ticks().size();
            double[] tickMs = new double[tickCount];
            int warmupEnd = Math.min(tickCount / 4, 24);
            long steadyAllocStart = -1L;
            int steadyTicks = 0;

            int totalUploads = 0;
            int failedUploads = 0;
            int totalEvictions = 0;
            int readmittedCount = 0;
            int inFrustumLod0Evictions = 0;
            int peakResident = 0;
            double peakUtil = 0.0;
            int pauseTicks = 0;
            int curPauseStreak = 0;
            int maxPauseStreak = 0;

            for (int i = 0; i < tickCount; i++) {
                StreamingTrace.TraceTick tick = trace.ticks().get(i);
                if (i == warmupEnd) {
                    steadyAllocStart = currentThreadAllocatedBytes();
                }
                long tickStartNs = System.nanoTime();
                long frameIndex = i + 1L;
                arena.drainDeferredFrees(frameIndex);
                updateCamera(tick);
                applyEvents(tick);

                int visibleBefore = snapshotInFrustumLod0Slots();
                if (visibleBefore > 0) {
                    arena.touchSectionSlots(visibleLod0SlotsScratch, visibleBefore, frameIndex);
                }

                if (arena.isAdmissionPaused()) {
                    pauseTicks++;
                    curPauseStreak++;
                    maxPauseStreak = Math.max(maxPauseStreak, curPauseStreak);
                    totalEvictions +=
                            arena.evictPressureVictims(
                                    frameIndex, 64, inFrustumCoords, chebyshevCoords);
                } else {
                    curPauseStreak = 0;
                    if (scheduler.residency().pressureEvictedCount() > 0) {
                        readmittedCount += scheduler.readmitPressureEvicted(inFrustumNodeKey, 32);
                    }
                }

                int polled =
                        scheduler.pollNextBatch(
                                hdr.maxUploadsPerTick(),
                                batchKeys,
                                batchLods,
                                batchFlags,
                                batchGens);
                for (int b = 0; b < polled; b++) {
                    boolean ok = uploadPolledSection(batchKeys[b], batchLods[b], frameIndex);
                    if (ok) {
                        totalUploads++;
                    } else {
                        failedUploads++;
                    }
                }
                inFrustumLod0Evictions += countEvictedFromSnapshot(visibleBefore);

                tickMs[i] = (System.nanoTime() - tickStartNs) / 1_000_000.0;
                peakResident = Math.max(peakResident, arena.residentCount());
                peakUtil = Math.max(peakUtil, arena.maxPoolUtilization());
                if (i >= warmupEnd) {
                    steadyTicks++;
                }
            }

            long steadyAllocEnd = currentThreadAllocatedBytes();
            long allocPerTick =
                    (steadyAllocStart >= 0L
                                    && steadyAllocEnd >= steadyAllocStart
                                    && steadyTicks > 0)
                            ? (steadyAllocEnd - steadyAllocStart) / steadyTicks
                            : -1L;

            Arrays.sort(tickMs);
            double medianMs = tickCount == 0 ? 0.0 : tickMs[tickCount / 2];
            double p99Ms =
                    tickCount == 0
                            ? 0.0
                            : tickMs[Math.min(tickCount - 1, (int) (tickCount * 0.99))];
            long elapsedMs = (System.nanoTime() - wallStartNs) / 1_000_000L;
            int deadlockWindow = Math.max(24, (tickCount - warmupEnd) * 2 / 3);
            boolean permanentDeadlock =
                    tickCount >= 40
                            && arena.isAdmissionPaused()
                            && curPauseStreak >= deadlockWindow;
            boolean passed = inFrustumLod0Evictions == 0 && !permanentDeadlock;

            return new ReplayMetrics(
                    hdr.scenarioName(),
                    hdr.renderDistance(),
                    tickCount,
                    elapsedMs,
                    totalUploads,
                    failedUploads,
                    totalEvictions,
                    readmittedCount,
                    inFrustumLod0Evictions,
                    peakResident,
                    peakUtil,
                    pauseTicks,
                    maxPauseStreak,
                    arena.allocatedVoxelQuadSlots(),
                    backend.totalWrittenBytes(),
                    medianMs,
                    p99Ms,
                    allocPerTick,
                    arena.poolUtilizationSummary(),
                    passed);
        }

        private void updateCamera(StreamingTrace.TraceTick tick) {
            this.camX = tick.camX();
            this.camZ = tick.camZ();
            this.camSecX = Math.floorDiv((int) Math.floor(camX), 16);
            this.camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
            this.fwdX = tick.fwdX();
            this.fwdZ = tick.fwdZ();
            scheduler.updateCamera(tick.camX(), tick.camY(), tick.camZ(), tick.dtSeconds(), null);
            scheduler.updateCameraViewState(
                    null, tick.fwdX(), tick.fwdY(), tick.fwdZ(), tick.angularVelDegPerSec());
        }

        private void applyEvents(StreamingTrace.TraceTick tick) {
            for (StreamingTrace.TraceEvent e : tick.events()) {
                switch (e.kind()) {
                    case StreamingTrace.EVENT_CHUNK_LOAD -> {
                        scheduler.onChunkColumnLoaded(e.x(), e.z(), e.y(), e.argA());
                        scheduler.setColumnTopSectionY(e.x(), e.z(), e.argB());
                    }
                    case StreamingTrace.EVENT_CHUNK_UNLOAD -> {
                        scheduler.onChunkColumnUnloaded(e.x(), e.z(), e.y(), e.argA());
                        arena.evictChunkColumn(e.x(), e.z());
                        for (int sy = e.y(); sy <= e.argA(); sy++) {
                            sectionMeshHints.remove(PackedNodeKey.packLod0(e.x(), sy, e.z()));
                        }
                    }
                    case StreamingTrace.EVENT_SECTION_DIRTY -> {
                        long nk = PackedNodeKey.packLod0(e.x(), e.y(), e.z());
                        sectionMeshHints.put(nk, packMeshHint(e.argA(), e.argB(), e.flags()));
                        scheduler.onSectionDirty(
                                e.x(), e.y(), e.z(), WorldSectionResidencyTable.DIRTY_GEO);
                    }
                    default -> {
                        // Ignore unknown future event kinds gracefully
                    }
                }
            }
        }

        private boolean uploadPolledSection(long nodeKey, byte targetLod, long frameIndex) {
            int sx = PackedNodeKey.originSectionX(nodeKey);
            int sy = PackedNodeKey.originSectionY(nodeKey);
            int sz = PackedNodeKey.originSectionZ(nodeKey);
            long hint = sectionMeshHints.getOrDefault(nodeKey, packMeshHint(256, 16, 0));
            int vq = Math.clamp((int) (hint & 0xFFFFL), 1, MAX_SYNTH_VOXEL_QUADS);
            int gq = Math.clamp((int) ((hint >>> 16) & 0xFFFFL), 0, MAX_SYNTH_GENERAL_QUADS);
            int evFlags = (int) ((hint >>> 32) & 0xFFFFL);
            boolean uniform = StreamingTrace.isUniformLight(evFlags);
            int lod = Math.max(targetLod & 0x7, StreamingTrace.unpackLod(evFlags));
            if (lod >= 1) {
                gq = 0;
            }

            SectionUploadPayload.Builder builder =
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(sx, sy, sz),
                                    frameIndex,
                                    inFrustumObj,
                                    chebyshevObj)
                            .voxelQuads(bufs.voxelSlice(vq), vq)
                            .lightGrid(
                                    uniform
                                            ? bufs.uniformLightSlice()
                                            : bufs.nonUniformLightSlice())
                            .stream0Hints(
                                    uniform ? bufs.uniformHints(vq) : bufs.nonUniformHints(vq))
                            .lodLevel(lod);
            if (gq > 0) {
                builder.generalQuads(bufs.generalSlice(gq), gq);
            }
            VmaRegionArena.ResidentSection res = arena.uploadSection(builder.build());
            boolean uploaded = res != null;
            scheduler.onSectionUploadOutcome(sx, sy, sz, (byte) lod, uploaded, false);
            return uploaded;
        }

        private boolean isInFrustum(int sx, int sy, int sz) {
            double dx = (sx << 4) + 8.0 - camX;
            double dz = (sz << 4) + 8.0 - camZ;
            double distSq = dx * dx + dz * dz;
            if (distSq <= 48.0 * 48.0) {
                return true;
            }
            double invLen = 1.0 / Math.sqrt(distSq);
            return (dx * invLen * fwdX + dz * invLen * fwdZ) >= FRUSTUM_COS_HALF_FOV;
        }

        private int snapshotInFrustumLod0Slots() {
            int count = arena.activePrimaryCount();
            int[] slots = arena.activePrimarySlotsArray();
            long[] packed = arena.activePrimaryPackedPosLodArray();
            if (visibleLod0SlotsScratch.length < count) {
                int nextCap = Math.max(count, visibleLod0SlotsScratch.length * 2);
                visibleLod0SlotsScratch = new int[nextCap];
                visibleLod0KeysScratch = new long[nextCap];
            }
            int n = 0;
            for (int i = 0; i < count; i++) {
                long p = packed[i];
                if (VmaRegionArena.unpackPackedLod(p) == 0) {
                    int sx = VmaRegionArena.unpackPackedX(p);
                    int sy = VmaRegionArena.unpackPackedY(p);
                    int sz = VmaRegionArena.unpackPackedZ(p);
                    if (isInFrustum(sx, sy, sz)) {
                        visibleLod0SlotsScratch[n] = slots[i];
                        visibleLod0KeysScratch[n] = PackedNodeKey.packLod0(sx, sy, sz);
                        n++;
                    }
                }
            }
            return n;
        }

        private int countEvictedFromSnapshot(int snapshotCount) {
            int violations = 0;
            for (int i = 0; i < snapshotCount; i++) {
                long nk = visibleLod0KeysScratch[i];
                if (!arena.containsSection(
                        PackedNodeKey.originSectionX(nk),
                        PackedNodeKey.originSectionY(nk),
                        PackedNodeKey.originSectionZ(nk))) {
                    violations++;
                }
            }
            return violations;
        }

        private static long packMeshHint(int voxelQuads, int generalQuads, int flags) {
            return (voxelQuads & 0xFFFFL)
                    | ((generalQuads & 0xFFFFL) << 16)
                    | ((flags & 0xFFFFL) << 32);
        }
    }

    private static final class ReusableBuffers {
        private final ByteBuffer voxelBuf =
                ByteBuffer.allocate(MAX_SYNTH_VOXEL_QUADS * QuadData.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        private final ByteBuffer generalBuf =
                ByteBuffer.allocate(MAX_SYNTH_GENERAL_QUADS * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        private final ByteBuffer nonUniformLight =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        private final ByteBuffer uniformLight =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        private final SectionMetaLayout.LightUniformity uniformMeta =
                new SectionMetaLayout.LightUniformity(true, 0xF0);
        private final SectionMetaLayout.LightUniformity nonUniformMeta =
                new SectionMetaLayout.LightUniformity(false, 0);

        ReusableBuffers() {
            nonUniformLight.put(0, (byte) 0xF0);
            nonUniformLight.put(1, (byte) 0x0A);
            for (int i = 0; i < SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION; i++) {
                uniformLight.put(i, (byte) 0xF0);
            }
        }

        ByteBuffer voxelSlice(int quads) {
            return voxelBuf.slice(0, quads * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        }

        ByteBuffer generalSlice(int quads) {
            return generalBuf
                    .slice(0, quads * GeneralQuadLayout.BYTE_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN);
        }

        ByteBuffer nonUniformLightSlice() {
            return nonUniformLight.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        }

        ByteBuffer uniformLightSlice() {
            return uniformLight.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        }

        SectionMetaLayout.Stream0LayoutHints uniformHints(int vq) {
            return SectionMetaLayout.Stream0LayoutHints.of(
                    new int[] {vq, vq, vq, vq, vq, vq}, uniformMeta);
        }

        SectionMetaLayout.Stream0LayoutHints nonUniformHints(int vq) {
            return SectionMetaLayout.Stream0LayoutHints.of(
                    new int[] {vq, vq, vq, vq, vq, vq}, nonUniformMeta);
        }
    }

    private static final class NoOpArenaPoolBackend implements ArenaPoolBackend {
        private long totalWrittenBytes;

        @Override
        public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
            // Headless replay: no GPU buffer allocation required
        }

        @Override
        public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
            if (src != null) {
                totalWrittenBytes += src.remaining();
            }
        }

        @Override
        public void destroyAll() {
            // Nothing to release
        }

        long totalWrittenBytes() {
            return totalWrittenBytes;
        }
    }

    private static long currentThreadAllocatedBytes() {
        var mx = ManagementFactory.getThreadMXBean();
        if (mx instanceof com.sun.management.ThreadMXBean sunMx
                && sunMx.isThreadAllocatedMemorySupported()) {
            if (!sunMx.isThreadAllocatedMemoryEnabled()) {
                sunMx.setThreadAllocatedMemoryEnabled(true);
            }
            return sunMx.getCurrentThreadAllocatedBytes();
        }
        return -1L;
    }

    private static String sanitizeTsv(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
