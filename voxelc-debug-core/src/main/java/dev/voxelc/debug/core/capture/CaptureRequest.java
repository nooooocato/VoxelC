package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import java.util.List;
import java.util.Objects;

/** Immutable request parameters for arming a single cold-path GPU frame capture. */
public record CaptureRequest(
        String label,
        CapturePreset preset,
        boolean includeHand,
        String rawSlicePassId,
        EngineGraphResource rawSliceResource,
        long rawSliceByteOffset,
        long rawSliceByteLength,
        List<BufferSliceSpec> extraSlices) {
    /** Targeted buffer byte-range readback specification (for Arena X-ray and repro bundles). */
    public record BufferSliceSpec(
            String key, EngineGraphResource resource, long byteOffset, long byteLength) {
        public BufferSliceSpec {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("BufferSliceSpec key must not be blank");
            }
            Objects.requireNonNull(resource, "resource");
            if (byteOffset < 0L) {
                throw new IllegalArgumentException("byteOffset must be >= 0: " + byteOffset);
            }
            if (byteLength <= 0L) {
                throw new IllegalArgumentException("byteLength must be > 0: " + byteLength);
            }
        }
    }

    /** Backwards-compatible 7-arg constructor with no extra batch slices. */
    public CaptureRequest(
            String label,
            CapturePreset preset,
            boolean includeHand,
            String rawSlicePassId,
            EngineGraphResource rawSliceResource,
            long rawSliceByteOffset,
            long rawSliceByteLength) {
        this(
                label,
                preset,
                includeHand,
                rawSlicePassId,
                rawSliceResource,
                rawSliceByteOffset,
                rawSliceByteLength,
                List.of());
    }

    public CaptureRequest {
        label = (label == null || label.isBlank()) ? "capture" : label.trim();
        Objects.requireNonNull(preset, "preset");
        extraSlices = extraSlices != null ? List.copyOf(extraSlices) : List.of();
        if (rawSliceByteOffset < 0L) {
            throw new IllegalArgumentException(
                    "rawSliceByteOffset must be >= 0: " + rawSliceByteOffset);
        }
        if (rawSliceByteLength < 0L) {
            throw new IllegalArgumentException(
                    "rawSliceByteLength must be >= 0: " + rawSliceByteLength);
        }
        if (preset == CapturePreset.RAW_SLICE) {
            if (rawSlicePassId == null || rawSlicePassId.isBlank()) {
                throw new IllegalArgumentException("rawSlicePassId is required for RAW_SLICE");
            }
            if (rawSliceResource == null && extraSlices.isEmpty()) {
                throw new IllegalArgumentException(
                        "RAW_SLICE requires rawSliceResource or non-empty extraSlices");
            }
        }
    }

    /** Creates a {@link CapturePreset#SUMMARY} capture request. */
    public static CaptureRequest summary(String label, boolean includeHand) {
        return new CaptureRequest(
                label, CapturePreset.SUMMARY, includeHand, null, null, 0L, 0L, List.of());
    }

    /** Creates a zero-copy {@link CapturePreset#PROFILE_ONLY} timestamp profiling request. */
    public static CaptureRequest profileOnly(String label, boolean includeHand) {
        return new CaptureRequest(
                label, CapturePreset.PROFILE_ONLY, includeHand, null, null, 0L, 0L, List.of());
    }

    /** Creates a {@link CapturePreset#STAGE_STRIP} capture request. */
    public static CaptureRequest stageStrip(String label, boolean includeHand) {
        return new CaptureRequest(
                label, CapturePreset.STAGE_STRIP, includeHand, null, null, 0L, 0L, List.of());
    }

    /**
     * Creates a {@link CapturePreset#STAGE_STRIP} request plus extra targeted buffer slices on the
     * same frame.
     */
    public static CaptureRequest stageStripWithSlices(
            String label, boolean includeHand, List<BufferSliceSpec> extraSlices) {
        return new CaptureRequest(
                label, CapturePreset.STAGE_STRIP, includeHand, null, null, 0L, 0L, extraSlices);
    }

    /**
     * Creates a {@link CapturePreset#RAW_SLICE} capture request targeting one pass boundary and
     * resource range.
     */
    public static CaptureRequest rawSlice(
            String label,
            String passId,
            EngineGraphResource resource,
            long byteOffset,
            long byteLength) {
        return new CaptureRequest(
                label,
                CapturePreset.RAW_SLICE,
                false,
                passId,
                resource,
                byteOffset,
                byteLength,
                List.of());
    }

    /**
     * Creates a {@link CapturePreset#RAW_SLICE} batch request reading multiple targeted buffer
     * slices in one frame.
     */
    public static CaptureRequest multiSlices(
            String label, String passId, List<BufferSliceSpec> slices) {
        return new CaptureRequest(
                label, CapturePreset.RAW_SLICE, false, passId, null, 0L, 0L, slices);
    }
}
