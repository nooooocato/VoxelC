package dev.voxelc.compiler.inspect;

import dev.voxelc.compiler.api.ShaderReflection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * GPU-free offline SPIR-V binary inspector and disassembler.
 *
 * <p>Extracts {@link ShaderReflection} (descriptor bindings, specialization constant IDs, compute
 * workgroup dimensions, estimated static {@code Workgroup} shared memory, and buffer-backed {@link
 * ShaderReflection.StructLayout}s with member {@code Offset} and {@code ArrayStride}) and produces
 * human-readable SPIR-V disassembly text without requiring a Vulkan device or external tools.
 */
public final class SpirvInspector {

    public static final int SPIRV_MAGIC = 0x07230203;
    private static final int HEADER_WORDS = 5;

    private static final int OP_EXT_INST_IMPORT = 11;
    private static final int OP_EXT_INST = 12;
    private static final int OP_NAME = 5;
    private static final int OP_MEMBER_NAME = 6;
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
    private static final int OP_MEMBER_DECORATE = 72;
    private static final int OP_FDIV = 136;

    // GLSL.std.450 SFU / MUFU-backed extended instructions:
    // 13..32 = Sin, Cos, Tan, Asin, Acos, Atan, Sinh, Cosh, Tanh, Asinh, Acosh, Atanh,
    //          Atan2, Pow (26), Exp, Log, Exp2, Log2, Sqrt, InverseSqrt.
    // 66 = Length, 67 = Distance, 69 = Normalize (each lowers to sqrt/rsqrt on MUFU).
    private static final int GLSL_STD_450_SFU_FIRST = 13;
    private static final int GLSL_STD_450_SFU_LAST = 32;
    private static final int GLSL_STD_450_LENGTH = 66;
    private static final int GLSL_STD_450_DISTANCE = 67;
    private static final int GLSL_STD_450_NORMALIZE = 69;

    private static final int EXEC_MODE_LOCAL_SIZE = 17;
    private static final int STORAGE_CLASS_WORKGROUP = 4;

    private static final int DECORATION_SPEC_ID = 1;
    private static final int DECORATION_ROW_MAJOR = 4;
    private static final int DECORATION_COL_MAJOR = 5;
    private static final int DECORATION_ARRAY_STRIDE = 6;
    private static final int DECORATION_MATRIX_STRIDE = 7;
    private static final int DECORATION_BINDING = 33;
    private static final int DECORATION_DESCRIPTOR_SET = 34;
    private static final int DECORATION_OFFSET = 35;

