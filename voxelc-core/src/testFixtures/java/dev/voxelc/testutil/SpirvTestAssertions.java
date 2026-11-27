package dev.voxelc.testutil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** SPIR-V opcode {@code OpTypeArray}. */
    private static final int OP_TYPE_ARRAY = 28;

    /** SPIR-V opcode {@code OpTypeRuntimeArray}. */
    private static final int OP_TYPE_RUNTIME_ARRAY = 29;

    /** SPIR-V opcode {@code OpDecorate}. */
    private static final int OP_DECORATE = 71;

    /** SPIR-V decoration {@code ArrayStride}. */
    private static final int DECORATION_ARRAY_STRIDE = 6;

    private SpirvTestAssertions() {
    }

    /**
     * Asserts that {@code spirv} is a structurally valid little-endian SPIR-V binary.
     *
     * @param spirv compiled SPIR-V bytes
     */
    public static void assertValidSpirv(byte[] spirv) {
        assertNotNull(spirv, "SPIR-V bytecode must not be null");
        assertTrue(spirv.length >= HEADER_WORDS * Integer.BYTES,
                "SPIR-V bytecode shorter than 20-byte header: " + spirv.length);
        assertEquals(0, spirv.length % Integer.BYTES,
                "SPIR-V bytecode length must be a multiple of 4 bytes: " + spirv.length);

        int[] words = toWords(spirv);
        assertEquals(SPIRV_MAGIC, words[0],
                "Invalid SPIR-V magic: 0x" + Integer.toHexString(words[0]));

        int index = HEADER_WORDS;
        while (index < words.length) {
            int wordCount = words[index] >>> 16;
            assertTrue(wordCount >= 1, "Invalid SPIR-V instruction wordCount=0 at word " + index);
            assertTrue(index + wordCount <= words.length,
                    "Truncated SPIR-V instruction at word " + index + " (wordCount=" + wordCount + ")");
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
        assertTrue(actualVersion >= minVersion,
                "Expected SPIR-V >= " + major + "." + minor
                        + " but got " + actualMajor + "." + actualMinor);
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
     * Extracts a mapping of element struct name (from {@code OpName}) to {@code ArrayStride}
     * for every {@code OpTypeRuntimeArray} / {@code OpTypeArray} whose element type has a name.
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
     * @param spirv           compiled SPIR-V bytes
     * @param expectedStrides expected byte strides
     */
    public static void assertContainsArrayStrides(byte[] spirv, int... expectedStrides) {
        Objects.requireNonNull(expectedStrides, "expectedStrides");
        Set<Integer> actual = extractArrayStrides(spirv);
        for (int expected : expectedStrides) {
            assertTrue(actual.contains(expected),
                    "Missing expected SPIR-V ArrayStride=" + expected
                            + " (actual strides=" + actual + ")");
        }
    }

    /**
     * Asserts that the named struct's array decoration has the exact expected {@code ArrayStride}.
     *
     * @param spirv          compiled SPIR-V bytes
     * @param structName     struct name emitted in {@code OpName}
     * @param expectedStride expected {@code std430} byte stride
     */
    public static void assertStructArrayStride(
            byte[] spirv,
            String structName,
            int expectedStride) {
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
        assertNotNull(actual,
                "Struct '" + structName + "' not found in SPIR-V ArrayStride table: " + named);
        assertEquals(expectedStride, actual.intValue(),
                "ArrayStride mismatch for struct '" + structName + "'");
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
