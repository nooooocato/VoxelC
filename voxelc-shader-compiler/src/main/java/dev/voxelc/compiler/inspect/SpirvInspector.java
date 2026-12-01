package dev.voxelc.compiler.inspect;

import dev.voxelc.compiler.api.ShaderReflection;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * GPU-free offline SPIR-V binary inspector and disassembler.
 *
 * <p>Extracts {@link ShaderReflection} (descriptor bindings, specialization constant IDs, compute
 * workgroup dimensions, and estimated static {@code Workgroup} shared memory) and produces
 * human-readable SPIR-V disassembly text without requiring a Vulkan device or external tools.
 */
public final class SpirvInspector {

    public static final int SPIRV_MAGIC = 0x07230203;
    private static final int HEADER_WORDS = 5;

    private static final int OP_NAME = 5;
    private static final int OP_ENTRY_POINT = 15;
    private static final int OP_EXECUTION_MODE = 16;
    private static final int OP_CAPABILITY = 17;
    private static final int OP_TYPE_INT = 21;
    private static final int OP_TYPE_FLOAT = 22;
    private static final int OP_TYPE_VECTOR = 23;
    private static final int OP_TYPE_MATRIX = 24;
    private static final int OP_TYPE_IMAGE = 25;
    private static final int OP_TYPE_SAMPLER = 26;
    private static final int OP_TYPE_SAMPLED_IMAGE = 27;
    private static final int OP_TYPE_ARRAY = 28;
    private static final int OP_TYPE_RUNTIME_ARRAY = 29;
    private static final int OP_TYPE_STRUCT = 30;
    private static final int OP_TYPE_POINTER = 32;
    private static final int OP_CONSTANT = 43;
    private static final int OP_SPEC_CONSTANT_TRUE = 48;
    private static final int OP_SPEC_CONSTANT_FALSE = 49;
    private static final int OP_SPEC_CONSTANT = 50;
    private static final int OP_VARIABLE = 59;
    private static final int OP_DECORATE = 71;

    private static final int EXEC_MODE_LOCAL_SIZE = 17;
    private static final int STORAGE_CLASS_WORKGROUP = 4;

    private static final int DECORATION_SPEC_ID = 1;
    private static final int DECORATION_BINDING = 33;
    private static final int DECORATION_DESCRIPTOR_SET = 34;

    private SpirvInspector() {
    }

