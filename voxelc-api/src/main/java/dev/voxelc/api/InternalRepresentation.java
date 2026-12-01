package dev.voxelc.api;

import java.util.Objects;

/**
 * Immutable driver internal representation (ISA/ASM or intermediate IR) from
 * {@code VK_KHR_pipeline_executable_properties}.
 *
 * @param name        representation name (e.g. {@code "ISA"}, {@code "AMDIL"}, {@code "SASS"})
 * @param description driver-provided description
 * @param isText      {@code true} when {@link #text()} holds human-readable text
 * @param text        decoded text representation when {@code isText} is {@code true}, else empty
 * @param data        defensive copy of raw bytes
 */
public record InternalRepresentation(
        String name,
        String description,
        boolean isText,
        String text,
        byte[] data
) {
    public InternalRepresentation {
        name = Objects.requireNonNullElse(name, "");
        description = Objects.requireNonNullElse(description, "");
        text = Objects.requireNonNullElse(text, "");
        data = data == null ? new byte[0] : data.clone();
    }

    /**
     * Returns a defensive copy of the raw representation bytes.
     *
     * @return raw bytes
     */
    @Override
    public byte[] data() {
        return data.clone();
    }
}
