package dev.voxelc.testutil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.inspect.SpirvInspector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Binary SPIR-V parser and JUnit 5 assertion helpers for verifying shader layout contracts.
 *
 * <p>Parses SPIR-V binary instructions directly (no external disassembler dependency) to validate
 * header magic/version, capabilities, and {@code OpDecorate ... ArrayStride} byte strides for
 * {@code std430} storage buffers.
 */
public final class SpirvTestAssertions {

    /** Standard SPIR-V binary magic number (little-endian). */
    public static final int SPIRV_MAGIC = 0x07230203;

    /** SPIR-V header size in 32-bit words. */
    private static final int HEADER_WORDS = 5;

    /** SPIR-V opcode {@code OpName}. */
    private static final int OP_NAME = 5;

    /** SPIR-V opcode {@code OpEntryPoint}. */
    private static final int OP_ENTRY_POINT = 15;

    /** SPIR-V opcode {@code OpCapability}. */
    private static final int OP_CAPABILITY = 17;

    /** SPIR-V opcode {@code OpTypeImage}. */
    private static final int OP_TYPE_IMAGE = 25;

    /** SPIR-V opcode {@code OpTypeSampledImage}. */
    private static final int OP_TYPE_SAMPLED_IMAGE = 27;

    /** SPIR-V opcode {@code OpTypeArray}. */
    private static final int OP_TYPE_ARRAY = 28;

    /** SPIR-V opcode {@code OpTypeRuntimeArray}. */
    private static final int OP_TYPE_RUNTIME_ARRAY = 29;

    /** SPIR-V opcode {@code OpTypeStruct}. */
    private static final int OP_TYPE_STRUCT = 30;

    /** SPIR-V opcode {@code OpTypePointer}. */
    private static final int OP_TYPE_POINTER = 32;

    /** SPIR-V opcode {@code OpVariable}. */
    private static final int OP_VARIABLE = 59;

    /** SPIR-V opcode {@code OpAccessChain}. */
    private static final int OP_ACCESS_CHAIN = 65;

    /** SPIR-V opcode {@code OpInBoundsAccessChain}. */
    private static final int OP_IN_BOUNDS_ACCESS_CHAIN = 66;

    /** SPIR-V opcode {@code OpPtrAccessChain}. */
    private static final int OP_PTR_ACCESS_CHAIN = 67;

    /** SPIR-V opcode {@code OpDecorate}. */
    private static final int OP_DECORATE = 71;

    /** SPIR-V opcode {@code OpMemberDecorate}. */
    private static final int OP_MEMBER_DECORATE = 72;

    /** SPIR-V capability {@code DotProductInputAllKHR} (SPV_KHR_integer_dot_product). */
    public static final int CAPABILITY_DOT_PRODUCT_INPUT_ALL_KHR = 6016;

    /** SPIR-V capability {@code DotProductInput4x8BitKHR} (unpacked 4x8-bit vector). */
    public static final int CAPABILITY_DOT_PRODUCT_INPUT_4X8BIT_KHR = 6017;

    /** SPIR-V capability {@code DotProductInput4x8BitPackedKHR} (packed 32-bit DP4A). */
    public static final int CAPABILITY_DOT_PRODUCT_INPUT_4X8BIT_PACKED_KHR = 6018;

    /** SPIR-V capability {@code DotProductKHR} (SPV_KHR_integer_dot_product). */
    public static final int CAPABILITY_DOT_PRODUCT_KHR = 6019;

    /** SPIR-V opcode {@code OpSDot} / {@code OpSDotKHR}. */
    public static final int OP_S_DOT = 4450;

    /** SPIR-V opcode {@code OpUDot} / {@code OpUDotKHR}. */
    public static final int OP_U_DOT = 4451;

    /** SPIR-V opcode {@code OpSUDot} / {@code OpSUDotKHR}. */
    public static final int OP_SU_DOT = 4452;

    /** SPIR-V opcode {@code OpGroupNonUniformPartitionNV} (SPV_NV_shader_subgroup_partitioned). */
    public static final int OP_GROUP_NON_UNIFORM_PARTITION_NV = 5296;