    /**
     * Extracts static {@link ShaderReflection} metadata from a little-endian SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     * @return extracted reflection metadata
     * @throws IllegalArgumentException if {@code spirv} is not a valid SPIR-V binary
     */
    public static ShaderReflection inspect(byte[] spirv) {
        int[] words = validateAndToWords(spirv);
        Map<Integer, String> names = new HashMap<>();
        Map<Integer, Integer> specIds = new HashMap<>();
        Map<Integer, Integer> bindings = new HashMap<>();
        Map<Integer, Integer> descriptorSets = new HashMap<>();
        Map<Integer, Integer> typeSizes = new HashMap<>();
        Map<Integer, Integer> intConstants = new HashMap<>();
        Map<Integer, Integer> pointerPointee = new HashMap<>();
        Map<Integer, Integer> variableTypes = new HashMap<>();
        List<Integer> specTargets = new ArrayList<>();
        List<Integer> workgroupVarIds = new ArrayList<>();
        List<Integer> workgroupSize = List.of();

        int idx = HEADER_WORDS;
        while (idx < words.length) {
            int word0 = words[idx];
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            switch (opcode) {
                case OP_NAME -> {
                    if (wc >= 3) {
                        names.put(words[idx + 1], readSpirvString(words, idx + 2, idx + wc));
                    }
                }
                case OP_EXECUTION_MODE -> {
                    if (wc >= 6 && words[idx + 2] == EXEC_MODE_LOCAL_SIZE) {
                        workgroupSize = List.of(words[idx + 3], words[idx + 4], words[idx + 5]);
                    }
                }
                case OP_TYPE_INT, OP_TYPE_FLOAT -> {
                    if (wc >= 3) {
                        typeSizes.put(words[idx + 1], Math.max(1, words[idx + 2] / 8));
                    }
                }
                case OP_TYPE_VECTOR -> {
                    if (wc >= 4) {
                        int elemSize = typeSizes.getOrDefault(words[idx + 2], 4);
                        typeSizes.put(words[idx + 1], elemSize * words[idx + 3]);
                    }
                }
                case OP_TYPE_MATRIX -> {
                    if (wc >= 4) {
                        int colSize = typeSizes.getOrDefault(words[idx + 2], 16);
                        typeSizes.put(words[idx + 1], colSize * words[idx + 3]);
                    }
                }
                case OP_TYPE_ARRAY -> {
                    if (wc >= 4) {
                        int elemSize = typeSizes.getOrDefault(words[idx + 2], 4);
                        int len = intConstants.getOrDefault(words[idx + 3], 1);
                        typeSizes.put(words[idx + 1], elemSize * len);
                    }
                }
                case OP_TYPE_STRUCT -> {
                    if (wc >= 2) {
                        int total = 0;
                        for (int m = 2; m < wc; m++) {
                            total += typeSizes.getOrDefault(words[idx + m], 4);
                        }
                        typeSizes.put(words[idx + 1], Math.max(4, total));
                    }
                }
                case OP_TYPE_POINTER -> {
                    if (wc >= 4) {
                        pointerPointee.put(words[idx + 1], words[idx + 3]);
                    }
                }
                case OP_CONSTANT -> {
                    if (wc >= 4) {
                        intConstants.put(words[idx + 2], words[idx + 3]);
                    }
                }
                case OP_SPEC_CONSTANT_TRUE, OP_SPEC_CONSTANT_FALSE, OP_SPEC_CONSTANT -> {
                    if (wc >= 3) {
                        specTargets.add(words[idx + 2]);
                    }
                }
                case OP_VARIABLE -> {
                    if (wc >= 4) {
                        int ptrType = words[idx + 1];
                        int varId = words[idx + 2];
                        int storageClass = words[idx + 3];
                        variableTypes.put(varId, ptrType);
                        if (storageClass == STORAGE_CLASS_WORKGROUP) {
                            workgroupVarIds.add(varId);
                        }
                    }
                }
                case OP_DECORATE -> {
                    if (wc >= 4) {
                        int target = words[idx + 1];
                        int dec = words[idx + 2];
                        int val = words[idx + 3];
                        if (dec == DECORATION_SPEC_ID) {
                            specIds.put(target, val);
                        } else if (dec == DECORATION_BINDING) {
                            bindings.put(target, val);
                        } else if (dec == DECORATION_DESCRIPTOR_SET) {
                            descriptorSets.put(target, val);
                        }
                    }
                }
                default -> {
                }
            }
            idx += wc;
        }

        List<ShaderReflection.DescriptorBinding> bindingList = new ArrayList<>();
        for (Map.Entry<Integer, Integer> entry : bindings.entrySet()) {
            int varId = entry.getKey();
            int set = descriptorSets.getOrDefault(varId, 0);
            String name = names.getOrDefault(varId, "");
            bindingList.add(new ShaderReflection.DescriptorBinding(set, entry.getValue(), name, "DESCRIPTOR"));
        }
        bindingList.sort(Comparator.comparingInt(ShaderReflection.DescriptorBinding::set)
                .thenComparingInt(ShaderReflection.DescriptorBinding::binding));

        List<ShaderReflection.SpecConstant> specList = new ArrayList<>();
        for (int target : specTargets) {
            Integer specId = specIds.get(target);
            if (specId != null) {
                specList.add(new ShaderReflection.SpecConstant(specId, names.getOrDefault(target, ""), "scalar"));
            }
        }
        specList.sort(Comparator.comparingInt(ShaderReflection.SpecConstant::constantId));

        int sharedBytes = 0;
        for (int varId : workgroupVarIds) {
            Integer ptrType = variableTypes.get(varId);
            Integer pointee = ptrType != null ? pointerPointee.get(ptrType) : null;
            if (pointee != null) {
                sharedBytes += typeSizes.getOrDefault(pointee, 0);
            }
        }

        return new ShaderReflection(bindingList, specList, workgroupSize, sharedBytes);
    }

    /**
     * Produces a human-readable SPIR-V disassembly dump from a little-endian SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     * @return formatted SPIR-V assembly text
     * @throws IllegalArgumentException if {@code spirv} is not a valid SPIR-V binary
     */
    public static String disassemble(byte[] spirv) {
        int[] words = validateAndToWords(spirv);
        int version = words[1];
        int major = (version >>> 16) & 0xFF;
        int minor = (version >>> 8) & 0xFF;
        int bound = words[3];

        StringBuilder sb = new StringBuilder(Math.max(256, words.length * 8));
        sb.append("; SPIR-V\n");
        sb.append("; Version: ").append(major).append('.').append(minor).append('\n');
        sb.append("; Generator: 0x").append(Integer.toHexString(words[2])).append('\n');
        sb.append("; Bound: ").append(bound).append('\n');

        int idx = HEADER_WORDS;
        while (idx < words.length) {
            int word0 = words[idx];
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            sb.append(formatInstruction(words, idx, wc, opcode)).append('\n');
            idx += wc;
        }
        return sb.toString();
    }

