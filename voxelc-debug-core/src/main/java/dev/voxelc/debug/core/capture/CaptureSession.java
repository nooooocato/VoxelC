package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Single-frame cold-path capture session spanning both {@code executeWorldFrame} and {@code
 * executeHandSubFrame}, owning dedicated host-cached staging slices until {@code N+3} completion
 * and retiring them through {@link CaptureStagingPool}.
 */
public final class CaptureSession {

    private record RecordedSlice(CaptureStagingPool.StagingBuffer staging, int byteLength) {}

    private final CaptureRequest request;
    private final CompletableFuture<CaptureSnapshot> future;
    private final Runnable onFrameBound;
    private final Map<CaptureStage, RecordedSlice> stageColors = new EnumMap<>(CaptureStage.class);
    private final Map<CaptureStage, RecordedSlice> stageDepths = new EnumMap<>(CaptureStage.class);
    private final Map<EngineGraphResource, RecordedSlice> phase1Buffers =
            new EnumMap<>(EngineGraphResource.class);
    private final Map<EngineGraphResource, RecordedSlice> phase2Buffers =
            new EnumMap<>(EngineGraphResource.class);
    private final Map<EngineGraphResource, RecordedSlice> handBuffers =
            new EnumMap<>(EngineGraphResource.class);
    private final Map<String, RecordedSlice> extraSlices = new LinkedHashMap<>();

    private long captureFrameIndex = -1L;
    private int width;
    private int height;
    private ComputeOutputTarget.ColorPrecision colorPrecision =
            ComputeOutputTarget.ColorPrecision.LDR_RGBA8;
    private int hiZMipCount;
    private boolean phase2Executed;
    private boolean handCaptured;
    private RecordedSlice visBufferSlice;
    private RecordedSlice hiZSlice;
    private RecordedSlice rawSlice;
    private CapturePassTimestampRecorder.TimestampSlot timestampSlot;
    private boolean completed;

    public CaptureSession(CaptureRequest request) {
        this(request, null);
    }

    public CaptureSession(CaptureRequest request, Runnable onFrameBound) {
        this.request = Objects.requireNonNull(request, "request");
        this.future = new CompletableFuture<>();
        this.onFrameBound = onFrameBound;
    }

    void runOnFrameBound() {
        if (onFrameBound != null) {
            onFrameBound.run();
        }
    }

    public CaptureRequest request() {
        return request;
    }

    public CompletableFuture<CaptureSnapshot> future() {
        return future;
    }

    public long captureFrameIndex() {
        return captureFrameIndex;
    }

    public boolean isBoundToFrame(long frameIndex) {
        return captureFrameIndex == frameIndex;
    }

    void bindFrame(
            long frameIndex,
            int width,
            int height,
            ComputeOutputTarget.ColorPrecision precision,
            int hiZMipCount) {
        this.captureFrameIndex = frameIndex;
        this.width = width;
        this.height = height;
        this.colorPrecision = Objects.requireNonNull(precision, "precision");
        this.hiZMipCount = hiZMipCount;
    }

    void setTimestampSlot(CapturePassTimestampRecorder.TimestampSlot slot) {
        this.timestampSlot = slot;
    }

    CapturePassTimestampRecorder.TimestampSlot timestampSlot() {
        return timestampSlot;
    }

    CapturePassTimestampRecorder.TimestampSlot takeTimestampSlot() {
        CapturePassTimestampRecorder.TimestampSlot slot = this.timestampSlot;
        this.timestampSlot = null;
        return slot;
    }

    void markPhase2Executed() {
        this.phase2Executed = true;
    }

    void markHandCaptured() {
        this.handCaptured = true;
    }

    boolean hasStageColor(CaptureStage stage) {
        return stageColors.containsKey(stage);
    }

    boolean hasVisBuffer() {
        return visBufferSlice != null;
    }

    boolean hasHiZ() {
        return hiZSlice != null;
    }

    boolean hasRawSlice() {
        return rawSlice != null || !extraSlices.isEmpty();
    }

    boolean hasExtraSlices() {
        return !extraSlices.isEmpty();
    }

    CaptureStagingPool.StagingBuffer acquireStageColorStaging(
            CaptureStage stage, long byteSize, CaptureStagingPool pool) {
        return acquireOrReuse(stageColors, stage, byteSize, pool);
    }

    CaptureStagingPool.StagingBuffer acquireStageDepthStaging(
            CaptureStage stage, long byteSize, CaptureStagingPool pool) {
        return acquireOrReuse(stageDepths, stage, byteSize, pool);
    }

    CaptureStagingPool.StagingBuffer acquirePhase1BufferStaging(
            EngineGraphResource res, long byteSize, CaptureStagingPool pool) {
        return acquireOrReuse(phase1Buffers, res, byteSize, pool);
    }

    CaptureStagingPool.StagingBuffer acquirePhase2BufferStaging(
            EngineGraphResource res, long byteSize, CaptureStagingPool pool) {
        return acquireOrReuse(phase2Buffers, res, byteSize, pool);
    }