    /** SPIR-V capability {@code GroupNonUniformPartitionedNV}. */
    public static final int CAPABILITY_GROUP_NON_UNIFORM_PARTITIONED_NV = 5297;

    /** SPIR-V opcode {@code OpAtomicUMax}. */
    private static final int OP_ATOMIC_U_MAX = 239;

    /** SPIR-V decoration {@code SpecId}. */
    private static final int DECORATION_SPEC_ID = 1;

    /**
     * SPIR-V decoration {@code BufferBlock} (legacy SPIR-V 1.0 SSBO marker on Uniform storage
     * class).
     */
    private static final int DECORATION_BUFFER_BLOCK = 3;

    /** SPIR-V decoration {@code ArrayStride}. */
    private static final int DECORATION_ARRAY_STRIDE = 6;

    /** SPIR-V decoration {@code BuiltIn}. */
    private static final int DECORATION_BUILT_IN = 11;

    /** SPIR-V BuiltIn {@code SubgroupSize}. */
    public static final int BUILT_IN_SUBGROUP_SIZE = 36;

    /** SPIR-V decoration {@code NonWritable}. */
    private static final int DECORATION_NON_WRITABLE = 24;

    /** SPIR-V decoration {@code Binding}. */
    private static final int DECORATION_BINDING = 33;

    /** SPIR-V decoration {@code DescriptorSet}. */
    private static final int DECORATION_DESCRIPTOR_SET = 34;

    /**
     * SPIR-V storage class {@code Uniform} (UBO with {@code Block}, or legacy SSBO with {@code
     * BufferBlock}).
     */
    private static final int STORAGE_CLASS_UNIFORM = 2;

    /** SPIR-V storage class {@code Workgroup}. */
    private static final int STORAGE_CLASS_WORKGROUP = 4;

    /** SPIR-V storage class {@code StorageBuffer}. */
    private static final int STORAGE_CLASS_STORAGE_BUFFER = 12;

    /** Descriptor kind inferred directly from SPIR-V variable/type declarations. */
    public enum SpirvDescriptorKind {
        STORAGE_BUFFER,
        UNIFORM_BUFFER,
        COMBINED_IMAGE_SAMPLER,
        STORAGE_IMAGE
    }

    private SpirvTestAssertions() {}

    /**
     * Asserts that {@code spirv} is a structurally valid little-endian SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     */
    public static void assertValidSpirv(byte[] spirv) {
        assertNotNull(spirv, "SPIR-V bytecode must not be null");
        assertTrue(
                spirv.length >= HEADER_WORDS * Integer.BYTES,
                "SPIR-V bytecode shorter than 20-byte header: " + spirv.length);
        assertEquals(
                0,
                spirv.length % Integer.BYTES,
                "SPIR-V bytecode length must be a multiple of 4 bytes: " + spirv.length);

        int[] words = toWords(spirv);
        assertEquals(
                SPIRV_MAGIC, words[0], "Invalid SPIR-V magic: 0x" + Integer.toHexString(words[0]));

        int index = HEADER_WORDS;
        while (index < words.length) {
            int wordCount = words[index] >>> 16;
            assertTrue(wordCount >= 1, "Invalid SPIR-V instruction wordCount=0 at word " + index);
            assertTrue(
                    index + wordCount <= words.length,
                    "Truncated SPIR-V instruction at word "
                            + index
                            + " (wordCount="
                            + wordCount
                            + ")");
            index += wordCount;
        }
    }

    /**
     * Extracts all {@code OpEntryPoint} names from a SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     * @return set of entry point names
     */
    public static Set<String> extractEntryPointNames(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Set<String> names = new HashSet<>();
        int index = HEADER_WORDS;
        while (index < words.length) {
            int word0 = words[index];
            int wordCount = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (opcode == OP_ENTRY_POINT && wordCount >= 4) {
                names.add(decodeSpirvString(words, index + 3, wordCount - 3));
            }
            index += wordCount;
        }
        return names;
    }