    private static String formatInstruction(int[] words, int idx, int wc, int opcode) {
        return switch (opcode) {
            case OP_NAME -> "OpName %" + words[idx + 1] + " \"" + readSpirvString(words, idx + 2, idx + wc) + "\"";
            case OP_ENTRY_POINT -> "OpEntryPoint " + words[idx + 1] + " %" + words[idx + 2]
                    + " \"" + readSpirvString(words, idx + 3, idx + wc) + "\"";
            case OP_EXECUTION_MODE -> {
                if (wc >= 6 && words[idx + 2] == EXEC_MODE_LOCAL_SIZE) {
                    yield "OpExecutionMode %" + words[idx + 1] + " LocalSize "
                            + words[idx + 3] + " " + words[idx + 4] + " " + words[idx + 5];
                }
                yield "OpExecutionMode %" + words[idx + 1] + " " + words[idx + 2];
            }
            case OP_CAPABILITY -> "OpCapability " + words[idx + 1];
            case OP_DECORATE -> {
                if (wc >= 4 && words[idx + 2] == DECORATION_SPEC_ID) {
                    yield "OpDecorate %" + words[idx + 1] + " SpecId " + words[idx + 3];
                }
                if (wc >= 4 && words[idx + 2] == DECORATION_BINDING) {
                    yield "OpDecorate %" + words[idx + 1] + " Binding " + words[idx + 3];
                }
                if (wc >= 4 && words[idx + 2] == DECORATION_DESCRIPTOR_SET) {
                    yield "OpDecorate %" + words[idx + 1] + " DescriptorSet " + words[idx + 3];
                }
                yield "OpDecorate %" + words[idx + 1] + " " + words[idx + 2];
            }
            case OP_TYPE_INT -> "%" + words[idx + 1] + " = OpTypeInt " + words[idx + 2] + " " + words[idx + 3];
            case OP_TYPE_FLOAT -> "%" + words[idx + 1] + " = OpTypeFloat " + words[idx + 2];
            case OP_TYPE_VECTOR -> "%" + words[idx + 1] + " = OpTypeVector %" + words[idx + 2] + " " + words[idx + 3];
            case OP_TYPE_ARRAY -> "%" + words[idx + 1] + " = OpTypeArray %" + words[idx + 2] + " %" + words[idx + 3];
            case OP_TYPE_RUNTIME_ARRAY -> "%" + words[idx + 1] + " = OpTypeRuntimeArray %" + words[idx + 2];
            case OP_TYPE_STRUCT -> "%" + words[idx + 1] + " = OpTypeStruct";
            case OP_TYPE_IMAGE -> "%" + words[idx + 1] + " = OpTypeImage";
            case OP_TYPE_SAMPLER -> "%" + words[idx + 1] + " = OpTypeSampler";
            case OP_TYPE_SAMPLED_IMAGE -> "%" + words[idx + 1] + " = OpTypeSampledImage";
            case OP_TYPE_POINTER -> "%" + words[idx + 1] + " = OpTypePointer " + words[idx + 2] + " %" + words[idx + 3];
            case OP_SPEC_CONSTANT -> "%" + words[idx + 2] + " = OpSpecConstant %" + words[idx + 1] + " " + words[idx + 3];
            case OP_VARIABLE -> "%" + words[idx + 2] + " = OpVariable %" + words[idx + 1] + " " + words[idx + 3];
            default -> {
                StringBuilder line = new StringBuilder("Op#").append(opcode);
                for (int i = 1; i < wc; i++) {
                    line.append(' ').append(words[idx + i]);
                }
                yield line.toString();
            }
        };
    }

    private static int[] validateAndToWords(byte[] spirv) {
        Objects.requireNonNull(spirv, "spirv");
        if (spirv.length < HEADER_WORDS * Integer.BYTES || (spirv.length % Integer.BYTES) != 0) {
            throw new IllegalArgumentException("Invalid SPIR-V byte length: " + spirv.length);
        }
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int count = spirv.length / Integer.BYTES;
        int[] words = new int[count];
        for (int i = 0; i < count; i++) {
            words[i] = buf.getInt(i * Integer.BYTES);
        }
        if (words[0] != SPIRV_MAGIC) {
            throw new IllegalArgumentException("Invalid SPIR-V magic: 0x" + Integer.toHexString(words[0]));
        }
        int idx = HEADER_WORDS;
        while (idx < count) {
            int wc = words[idx] >>> 16;
            if (wc < 1 || idx + wc > count) {
                throw new IllegalArgumentException("Corrupt SPIR-V instruction at word " + idx);
            }
            idx += wc;
        }
        return words;
    }

    private static String readSpirvString(int[] words, int startWord, int endWord) {
        byte[] raw = new byte[(endWord - startWord) * Integer.BYTES];
        int len = 0;
        outer:
        for (int w = startWord; w < endWord; w++) {
            int val = words[w];
            for (int b = 0; b < 4; b++) {
                byte ch = (byte) ((val >>> (b * 8)) & 0xFF);
                if (ch == 0) {
                    break outer;
                }
                raw[len++] = ch;
            }
        }
        return new String(raw, 0, len, StandardCharsets.UTF_8);
    }
}
