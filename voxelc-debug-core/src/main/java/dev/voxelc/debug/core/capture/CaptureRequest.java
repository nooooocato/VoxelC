package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import java.util.Objects;

/**
 * Immutable request parameters for arming a single cold-path GPU frame capture.
 *
 * @param label              human/agent label for the capture artifact directory
 * @param preset             capture preset ({@link CapturePreset#SUMMARY}, {@link CapturePreset#STAGE_STRIP}, {@link CapturePreset#RAW_SLICE})
 * @param includeHand        whether to keep the session open for the same frame's First-Person Hand sub-frame
 * @param rawSlicePassId     RenderGraph pass ID to sample after (required only for {@link CapturePreset#RAW_SLICE})
 * @param rawSliceResource   target GPU resource (required only for {@link CapturePreset#RAW_SLICE})
 * @param rawSliceByteOffset starting byte offset inside {@code rawSliceResource} ({@code >= 0})
 * @param rawSliceByteLength requested byte length ({@code > 0} for buffer slices; {@code 0} means full resource)
 */
public record CaptureRequest(
        String label,
        CapturePreset preset,
        boolean includeHand,
        String rawSlicePassId,
        EngineGraphResource rawSliceResource,
        long rawSliceByteOffset,
        long rawSliceByteLength
) {
    public CaptureRequest {
        label = (label == null || label.isBlank()) ? "capture" : label.trim();
        Objects.requireNonNull(preset, "preset");
        if (rawSliceByteOffset < 0L) {
            throw new IllegalArgumentException("rawSliceByteOffset must be >= 0: " + rawSliceByteOffset);
        }
        if (rawSliceByteLength < 0L) {
            throw new IllegalArgumentException("rawSliceByteLength must be >= 0: " + rawSliceByteLength);
        }
        if (preset == CapturePreset.RAW_SLICE) {
            if (rawSlicePassId == null || rawSlicePassId.isBlank()) {
                throw new IllegalArgumentException("rawSlicePassId is required for RAW_SLICE");
            }
            Objects.requireNonNull(rawSliceResource, "rawSliceResource");
        }
    }

    /** Creates a {@link CapturePreset#SUMMARY} capture request. */
    public static CaptureRequest summary(String label, boolean includeHand) {
        return new CaptureRequest(label, CapturePreset.SUMMARY, includeHand, null, null, 0L, 0L);
    }

    /** Creates a {@link CapturePreset#STAGE_STRIP} capture request. */
    public static CaptureRequest stageStrip(String label, boolean includeHand) {
        return new CaptureRequest(label, CapturePreset.STAGE_STRIP, includeHand, null, null, 0L, 0L);
    }

    /** Creates a {@link CapturePreset#RAW_SLICE} capture request targeting one pass boundary and resource range. */
    public static CaptureRequest rawSlice(
            String label,
            String passId,
            EngineGraphResource resource,
            long byteOffset,
            long byteLength
    ) {
        return new CaptureRequest(label, CapturePreset.RAW_SLICE, false, passId, resource, byteOffset, byteLength);
    }
}