    CaptureStagingPool.StagingBuffer acquireHandBufferStaging(
            EngineGraphResource res, long byteSize, CaptureStagingPool pool) {
        return acquireOrReuse(handBuffers, res, byteSize, pool);
    }

    CaptureStagingPool.StagingBuffer acquireVisBufferStaging(
            long byteSize, CaptureStagingPool pool) {
        visBufferSlice = acquireOrReuseSingle(visBufferSlice, byteSize, pool);
        return visBufferSlice.staging();
    }

    CaptureStagingPool.StagingBuffer acquireHiZStaging(long byteSize, CaptureStagingPool pool) {
        hiZSlice = acquireOrReuseSingle(hiZSlice, byteSize, pool);
        return hiZSlice.staging();
    }

    CaptureStagingPool.StagingBuffer acquireRawSliceStaging(
            long byteSize, CaptureStagingPool pool) {
        rawSlice = acquireOrReuseSingle(rawSlice, byteSize, pool);
        return rawSlice.staging();
    }

    CaptureStagingPool.StagingBuffer acquireExtraSliceStaging(
            String key, long byteSize, CaptureStagingPool pool) {
        int len = Math.toIntExact(byteSize);
        RecordedSlice existing = extraSlices.get(key);
        if (existing != null && existing.staging().byteSize() >= byteSize) {
            if (existing.byteLength() != len) {
                extraSlices.put(key, new RecordedSlice(existing.staging(), len));
            }
            return existing.staging();
        }
        if (existing != null) {
            pool.retire(existing.staging(), retireFrameIndex());
        }
        CaptureStagingPool.StagingBuffer buf = pool.allocate(byteSize);
        extraSlices.put(key, new RecordedSlice(buf, len));
        return buf;
    }

    CaptureSnapshot completeAndRetire(CaptureStagingPool pool, long currentFrameIndex) {
        return completeAndRetire(pool, currentFrameIndex, Map.of(), Map.of());
    }

    /**
     * Reads back all recorded staging buffers into an immutable {@link CaptureSnapshot}, completes
     * the session future, and retires all staging buffers into {@code pool}.
     */
    CaptureSnapshot completeAndRetire(
            CaptureStagingPool pool,
            long currentFrameIndex,
            Map<String, Double> worldSubPassTimingsMs,
            Map<String, Double> handSubPassTimingsMs) {
        CaptureSnapshot snapshot =
                extractAndRetire(
                        pool, currentFrameIndex, worldSubPassTimingsMs, handSubPassTimingsMs);
        if (snapshot != null) {
            future.complete(snapshot);
        }
        return snapshot;
    }

    /**
     * Extracts all recorded staging buffers and retires them into {@code pool} without invoking
     * {@link CompletableFuture#complete}, allowing callers to complete futures outside locks.
     */
    CaptureSnapshot extractAndRetire(
            CaptureStagingPool pool,
            long currentFrameIndex,
            Map<String, Double> worldSubPassTimingsMs,
            Map<String, Double> handSubPassTimingsMs) {
        if (completed) {
            return future.getNow(null);
        }
        completed = true;
        try {
            Map<CaptureStage, byte[]> colors = extractMap(stageColors, pool, currentFrameIndex);
            Map<CaptureStage, byte[]> depths = extractMap(stageDepths, pool, currentFrameIndex);
            Map<EngineGraphResource, byte[]> p1 =
                    extractMap(phase1Buffers, pool, currentFrameIndex);
            Map<EngineGraphResource, byte[]> p2 =
                    extractMap(phase2Buffers, pool, currentFrameIndex);
            Map<EngineGraphResource, byte[]> hand =
                    extractMap(handBuffers, pool, currentFrameIndex);

            RecordedSlice vis = visBufferSlice;
            visBufferSlice = null;
            byte[] visBytes = extractAndRetire(vis, pool, currentFrameIndex);

            RecordedSlice hiz = hiZSlice;
            hiZSlice = null;
            byte[] hiZBytes = extractAndRetire(hiz, pool, currentFrameIndex);

            RecordedSlice raw = rawSlice;
            rawSlice = null;
            byte[] rawBytes = extractAndRetire(raw, pool, currentFrameIndex);

            Map<String, byte[]> extra = extractStringMap(extraSlices, pool, currentFrameIndex);

            return new CaptureSnapshot(
                    request.label(),
                    request.preset(),
                    captureFrameIndex,
                    width,
                    height,
                    colorPrecision,
                    hiZMipCount,
                    phase2Executed,
                    handCaptured,
                    colors,
                    depths,
                    visBytes,
                    hiZBytes,
                    p1,
                    p2,
                    hand,
                    worldSubPassTimingsMs,
                    handSubPassTimingsMs,
                    request.rawSlicePassId(),
                    request.rawSliceResource(),
                    request.rawSliceByteOffset(),
                    rawBytes,
                    extra);
        } catch (RuntimeException ex) {
            retireAll(pool, currentFrameIndex);
            throw ex;
        }
    }

