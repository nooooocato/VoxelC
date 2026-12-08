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
 * @param structs           reflected buffer-backed GPU struct layouts with field offsets and strides
 */
public record ShaderReflection(
        List<DescriptorBinding> bindings,
        List<SpecConstant> specConstants,
        List<Integer> workgroupSize,
        int sharedMemoryBytes,
        List<StructLayout> structs) {

    private static final ShaderReflection EMPTY =
            new ShaderReflection(List.of(), List.of(), List.of(), 0, List.of());

    /** Backward-compatible 4-argument constructor omitting struct layouts. */
    public ShaderReflection(
            List<DescriptorBinding> bindings,
            List<SpecConstant> specConstants,
            List<Integer> workgroupSize,
            int sharedMemoryBytes) {
        this(bindings, specConstants, workgroupSize, sharedMemoryBytes, List.of());
    }

    public ShaderReflection {
        bindings = List.copyOf(Objects.requireNonNull(bindings, "bindings"));
        specConstants = List.copyOf(Objects.requireNonNull(specConstants, "specConstants"));
        workgroupSize = List.copyOf(Objects.requireNonNull(workgroupSize, "workgroupSize"));
        structs = List.copyOf(Objects.requireNonNull(structs, "structs"));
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

    /**
     * Matrix memory layout order extracted from SPIR-V {@code OpMemberDecorate} ({@code wc == 4}).
     */
    public enum MatrixOrder {
        NONE,
        ROW_MAJOR,
        COL_MAJOR
    }

    /**
     * Reflected member field inside a GPU struct.
     *
     * @param index        0-based member index
     * @param name         member symbol name from {@code OpMemberName} (or fallback {@code field_N})
     * @param offset       byte offset from {@code OpMemberDecorate Offset}
     * @param sizeBytes    member byte size
     * @param matrixOrder  reflected matrix storage order ({@link MatrixOrder#NONE} for non-matrices)
     * @param matrixStride reflected {@code MatrixStride} in bytes ({@code 0} when undecorated)
     */
    public record StructField(
            int index,
            String name,
            int offset,
            int sizeBytes,
            MatrixOrder matrixOrder,
            int matrixStride
    ) {
        public StructField {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(matrixOrder, "matrixOrder");
        }

        /** Backwards-compatible constructor for non-matrix fields. */
        public StructField(int index, String name, int offset, int sizeBytes) {
            this(index, name, offset, sizeBytes, MatrixOrder.NONE, 0);
        }
    }

    /**
     * Reflected GPU struct layout extracted from SPIR-V {@code OpTypeStruct}, {@code OpMemberDecorate Offset},
     * and {@code OpDecorate ArrayStride}.
     *
     * @param name           struct symbol name from {@code OpName}
     * @param arrayStride    reflected {@code ArrayStride} in bytes ({@code 0} if not array-backed)
     * @param memberBytesSum sum of reflected member payload byte sizes
     * @param fields         ordered list of struct fields
     */
    public record StructLayout(String name, int arrayStride, int memberBytesSum, List<StructField> fields) {
        public StructLayout {
            Objects.requireNonNull(name, "name");
            fields = List.copyOf(Objects.requireNonNull(fields, "fields"));
        }

        /** Returns padding bytes inside {@code arrayStride}, or {@code 0} if not array-backed. */
        public int paddingBytes() {
            return arrayStride > 0 ? Math.max(0, arrayStride - memberBytesSum) : 0;
        }

        /** Returns fraction of {@code arrayStride} consumed by alignment padding ({@code [0.0, 1.0]}). */
        public double paddingWasteRatio() {
            return arrayStride > 0 ? (double) paddingBytes() / arrayStride : 0.0;
        }
    }
}
