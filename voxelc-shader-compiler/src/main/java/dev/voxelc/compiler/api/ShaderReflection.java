package dev.voxelc.compiler.api;

import java.util.List;
import java.util.Objects;

/**
 * Static reflection metadata extracted from a compiled shader artifact.
 *
 * @param bindings          descriptor set bindings referenced by the entry point
 * @param specConstants     specialization constant IDs declared in the shader
 * @param workgroupSize     compute workgroup dimensions {@code [x, y, z]}, or empty if non-compute
 * @param sharedMemoryBytes estimated static workgroup shared memory in bytes
 */
public record ShaderReflection(
        List<DescriptorBinding> bindings,
        List<SpecConstant> specConstants,
        List<Integer> workgroupSize,
        int sharedMemoryBytes) {

    private static final ShaderReflection EMPTY = new ShaderReflection(List.of(), List.of(), List.of(), 0);

    public ShaderReflection {
        bindings = List.copyOf(Objects.requireNonNull(bindings, "bindings"));
        specConstants = List.copyOf(Objects.requireNonNull(specConstants, "specConstants"));
        workgroupSize = List.copyOf(Objects.requireNonNull(workgroupSize, "workgroupSize"));
        if (sharedMemoryBytes < 0) {
            throw new IllegalArgumentException("sharedMemoryBytes must be >= 0");
        }
    }

    /**
     * Returns an empty reflection record.
     *
     * @return empty reflection
     */
    public static ShaderReflection empty() {
        return EMPTY;
    }

    /**
     * Descriptor binding metadata.
     *
     * @param set     descriptor set index
     * @param binding binding index within the set
     * @param name    symbol name if available, or empty string
     * @param kind    descriptor kind (e.g. {@code STORAGE_BUFFER}, {@code STORAGE_IMAGE}, {@code SAMPLED_IMAGE})
     */
    public record DescriptorBinding(int set, int binding, String name, String kind) {
        public DescriptorBinding {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
        }
    }

    /**
     * Specialization constant metadata.
     *
     * @param constantId Vulkan {@code SpecId} / {@code [[vk::constant_id(N)]]}
     * @param name       symbol name if available, or empty string
     * @param type       scalar type name (e.g. {@code u32}, {@code i32}, {@code f32}, {@code bool})
     */
    public record SpecConstant(int constantId, String name, String type) {
        public SpecConstant {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }
    }
}
