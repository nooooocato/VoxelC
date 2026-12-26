package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable CPU-side snapshot materialized from host-cached VMA staging buffers once {@code
 * currentFrameIndex >= captureFrameIndex + completionDelayFrames} (default N+3).
 */
public final class CaptureSnapshot {

    private final String label;
    private final CapturePreset preset;
    private final long captureFrameIndex;
    private final int width;
    private final int height;
    private final ComputeOutputTarget.ColorPrecision colorPrecision;
    private final int hiZMipCount;
    private final boolean phase2Executed;
    private final boolean handCaptured;
    private final Map<CaptureStage, byte[]> stageColors;
    private final Map<CaptureStage, byte[]> stageDepths;
    private final byte[] visBufferBytes;
    private final byte[] hiZMipBytes;
    private final Map<EngineGraphResource, byte[]> phase1Buffers;
    private final Map<EngineGraphResource, byte[]> phase2Buffers;
    private final Map<EngineGraphResource, byte[]> handBuffers;
    private final Map<String, Double> worldSubPassTimingsMs;
    private final Map<String, Double> handSubPassTimingsMs;
    private final String rawSlicePassId;
    private final EngineGraphResource rawSliceResource;
    private final long rawSliceByteOffset;
    private final byte[] rawSliceBytes;
    private final Map<String, byte[]> extraSlices;

    public CaptureSnapshot(
            String label,
            CapturePreset preset,
            long captureFrameIndex,
            int width,
            int height,
            ComputeOutputTarget.ColorPrecision colorPrecision,
            int hiZMipCount,
            boolean phase2Executed,
            boolean handCaptured,
            Map<CaptureStage, byte[]> stageColors,
            Map<CaptureStage, byte[]> stageDepths,
            byte[] visBufferBytes,
            byte[] hiZMipBytes,
            Map<EngineGraphResource, byte[]> phase1Buffers,
            Map<EngineGraphResource, byte[]> phase2Buffers,
            String rawSlicePassId,
            EngineGraphResource rawSliceResource,
            long rawSliceByteOffset,
            byte[] rawSliceBytes) {
        this(
                label,
                preset,
                captureFrameIndex,
                width,
                height,
                colorPrecision,
                hiZMipCount,
                phase2Executed,
                handCaptured,
                stageColors,
                stageDepths,
                visBufferBytes,
                hiZMipBytes,
                phase1Buffers,
                phase2Buffers,
                Map.of(),
                Map.of(),
                Map.of(),
                rawSlicePassId,
                rawSliceResource,
                rawSliceByteOffset,
                rawSliceBytes,
                Map.of());
    }

    public CaptureSnapshot(
            String label,
            CapturePreset preset,
            long captureFrameIndex,
            int width,
            int height,
            ComputeOutputTarget.ColorPrecision colorPrecision,
            int hiZMipCount,
            boolean phase2Executed,
            boolean handCaptured,
            Map<CaptureStage, byte[]> stageColors,
            Map<CaptureStage, byte[]> stageDepths,
            byte[] visBufferBytes,
            byte[] hiZMipBytes,
            Map<EngineGraphResource, byte[]> phase1Buffers,
            Map<EngineGraphResource, byte[]> phase2Buffers,
            String rawSlicePassId,
            EngineGraphResource rawSliceResource,
            long rawSliceByteOffset,
            byte[] rawSliceBytes,
            Map<String, byte[]> extraSlices) {
        this(
                label,
                preset,
                captureFrameIndex,
                width,
                height,
                colorPrecision,
                hiZMipCount,
                phase2Executed,
                handCaptured,
                stageColors,
                stageDepths,
                visBufferBytes,
                hiZMipBytes,
                phase1Buffers,
                phase2Buffers,
                Map.of(),
                Map.of(),
                Map.of(),
                rawSlicePassId,
                rawSliceResource,
                rawSliceByteOffset,
                rawSliceBytes,
                extraSlices);
    }