    /**
     * Asserts that the SPIR-V header version is at least {@code major.minor}.
     *
     * @param spirv compiled SPIR-V bytes
     * @param major expected minimum major version
     * @param minor expected minimum minor version
     */
    public static void assertSpirvVersionAtLeast(byte[] spirv, int major, int minor) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        int actualVersion = words[1];
        int actualMajor = (actualVersion >>> 16) & 0xFF;
        int actualMinor = (actualVersion >>> 8) & 0xFF;
        int minVersion = (major << 16) | (minor << 8);
        assertTrue(
                actualVersion >= minVersion,
                "Expected SPIR-V >= "
                        + major
                        + "."
                        + minor
                        + " but got "
                        + actualMajor
                        + "."
                        + actualMinor);
    }

    /**
     * Extracts all {@code OpDecorate ... ArrayStride <stride>} values from a SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable set of all {@code ArrayStride} values present
     */
    public static Set<Integer> extractArrayStrides(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Set<Integer> strides = new HashSet<>();

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            if (opcode == OP_DECORATE && wordCount >= 4) {
                int decoration = words[index + 2];
                if (decoration == DECORATION_ARRAY_STRIDE) {
                    strides.add(words[index + 3]);
                }
            }
            index += wordCount;
        }
        return Set.copyOf(strides);
    }

    /**
     * Extracts a mapping of element struct name (from {@code OpName}) to {@code ArrayStride} for
     * every {@code OpTypeRuntimeArray} / {@code OpTypeArray} whose element type has a name.
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable map of struct name to byte stride
     */
    public static Map<String, Integer> extractNamedStructArrayStrides(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);

        Map<Integer, String> namesById = new HashMap<>();
        Map<Integer, Integer> arrayElementById = new HashMap<>();
        Map<Integer, Integer> strideByArrayId = new HashMap<>();

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;

            switch (opcode) {
                case OP_NAME -> {
                    if (wordCount >= 3) {
                        int targetId = words[index + 1];
                        namesById.put(targetId, decodeSpirvString(words, index + 2, wordCount - 2));
                    }
                }
                case OP_TYPE_ARRAY, OP_TYPE_RUNTIME_ARRAY -> {
                    if (wordCount >= 3) {
                        arrayElementById.put(words[index + 1], words[index + 2]);
                    }
                }
                case OP_DECORATE -> {
                    if (wordCount >= 4 && words[index + 2] == DECORATION_ARRAY_STRIDE) {
                        strideByArrayId.put(words[index + 1], words[index + 3]);
                    }
                }
                default -> {
                    // Other instructions not needed for ArrayStride extraction.
                }
            }
            index += wordCount;
        }

        Map<String, Integer> result = new HashMap<>();
        for (Map.Entry<Integer, Integer> entry : strideByArrayId.entrySet()) {
            Integer elementTypeId = arrayElementById.get(entry.getKey());
            if (elementTypeId != null) {
                String structName = namesById.get(elementTypeId);
                if (structName != null && !structName.isEmpty()) {
                    result.put(structName, entry.getValue());
                }
            }
        }
        return Map.copyOf(result);
    }

    /**
     * Extracts all {@code OpCapability} enum values declared in a SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable set of SPIR-V capability IDs
     */
    public static Set<Integer> extractCapabilities(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Set<Integer> caps = new HashSet<>();

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            if (opcode == OP_CAPABILITY && wordCount >= 2) {
                caps.add(words[index + 1]);
            }
            index += wordCount;
        }
        return Set.copyOf(caps);
    }

    /**
     * Asserts that every expected {@code ArrayStride} value is present in the SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     * @param expectedStrides expected byte strides
     */
    public static void assertContainsArrayStrides(byte[] spirv, int... expectedStrides) {
        Objects.requireNonNull(expectedStrides, "expectedStrides");
        Set<Integer> actual = extractArrayStrides(spirv);
        for (int expected : expectedStrides) {
            assertTrue(
                    actual.contains(expected),
                    "Missing expected SPIR-V ArrayStride="
                            + expected
                            + " (actual strides="
                            + actual
                            + ")");
        }
    }

    /**
     * Asserts that the named struct's array decoration has the exact expected {@code ArrayStride}.
     *
     * @param spirv compiled SPIR-V bytes
     * @param structName struct name emitted in {@code OpName}
     * @param expectedStride expected {@code std430} byte stride
     */
    public static void assertStructArrayStride(
            byte[] spirv, String structName, int expectedStride) {
        Map<String, Integer> named = extractNamedStructArrayStrides(spirv);
        Integer actual = named.get(structName);
        if (actual == null) {
            // Slang may suffix struct names (e.g. "QuadData_std430") under std430 layout.
            for (Map.Entry<String, Integer> entry : named.entrySet()) {
                if (entry.getKey().startsWith(structName + "_")) {
                    actual = entry.getValue();
                    break;
                }
            }
        }
        assertNotNull(
                actual,
                "Struct '" + structName + "' not found in SPIR-V ArrayStride table: " + named);
        assertEquals(
                expectedStride,
                actual.intValue(),
                "ArrayStride mismatch for struct '" + structName + "'");
    }

    /**
     * Asserts that a standalone uniform-block struct ({@code ConstantBuffer<T>}) exists in SPIR-V
     * reflection and spans exactly {@code expectedBytes} bytes based on its member offsets and
     * sizes.
     *
     * @param spirv compiled SPIR-V bytes
     * @param structName struct name emitted in {@code OpName}
     * @param expectedBytes expected uniform block byte size
     */
    public static void assertUniformBlockSize(byte[] spirv, String structName, int expectedBytes) {
        ShaderReflection reflection = SpirvInspector.inspect(spirv);
        ShaderReflection.StructLayout matched = null;
        for (ShaderReflection.StructLayout layout : reflection.structs()) {
            if (layout.name().equals(structName) || layout.name().startsWith(structName + "_")) {
                matched = layout;
                break;
            }
        }
        assertNotNull(
                matched,
                "Uniform block struct '"
                        + structName
                        + "' not found in SPIR-V structs: "
                        + reflection.structs());
        assertEquals(
                expectedBytes,
                matched.arrayStride(),
                "Uniform block byte size mismatch for struct '" + structName + "'");
    }

    /**
     * Extracts all {@code (descriptorSet, binding)} pairs decorated on variables in {@code spirv}.
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable set of {@code "set:binding"} strings
     */
    public static Set<String> extractDescriptorBindings(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Map<Integer, Integer> setById = new HashMap<>();
        Map<Integer, Integer> bindingById = new HashMap<>();

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            if (opcode == OP_DECORATE && wordCount >= 4) {
                int targetId = words[index + 1];
                int decoration = words[index + 2];
                if (decoration == DECORATION_DESCRIPTOR_SET) {
                    setById.put(targetId, words[index + 3]);
                } else if (decoration == DECORATION_BINDING) {
                    bindingById.put(targetId, words[index + 3]);
                }
            }
            index += wordCount;
        }

        Set<String> bindings = new HashSet<>();
        for (Map.Entry<Integer, Integer> entry : bindingById.entrySet()) {
            Integer set = setById.get(entry.getKey());
            if (set != null) {
                bindings.add(set + ":" + entry.getValue());
            }
        }
        return Set.copyOf(bindings);
    }

    /**
     * Extracts all {@code "set:binding"} pairs whose descriptor variable (or its buffer block
     * member 0) carries the SPIR-V {@code NonWritable} decoration ({@code LDG.E.CI} read-only
     * cache).
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable set of {@code "set:binding"} strings marked {@code NonWritable}
     */
    public static Set<String> extractNonWritableBindings(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Map<Integer, Integer> setById = new HashMap<>();
        Map<Integer, Integer> bindingById = new HashMap<>();
        Map<Integer, Integer> varPtrTypeById = new HashMap<>();
        Map<Integer, Integer> ptrPointeeById = new HashMap<>();
        Set<Integer> nonWritableIds = new HashSet<>();
        Set<Integer> nonWritableStructs = new HashSet<>();

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            switch (opcode) {
                case OP_DECORATE -> {
                    if (wordCount >= 3 && words[index + 2] == DECORATION_NON_WRITABLE) {
                        nonWritableIds.add(words[index + 1]);
                    } else if (wordCount >= 4) {
                        int targetId = words[index + 1];
                        int decoration = words[index + 2];
                        if (decoration == DECORATION_DESCRIPTOR_SET) {
                            setById.put(targetId, words[index + 3]);
                        } else if (decoration == DECORATION_BINDING) {
                            bindingById.put(targetId, words[index + 3]);
                        }
                    }
                }
                case OP_MEMBER_DECORATE -> {
                    if (wordCount >= 4 && words[index + 3] == DECORATION_NON_WRITABLE) {
                        nonWritableStructs.add(words[index + 1]);
                    }
                }
                case OP_VARIABLE -> {
                    if (wordCount >= 4) {
                        varPtrTypeById.put(words[index + 2], words[index + 1]);
                    }
                }
                case OP_TYPE_POINTER -> {
                    if (wordCount >= 4) {
                        ptrPointeeById.put(words[index + 1], words[index + 3]);
                    }
                }
                default -> {
                    // Ignored for NonWritable extraction.
                }
            }
            index += wordCount;
        }

        Set<String> result = new HashSet<>();
        for (Map.Entry<Integer, Integer> entry : bindingById.entrySet()) {
            int varId = entry.getKey();
            Integer set = setById.get(varId);
            if (set == null) {
                continue;
            }
            boolean nonWritable = nonWritableIds.contains(varId);
            if (!nonWritable) {
                Integer ptrType = varPtrTypeById.get(varId);
                Integer pointee = ptrType != null ? ptrPointeeById.get(ptrType) : null;
                if (pointee != null && nonWritableStructs.contains(pointee)) {
                    nonWritable = true;
                }
            }
            if (nonWritable) {
                result.add(set + ":" + entry.getValue());
            }
        }
        return Set.copyOf(result);
    }

    /**
     * Extracts a mapping from {@code "set:binding"} to its inferred {@link SpirvDescriptorKind} by
     * inspecting every {@code OpVariable} with {@code DescriptorSet} and {@code Binding}
     * decorations.
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable map of {@code "set:binding"} to descriptor kind
     */
    public static Map<String, SpirvDescriptorKind> extractDescriptorBindingKinds(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Map<Integer, Integer> setById = new HashMap<>();
        Map<Integer, Integer> bindingById = new HashMap<>();
        Map<Integer, Integer> varPtrTypeById = new HashMap<>();
        Map<Integer, Integer> ptrStorageClassById = new HashMap<>();
        Map<Integer, Integer> ptrPointeeById = new HashMap<>();
        Map<Integer, Integer> arrayElemById = new HashMap<>();
        Map<Integer, Integer> imageSampledById = new HashMap<>();
        Set<Integer> sampledImageTypeIds = new HashSet<>();
        Set<Integer> structTypeIds = new HashSet<>();
        Set<Integer> bufferBlockStructIds = new HashSet<>();

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            switch (opcode) {
                case OP_DECORATE -> {
                    if (wordCount >= 3 && words[index + 2] == DECORATION_BUFFER_BLOCK) {
                        bufferBlockStructIds.add(words[index + 1]);
                    } else if (wordCount >= 4) {
                        int targetId = words[index + 1];
                        int decoration = words[index + 2];
                        if (decoration == DECORATION_DESCRIPTOR_SET) {
                            setById.put(targetId, words[index + 3]);
                        } else if (decoration == DECORATION_BINDING) {
                            bindingById.put(targetId, words[index + 3]);
                        }
                    }
                }
                case OP_VARIABLE -> {
                    if (wordCount >= 4) {
                        varPtrTypeById.put(words[index + 2], words[index + 1]);
                    }
                }
                case OP_TYPE_POINTER -> {
                    if (wordCount >= 4) {
                        ptrStorageClassById.put(words[index + 1], words[index + 2]);
                        ptrPointeeById.put(words[index + 1], words[index + 3]);
                    }
                }
                case OP_TYPE_ARRAY, OP_TYPE_RUNTIME_ARRAY -> {
                    if (wordCount >= 3) {
                        arrayElemById.put(words[index + 1], words[index + 2]);
                    }
                }
                case OP_TYPE_IMAGE -> {
                    if (wordCount >= 8) {
                        imageSampledById.put(words[index + 1], words[index + 7]);
                    }
                }
                case OP_TYPE_SAMPLED_IMAGE -> {
                    if (wordCount >= 3) {
                        sampledImageTypeIds.add(words[index + 1]);
                    }
                }
                case OP_TYPE_STRUCT -> {
                    if (wordCount >= 2) {
                        structTypeIds.add(words[index + 1]);
                    }
                }
                default -> {
                    // Ignored for descriptor classification.
                }
            }
            index += wordCount;
        }

        Map<String, SpirvDescriptorKind> kinds = new HashMap<>();
        for (Map.Entry<Integer, Integer> entry : bindingById.entrySet()) {
            int varId = entry.getKey();
            Integer set = setById.get(varId);
            Integer ptrTypeId = varPtrTypeById.get(varId);
            if (set == null || ptrTypeId == null) {
                continue;
            }
            Integer pointeeId = ptrPointeeById.get(ptrTypeId);
            if (pointeeId == null) {
                continue;
            }
            int leafTypeId = arrayElemById.getOrDefault(pointeeId, pointeeId);
            Integer storageClass = ptrStorageClassById.get(ptrTypeId);
            SpirvDescriptorKind kind;
            if (sampledImageTypeIds.contains(leafTypeId)) {
                kind = SpirvDescriptorKind.COMBINED_IMAGE_SAMPLER;
            } else if (imageSampledById.containsKey(leafTypeId)) {
                int sampled = imageSampledById.get(leafTypeId);
                if (sampled == 2) {
                    kind = SpirvDescriptorKind.STORAGE_IMAGE;
                } else {
                    fail(
                            "Bare OpTypeImage (VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, Sampled="
                                    + sampled
                                    + ") is forbidden at set="
                                    + set
                                    + " binding="
                                    + entry.getValue()
                                    + "; declare Sampler2D/Sampler3D (COMBINED_IMAGE_SAMPLER) instead");
                    return Map.of();
                }
            } else if (structTypeIds.contains(leafTypeId) && storageClass != null) {
                if (storageClass == STORAGE_CLASS_STORAGE_BUFFER
                        || (storageClass == STORAGE_CLASS_UNIFORM
                                && bufferBlockStructIds.contains(leafTypeId))) {
                    kind = SpirvDescriptorKind.STORAGE_BUFFER;
                } else if (storageClass == STORAGE_CLASS_UNIFORM) {
                    kind = SpirvDescriptorKind.UNIFORM_BUFFER;
                } else {
                    continue;
                }
            } else {
                continue;
            }
            kinds.put(set + ":" + entry.getValue(), kind);
        }
        return Map.copyOf(kinds);
    }

    /**
     * Asserts that {@code spirv} contains zero {@code OpAtomicUMax} instructions targeting {@code
     * Workgroup} (shared-memory) pointers.
     *
     * @param spirv compiled SPIR-V bytes
     */
    public static void assertNoWorkgroupAtomicUMax(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Map<Integer, Integer> pointerStorageClassByTypeId = new HashMap<>();
        Map<Integer, Integer> typeIdByValueId = new HashMap<>();
        int workgroupAtomicUMaxCount = 0;

        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            switch (opcode) {
                case OP_TYPE_POINTER -> {
                    if (wordCount >= 4) {
                        pointerStorageClassByTypeId.put(words[index + 1], words[index + 2]);
                    }
                }
                case OP_VARIABLE,
                        OP_ACCESS_CHAIN,
                        OP_IN_BOUNDS_ACCESS_CHAIN,
                        OP_PTR_ACCESS_CHAIN -> {
                    if (wordCount >= 3) {
                        typeIdByValueId.put(words[index + 2], words[index + 1]);
                    }
                }
                case OP_ATOMIC_U_MAX -> {
                    if (wordCount >= 4) {
                        int pointerId = words[index + 3];
                        Integer typeId = typeIdByValueId.get(pointerId);
                        Integer storageClass =
                                typeId != null ? pointerStorageClassByTypeId.get(typeId) : null;
                        if (storageClass != null && storageClass == STORAGE_CLASS_WORKGROUP) {
                            workgroupAtomicUMaxCount++;
                        }
                    }
                }
                default -> {
                    // Other instructions not needed.
                }
            }
            index += wordCount;
        }
        assertEquals(
                0,
                workgroupAtomicUMaxCount,
                "Expected zero Workgroup OpAtomicUMax instructions, found "
                        + workgroupAtomicUMaxCount);
    }

    /**
     * Extracts all {@code OpDecorate ... SpecId <id>} specialization constant IDs from {@code
     * spirv}.
     *
     * @param spirv compiled SPIR-V bytes
     * @return immutable set of specialization constant IDs
     */
    public static Set<Integer> extractSpecConstantIds(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        Set<Integer> specIds = new HashSet<>();
        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            if (opcode == OP_DECORATE && wordCount >= 4 && words[index + 2] == DECORATION_SPEC_ID) {
                specIds.add(words[index + 3]);
            }
            index += wordCount;
        }
        return Set.copyOf(specIds);
    }

    /**
     * Returns whether {@code spirv} declares {@code OpDecorate ... BuiltIn <builtInId>}.
     *
     * @param spirv compiled SPIR-V bytes
     * @param builtInId SPIR-V BuiltIn enum value
     * @return {@code true} if the BuiltIn decoration is present
     */
    public static boolean hasBuiltInDecoration(byte[] spirv, int builtInId) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        int index = HEADER_WORDS;
        while (index < words.length) {
            int first = words[index];
            int wordCount = first >>> 16;
            int opcode = first & 0xFFFF;
            if (opcode == OP_DECORATE
                    && wordCount >= 4
                    && words[index + 2] == DECORATION_BUILT_IN
                    && words[index + 3] == builtInId) {
                return true;
            }
            index += wordCount;
        }
        return false;
    }

    /**
     * Counts occurrences of a specific SPIR-V instruction {@code targetOpcode} following the 5-word
     * header.
     *
     * @param spirv compiled SPIR-V bytes
     * @param targetOpcode SPIR-V opcode number (low 16 bits of instruction word 0)
     * @return occurrence count
     */
    public static int countOpcode(byte[] spirv, int targetOpcode) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        int count = 0;
        int index = HEADER_WORDS;
        while (index < words.length) {
            int word0 = words[index];
            int wordCount = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (opcode == targetOpcode) {
                count++;
            }
            index += wordCount;
        }
        return count;
    }

    /**
     * Counts the total number of SPIR-V instructions following the 5-word header.
     *
     * @param spirv compiled SPIR-V bytes
     * @return instruction count
     */
    public static int countInstructions(byte[] spirv) {
        assertValidSpirv(spirv);
        int[] words = toWords(spirv);
        int count = 0;
        int index = HEADER_WORDS;
        while (index < words.length) {
            int wordCount = words[index] >>> 16;
            count++;
            index += wordCount;
        }
        return count;
    }

    private static int[] toWords(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int[] words = new int[bytes.length / Integer.BYTES];
        for (int i = 0; i < words.length; i++) {
            words[i] = buf.getInt();
        }
        return words;
    }

    private static String decodeSpirvString(int[] words, int startWord, int wordCount) {
        byte[] raw = new byte[wordCount * Integer.BYTES];
        int len = 0;
        outer:
        for (int i = 0; i < wordCount; i++) {
            int w = words[startWord + i];
            for (int b = 0; b < 4; b++) {
                byte ch = (byte) ((w >>> (b * 8)) & 0xFF);
                if (ch == 0) {
                    break outer;
                }
                raw[len++] = ch;
            }
        }
        return new String(raw, 0, len, StandardCharsets.UTF_8);
    }
}