    /** Cancels an uncompleted session and retires any allocated staging buffers. */
    void cancelAndRetire(CaptureStagingPool pool, long currentFrameIndex, Throwable reason) {
        if (retireForCancellation(pool, currentFrameIndex)) {
            future.completeExceptionally(reason);
        }
    }

    /**
     * Marks the session cancelled and retires staging buffers without completing the future yet.
     */
    boolean retireForCancellation(CaptureStagingPool pool, long currentFrameIndex) {
        if (completed) {
            return false;
        }
        completed = true;
        retireAll(pool, currentFrameIndex);
        return true;
    }

    void completeFuture(CaptureSnapshot snapshot) {
        future.complete(snapshot);
    }

    void failFuture(Throwable reason) {
        future.completeExceptionally(reason);
    }

    private void retireAll(CaptureStagingPool pool, long currentFrameIndex) {
        retireMap(stageColors, pool, currentFrameIndex);
        retireMap(stageDepths, pool, currentFrameIndex);
        retireMap(phase1Buffers, pool, currentFrameIndex);
        retireMap(phase2Buffers, pool, currentFrameIndex);
        retireMap(handBuffers, pool, currentFrameIndex);
        retireMap(extraSlices, pool, currentFrameIndex);
        if (visBufferSlice != null) {
            pool.retire(visBufferSlice.staging(), currentFrameIndex);
            visBufferSlice = null;
        }
        if (hiZSlice != null) {
            pool.retire(hiZSlice.staging(), currentFrameIndex);
            hiZSlice = null;
        }
        if (rawSlice != null) {
            pool.retire(rawSlice.staging(), currentFrameIndex);
            rawSlice = null;
        }
    }

    private long retireFrameIndex() {
        return Math.max(0L, captureFrameIndex);
    }

    private RecordedSlice acquireOrReuseSingle(
            RecordedSlice existing, long byteSize, CaptureStagingPool pool) {
        int len = Math.toIntExact(byteSize);
        if (existing != null && existing.staging().byteSize() >= byteSize) {
            return existing.byteLength() == len
                    ? existing
                    : new RecordedSlice(existing.staging(), len);
        }
        if (existing != null) {
            pool.retire(existing.staging(), retireFrameIndex());
        }
        return new RecordedSlice(pool.allocate(byteSize), len);
    }

    private <K extends Enum<K>> CaptureStagingPool.StagingBuffer acquireOrReuse(
            Map<K, RecordedSlice> map, K key, long byteSize, CaptureStagingPool pool) {
        int len = Math.toIntExact(byteSize);
        RecordedSlice existing = map.get(key);
        if (existing != null && existing.staging().byteSize() >= byteSize) {
            if (existing.byteLength() != len) {
                map.put(key, new RecordedSlice(existing.staging(), len));
            }
            return existing.staging();
        }
        if (existing != null) {
            pool.retire(existing.staging(), retireFrameIndex());
        }
        CaptureStagingPool.StagingBuffer buf = pool.allocate(byteSize);
        map.put(key, new RecordedSlice(buf, len));
        return buf;
    }

    private static <K extends Enum<K>> Map<K, byte[]> extractMap(
            Map<K, RecordedSlice> src, CaptureStagingPool pool, long currentFrameIndex) {
        if (src.isEmpty()) {
            return Map.of();
        }
        Class<K> keyType = src.keySet().iterator().next().getDeclaringClass();
        Map<K, byte[]> out = new EnumMap<>(keyType);
        Iterator<Map.Entry<K, RecordedSlice>> it = src.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<K, RecordedSlice> entry = it.next();
            K key = entry.getKey();
            RecordedSlice slice = entry.getValue();
            it.remove();
            try {
                out.put(key, pool.invalidateAndRead(slice.staging(), slice.byteLength()));
            } finally {
                pool.retire(slice.staging(), currentFrameIndex);
            }
        }
        return out;
    }

    private static Map<String, byte[]> extractStringMap(
            Map<String, RecordedSlice> src, CaptureStagingPool pool, long currentFrameIndex) {
        if (src.isEmpty()) {
            return Map.of();
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        Iterator<Map.Entry<String, RecordedSlice>> it = src.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RecordedSlice> entry = it.next();
            String key = entry.getKey();
            RecordedSlice slice = entry.getValue();
            it.remove();
            try {
                out.put(key, pool.invalidateAndRead(slice.staging(), slice.byteLength()));
            } finally {
                pool.retire(slice.staging(), currentFrameIndex);
            }
        }
        return out;
    }

    private static <K> void retireMap(
            Map<K, RecordedSlice> src, CaptureStagingPool pool, long currentFrameIndex) {
        for (RecordedSlice slice : src.values()) {
            pool.retire(slice.staging(), currentFrameIndex);
        }
        src.clear();
    }

    private static byte[] extractAndRetire(
            RecordedSlice slice, CaptureStagingPool pool, long currentFrameIndex) {
        if (slice == null) {
            return null;
        }
        try {
            return pool.invalidateAndRead(slice.staging(), slice.byteLength());
        } finally {
            pool.retire(slice.staging(), currentFrameIndex);
        }
    }
}