    public CaptureSnapshot(
            String label,
            CapturePreset preset,
            long captureFrameIndex,
            int width,
            int height,
            ComputeOutputTarget.ColorPrecision colorPrecision,
            int hiZMipCount,
            boolean phase2Executed,
            boolean handCaptured,
            Map<CaptureStage, byte[]> stageColors,
            Map<CaptureStage, byte[]> stageDepths,
            byte[] visBufferBytes,
            byte[] hiZMipBytes,
            Map<EngineGraphResource, byte[]> phase1Buffers,
            Map<EngineGraphResource, byte[]> phase2Buffers,
            Map<EngineGraphResource, byte[]> handBuffers,
            Map<String, Double> worldSubPassTimingsMs,
            Map<String, Double> handSubPassTimingsMs,
            String rawSlicePassId,
            EngineGraphResource rawSliceResource,
            long rawSliceByteOffset,
            byte[] rawSliceBytes,
            Map<String, byte[]> extraSlices) {
        this.label = Objects.requireNonNull(label, "label");
        this.preset = Objects.requireNonNull(preset, "preset");
        this.captureFrameIndex = captureFrameIndex;
        this.width = width;
        this.height = height;
        this.colorPrecision = Objects.requireNonNull(colorPrecision, "colorPrecision");
        this.hiZMipCount = hiZMipCount;
        this.phase2Executed = phase2Executed;
        this.handCaptured = handCaptured;
        this.stageColors = copyStageMap(stageColors);
        this.stageDepths = copyStageMap(stageDepths);
        this.visBufferBytes = visBufferBytes;
        this.hiZMipBytes = hiZMipBytes;
        this.phase1Buffers = copyResourceMap(phase1Buffers);
        this.phase2Buffers = copyResourceMap(phase2Buffers);
        this.handBuffers = copyResourceMap(handBuffers);
        this.worldSubPassTimingsMs =
                (worldSubPassTimingsMs == null || worldSubPassTimingsMs.isEmpty())
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(worldSubPassTimingsMs));
        this.handSubPassTimingsMs =
                (handSubPassTimingsMs == null || handSubPassTimingsMs.isEmpty())
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(handSubPassTimingsMs));
        this.rawSlicePassId = rawSlicePassId;
        this.rawSliceResource = rawSliceResource;
        this.rawSliceByteOffset = rawSliceByteOffset;
        this.rawSliceBytes = rawSliceBytes;
        this.extraSlices =
                (extraSlices == null || extraSlices.isEmpty())
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(extraSlices));
    }

    public String label() {
        return label;
    }

    public CapturePreset preset() {
        return preset;
    }

    public long captureFrameIndex() {
        return captureFrameIndex;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public ComputeOutputTarget.ColorPrecision colorPrecision() {
        return colorPrecision;
    }

    public int hiZMipCount() {
        return hiZMipCount;
    }

    public boolean phase2Executed() {
        return phase2Executed;
    }

    public boolean handCaptured() {
        return handCaptured;
    }

    public byte[] stageColor(CaptureStage stage) {
        return stageColors.get(stage);
    }

    public byte[] stageDepth(CaptureStage stage) {
        return stageDepths.get(stage);
    }

    public Map<CaptureStage, byte[]> stageColors() {
        return stageColors;
    }

    public Map<CaptureStage, byte[]> stageDepths() {
        return stageDepths;
    }

    public byte[] visBufferBytes() {
        return visBufferBytes;
    }

    public byte[] hiZMipBytes() {
        return hiZMipBytes;
    }

    public Map<EngineGraphResource, byte[]> phase1Buffers() {
        return phase1Buffers;
    }

    public Map<EngineGraphResource, byte[]> phase2Buffers() {
        return phase2Buffers;
    }

    public Map<EngineGraphResource, byte[]> handBuffers() {
        return handBuffers;
    }

    public Map<String, Double> worldSubPassTimingsMs() {
        return worldSubPassTimingsMs;
    }

    public Map<String, Double> handSubPassTimingsMs() {
        return handSubPassTimingsMs;
    }

    public String rawSlicePassId() {
        return rawSlicePassId;
    }

    public EngineGraphResource rawSliceResource() {
        return rawSliceResource;
    }

    public long rawSliceByteOffset() {
        return rawSliceByteOffset;
    }

    public byte[] rawSliceBytes() {
        return rawSliceBytes;
    }

    public byte[] extraSlice(String key) {
        return extraSlices.get(key);
    }

    public Map<String, byte[]> extraSlices() {
        return extraSlices;
    }

    private static Map<CaptureStage, byte[]> copyStageMap(Map<CaptureStage, byte[]> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new EnumMap<>(src));
    }

    private static Map<EngineGraphResource, byte[]> copyResourceMap(
            Map<EngineGraphResource, byte[]> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new EnumMap<>(src));
    }
}