    private SpirvInspector() {}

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
        Map<Integer, Map<Integer, String>> memberNames = new HashMap<>();
        Map<Integer, Integer> specIds = new HashMap<>();
        Map<Integer, Integer> bindings = new HashMap<>();
        Map<Integer, Integer> descriptorSets = new HashMap<>();
        Map<Integer, Integer> arrayStrides = new HashMap<>();
        Map<Integer, Map<Integer, Integer>> memberOffsets = new HashMap<>();
        Map<Integer, Map<Integer, Integer>> memberMatrixStrides = new HashMap<>();
        Map<Integer, Map<Integer, ShaderReflection.MatrixOrder>> memberMatrixOrders =
                new HashMap<>();
        Map<Integer, Integer> typeSizes = new HashMap<>();
        Map<Integer, int[]> vectorDefs = new HashMap<>();
        Map<Integer, int[]> matrixDefs = new HashMap<>();
        Map<Integer, int[]> arrayDefs = new HashMap<>();
        Set<Integer> runtimeArrayIds = new HashSet<>();
        Map<Integer, Integer> runtimeArrayElemTypes = new HashMap<>();
        Map<Integer, int[]> structMembers = new HashMap<>();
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
                case OP_MEMBER_NAME -> {
                    if (wc >= 4) {
                        memberNames
                                .computeIfAbsent(words[idx + 1], _ -> new HashMap<>())
                                .put(words[idx + 2], readSpirvString(words, idx + 3, idx + wc));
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
                        vectorDefs.put(words[idx + 1], new int[] {words[idx + 2], words[idx + 3]});
                    }
                }
                case OP_TYPE_MATRIX -> {
                    if (wc >= 4) {
                        matrixDefs.put(words[idx + 1], new int[] {words[idx + 2], words[idx + 3]});
                    }
                }
                case OP_TYPE_ARRAY -> {
                    if (wc >= 4) {
                        arrayDefs.put(words[idx + 1], new int[] {words[idx + 2], words[idx + 3]});
                    }
                }
                case OP_TYPE_RUNTIME_ARRAY -> {
                    if (wc >= 3) {
                        runtimeArrayIds.add(words[idx + 1]);
                        runtimeArrayElemTypes.put(words[idx + 1], words[idx + 2]);
                    }
                }
                case OP_TYPE_STRUCT -> {
                    if (wc >= 2) {
                        int[] members = new int[wc - 2];
                        for (int m = 2; m < wc; m++) {
                            members[m - 2] = words[idx + m];
                        }
                        structMembers.put(words[idx + 1], members);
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
                        } else if (dec == DECORATION_ARRAY_STRIDE) {
                            arrayStrides.put(target, val);
                        } else if (dec == DECORATION_BINDING) {
                            bindings.put(target, val);
                        } else if (dec == DECORATION_DESCRIPTOR_SET) {
                            descriptorSets.put(target, val);
                        }
                    }
                }
                case OP_MEMBER_DECORATE -> {
                    if (wc >= 4) {
                        int target = words[idx + 1];
                        int memberIdx = words[idx + 2];
                        int dec = words[idx + 3];
                        if (dec == DECORATION_ROW_MAJOR) {
                            memberMatrixOrders
                                    .computeIfAbsent(target, _ -> new HashMap<>())
                                    .put(memberIdx, ShaderReflection.MatrixOrder.ROW_MAJOR);
                        } else if (dec == DECORATION_COL_MAJOR) {
                            memberMatrixOrders
                                    .computeIfAbsent(target, _ -> new HashMap<>())
                                    .put(memberIdx, ShaderReflection.MatrixOrder.COL_MAJOR);
                        } else if (wc >= 5) {
                            int val = words[idx + 4];
                            if (dec == DECORATION_OFFSET) {
                                memberOffsets
                                        .computeIfAbsent(target, _ -> new HashMap<>())
                                        .put(memberIdx, val);
                            } else if (dec == DECORATION_MATRIX_STRIDE) {
                                memberMatrixStrides
                                        .computeIfAbsent(target, _ -> new HashMap<>())
                                        .put(memberIdx, val);
                            }
                        }
                    }
                }
                default -> {}
            }
            idx += wc;
        }

        TypeSizer sizer =
                new TypeSizer(
                        typeSizes,
                        vectorDefs,
                        matrixDefs,
                        arrayDefs,
                        arrayStrides,
                        intConstants,
                        structMembers);

        List<ShaderReflection.DescriptorBinding> bindingList = new ArrayList<>();
        for (Map.Entry<Integer, Integer> entry : bindings.entrySet()) {
            int varId = entry.getKey();
            int set = descriptorSets.getOrDefault(varId, 0);
            String name = names.getOrDefault(varId, "");
            bindingList.add(
                    new ShaderReflection.DescriptorBinding(
                            set, entry.getValue(), name, "DESCRIPTOR"));
        }
        bindingList.sort(
                Comparator.comparingInt(ShaderReflection.DescriptorBinding::set)
                        .thenComparingInt(ShaderReflection.DescriptorBinding::binding));

        List<ShaderReflection.SpecConstant> specList = new ArrayList<>();
        for (int target : specTargets) {
            Integer specId = specIds.get(target);
            if (specId != null) {
                specList.add(
                        new ShaderReflection.SpecConstant(
                                specId, names.getOrDefault(target, ""), "scalar"));
            }
        }
        specList.sort(Comparator.comparingInt(ShaderReflection.SpecConstant::constantId));

        int sharedBytes = 0;
        for (int varId : workgroupVarIds) {
            Integer ptrType = variableTypes.get(varId);
            Integer pointee = ptrType != null ? pointerPointee.get(ptrType) : null;
            if (pointee != null) {
                sharedBytes += sizer.resolveSize(pointee);
            }
        }

        Map<Integer, Integer> structArrayStrides = new HashMap<>();
        for (Map.Entry<Integer, Integer> entry : arrayStrides.entrySet()) {
            int arrayId = entry.getKey();
            int stride = entry.getValue();
            Integer elemType = runtimeArrayElemTypes.get(arrayId);
            if (elemType == null) {
                int[] arrDef = arrayDefs.get(arrayId);
                if (arrDef != null) {
                    elemType = arrDef[0];
                }
            }
            if (elemType != null && structMembers.containsKey(elemType)) {
                structArrayStrides.merge(elemType, stride, Math::max);
            }
        }

        List<ShaderReflection.StructLayout> structList = new ArrayList<>();
        for (Map.Entry<Integer, int[]> entry : structMembers.entrySet()) {
            int structId = entry.getKey();
            int[] members = entry.getValue();
            String structName = names.getOrDefault(structId, "");
            Map<Integer, Integer> offsets = memberOffsets.get(structId);
            if (structName.isEmpty()
                    || offsets == null
                    || offsets.isEmpty()
                    || containsRuntimeArray(members, runtimeArrayIds)) {
                continue;
            }
            Map<Integer, String> fieldNames = memberNames.getOrDefault(structId, Map.of());
            Map<Integer, Integer> mStrides = memberMatrixStrides.getOrDefault(structId, Map.of());
            Map<Integer, ShaderReflection.MatrixOrder> mOrders =
                    memberMatrixOrders.getOrDefault(structId, Map.of());
            List<ShaderReflection.StructField> fields = new ArrayList<>(members.length);
            int memberSum = 0;
            int maxMemberEnd = 0;
            for (int m = 0; m < members.length; m++) {
                Integer offset = offsets.get(m);
                if (offset == null) {
                    continue;
                }
                Integer matrixStride = mStrides.get(m);
                ShaderReflection.MatrixOrder matrixOrder =
                        mOrders.getOrDefault(m, ShaderReflection.MatrixOrder.NONE);
                int fieldSize = sizer.resolveMemberSize(members[m], matrixStride);
                String fieldName = fieldNames.getOrDefault(m, "field_" + m);
                fields.add(
                        new ShaderReflection.StructField(
                                m,
                                fieldName,
                                offset,
                                fieldSize,
                                matrixOrder,
                                matrixStride != null ? matrixStride : 0));
                memberSum += fieldSize;
                maxMemberEnd = Math.max(maxMemberEnd, offset + fieldSize);
            }
            if (!fields.isEmpty()) {
                int stride = structArrayStrides.getOrDefault(structId, maxMemberEnd);
                structList.add(
                        new ShaderReflection.StructLayout(structName, stride, memberSum, fields));
            }
        }
        structList.sort(Comparator.comparing(ShaderReflection.StructLayout::name));

        return new ShaderReflection(bindingList, specList, workgroupSize, sharedBytes, structList);
    }

    /**
     * Counts static GPU Special Function Unit (SFU / {@code MUFU}) operations in a SPIR-V binary:
     * {@code OpFDiv} (opcode 136, lowering to {@code MUFU.RCP}) plus {@code GLSL.std.450}
     * transcendentals/roots {@code 13..32} ({@code Sin..InverseSqrt}, including {@code Pow}) and
     * geometric norm ops {@code Length} (66), {@code Distance} (67), and {@code Normalize} (69).
     *
     * @param spirv compiled SPIR-V bytes
     * @return total static SFU instruction count
     * @throws IllegalArgumentException if {@code spirv} is not a valid SPIR-V binary
     */
    public static int countSfuOps(byte[] spirv) {
        int[] words = validateAndToWords(spirv);
        int glslExtId = -1;
        int sfuOps = 0;
        int idx = HEADER_WORDS;
        while (idx < words.length) {
            int word0 = words[idx];
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (opcode == OP_EXT_INST_IMPORT && wc >= 3) {
                if ("GLSL.std.450".equals(readSpirvString(words, idx + 2, idx + wc))) {
                    glslExtId = words[idx + 1];
                }
            } else if (opcode == OP_FDIV) {
                sfuOps++;
            } else if (opcode == OP_EXT_INST && wc >= 5) {
                int setId = words[idx + 3];
                int extOp = words[idx + 4];
                if (setId == glslExtId && isGlslStd450SfuOpcode(extOp)) {
                    sfuOps++;
                }
            }
            idx += wc;
        }
        return sfuOps;
    }

    /** Returns {@code true} if {@code extOp} is a {@code GLSL.std.450} SFU/MUFU instruction. */
    public static boolean isGlslStd450SfuOpcode(int extOp) {
        return (extOp >= GLSL_STD_450_SFU_FIRST && extOp <= GLSL_STD_450_SFU_LAST)
                || extOp == GLSL_STD_450_LENGTH
                || extOp == GLSL_STD_450_DISTANCE
                || extOp == GLSL_STD_450_NORMALIZE;
    }

    private static boolean containsRuntimeArray(int[] members, Set<Integer> runtimeArrayIds) {
        for (int memberTypeId : members) {
            if (runtimeArrayIds.contains(memberTypeId)) {
                return true;
            }
        }
        return false;
    }

    private static final class TypeSizer {
        private final Map<Integer, Integer> scalarSizes;
        private final Map<Integer, int[]> vectorDefs;
        private final Map<Integer, int[]> matrixDefs;
        private final Map<Integer, int[]> arrayDefs;
        private final Map<Integer, Integer> arrayStrides;
        private final Map<Integer, Integer> intConstants;
        private final Map<Integer, int[]> structMembers;
        private final Map<Integer, Integer> cache = new HashMap<>();

        TypeSizer(
                Map<Integer, Integer> scalarSizes,
                Map<Integer, int[]> vectorDefs,
                Map<Integer, int[]> matrixDefs,
                Map<Integer, int[]> arrayDefs,
                Map<Integer, Integer> arrayStrides,
                Map<Integer, Integer> intConstants,
                Map<Integer, int[]> structMembers) {
            this.scalarSizes = scalarSizes;
            this.vectorDefs = vectorDefs;
            this.matrixDefs = matrixDefs;
            this.arrayDefs = arrayDefs;
            this.arrayStrides = arrayStrides;
            this.intConstants = intConstants;
            this.structMembers = structMembers;
        }

        int resolveMemberSize(int typeId, Integer matrixStride) {
            int[] mat = matrixDefs.get(typeId);
            if (mat != null && matrixStride != null && matrixStride > 0) {
                return matrixStride * mat[1];
            }
            return resolveSize(typeId);
        }

        int resolveSize(int typeId) {
            Integer cached = cache.get(typeId);
            if (cached != null) {
                return cached;
            }
            Integer scalar = scalarSizes.get(typeId);
            if (scalar != null) {
                cache.put(typeId, scalar);
                return scalar;
            }
            int[] vec = vectorDefs.get(typeId);
            if (vec != null) {
                int size = resolveSize(vec[0]) * vec[1];
                cache.put(typeId, size);
                return size;
            }
            int[] mat = matrixDefs.get(typeId);
            if (mat != null) {
                int size = resolveSize(mat[0]) * mat[1];
                cache.put(typeId, size);
                return size;
            }
            int[] arr = arrayDefs.get(typeId);
            if (arr != null) {
                int len = intConstants.getOrDefault(arr[1], 1);
                Integer stride = arrayStrides.get(typeId);
                int elemBytes = stride != null && stride > 0 ? stride : resolveSize(arr[0]);
                int size = elemBytes * len;
                cache.put(typeId, size);
                return size;
            }
            int[] members = structMembers.get(typeId);
            if (members != null) {
                int total = 0;
                for (int m : members) {
                    total += resolveSize(m);
                }
                int size = Math.max(4, total);
                cache.put(typeId, size);
                return size;
            }
            return 4;
        }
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
            case OP_NAME ->
                    "OpName %"
                            + words[idx + 1]
                            + " \""
                            + readSpirvString(words, idx + 2, idx + wc)
                            + "\"";
            case OP_MEMBER_NAME ->
                    "OpMemberName %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 2]
                            + " \""
                            + readSpirvString(words, idx + 3, idx + wc)
                            + "\"";
            case OP_ENTRY_POINT ->
                    "OpEntryPoint "
                            + words[idx + 1]
                            + " %"
                            + words[idx + 2]
                            + " \""
                            + readSpirvString(words, idx + 3, idx + wc)
                            + "\"";
            case OP_EXECUTION_MODE -> {
                if (wc >= 6 && words[idx + 2] == EXEC_MODE_LOCAL_SIZE) {
                    yield "OpExecutionMode %"
                            + words[idx + 1]
                            + " LocalSize "
                            + words[idx + 3]
                            + " "
                            + words[idx + 4]
                            + " "
                            + words[idx + 5];
                }
                yield "OpExecutionMode %" + words[idx + 1] + " " + words[idx + 2];
            }
            case OP_CAPABILITY -> "OpCapability " + words[idx + 1];
            case OP_DECORATE -> {
                if (wc >= 4 && words[idx + 2] == DECORATION_SPEC_ID) {
                    yield "OpDecorate %" + words[idx + 1] + " SpecId " + words[idx + 3];
                }
                if (wc >= 4 && words[idx + 2] == DECORATION_ARRAY_STRIDE) {
                    yield "OpDecorate %" + words[idx + 1] + " ArrayStride " + words[idx + 3];
                }
                if (wc >= 4 && words[idx + 2] == DECORATION_BINDING) {
                    yield "OpDecorate %" + words[idx + 1] + " Binding " + words[idx + 3];
                }
                if (wc >= 4 && words[idx + 2] == DECORATION_DESCRIPTOR_SET) {
                    yield "OpDecorate %" + words[idx + 1] + " DescriptorSet " + words[idx + 3];
                }
                yield "OpDecorate %" + words[idx + 1] + " " + words[idx + 2];
            }
            case OP_MEMBER_DECORATE -> {
                if (wc >= 5 && words[idx + 3] == DECORATION_OFFSET) {
                    yield "OpMemberDecorate %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 2]
                            + " Offset "
                            + words[idx + 4];
                }
                if (wc >= 5 && words[idx + 3] == DECORATION_MATRIX_STRIDE) {
                    yield "OpMemberDecorate %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 2]
                            + " MatrixStride "
                            + words[idx + 4];
                }
                if (wc >= 4 && words[idx + 3] == DECORATION_ROW_MAJOR) {
                    yield "OpMemberDecorate %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 2]
                            + " RowMajor";
                }
                if (wc >= 4 && words[idx + 3] == DECORATION_COL_MAJOR) {
                    yield "OpMemberDecorate %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 2]
                            + " ColMajor";
                }
                yield "OpMemberDecorate %"
                        + words[idx + 1]
                        + " "
                        + words[idx + 2]
                        + " "
                        + words[idx + 3];
            }
            case OP_TYPE_INT ->
                    "%" + words[idx + 1] + " = OpTypeInt " + words[idx + 2] + " " + words[idx + 3];
            case OP_TYPE_FLOAT -> "%" + words[idx + 1] + " = OpTypeFloat " + words[idx + 2];
            case OP_TYPE_VECTOR ->
                    "%"
                            + words[idx + 1]
                            + " = OpTypeVector %"
                            + words[idx + 2]
                            + " "
                            + words[idx + 3];
            case OP_TYPE_ARRAY ->
                    "%"
                            + words[idx + 1]
                            + " = OpTypeArray %"
                            + words[idx + 2]
                            + " %"
                            + words[idx + 3];
            case OP_TYPE_RUNTIME_ARRAY ->
                    "%" + words[idx + 1] + " = OpTypeRuntimeArray %" + words[idx + 2];
            case OP_TYPE_STRUCT -> "%" + words[idx + 1] + " = OpTypeStruct";
            case OP_TYPE_IMAGE -> "%" + words[idx + 1] + " = OpTypeImage";
            case OP_TYPE_SAMPLER -> "%" + words[idx + 1] + " = OpTypeSampler";
            case OP_TYPE_SAMPLED_IMAGE -> "%" + words[idx + 1] + " = OpTypeSampledImage";
            case OP_TYPE_POINTER ->
                    "%"
                            + words[idx + 1]
                            + " = OpTypePointer "
                            + words[idx + 2]
                            + " %"
                            + words[idx + 3];
            case OP_SPEC_CONSTANT ->
                    "%"
                            + words[idx + 2]
                            + " = OpSpecConstant %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 3];
            case OP_VARIABLE ->
                    "%"
                            + words[idx + 2]
                            + " = OpVariable %"
                            + words[idx + 1]
                            + " "
                            + words[idx + 3];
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
            throw new IllegalArgumentException(
                    "Invalid SPIR-V magic: 0x" + Integer.toHexString(words[0]));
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
