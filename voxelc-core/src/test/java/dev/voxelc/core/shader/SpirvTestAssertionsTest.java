package dev.voxelc.core.shader;

import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link SpirvTestAssertions} binary instruction parsing.
 */
@Tag("contract")
final class SpirvTestAssertionsTest {

    @Test
    void parsesSyntheticSpirvArrayStridesAndStructNames() {
        byte[] spirv = buildSyntheticSpirv(
                0x00010500, // SPIR-V 1.5
                new int[][]{
                        // OpCapability Shader (1)
                        { (2 << 16) | 17, 1 },
                        // OpName %10 "QuadData" (8 chars + null = 9 bytes -> 3 words, total 5 words)
                        { (5 << 16) | 5, 10, 0x64617551, 0x61746144, 0x00000000 },
                        // OpDecorate %11 ArrayStride 8
                        { (4 << 16) | 71, 11, 6, 8 },
                        // OpTypeRuntimeArray %11 %10
                        { (3 << 16) | 29, 11, 10 }
                }
        );

        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
        assertEquals(Set.of(8), SpirvTestAssertions.extractArrayStrides(spirv));
        assertEquals(Map.of("QuadData", 8), SpirvTestAssertions.extractNamedStructArrayStrides(spirv));
        SpirvTestAssertions.assertStructArrayStride(spirv, "QuadData", 8);
        assertTrue(SpirvTestAssertions.extractCapabilities(spirv).contains(1));
    }

    @Test
    void rejectsInvalidMagicAndTruncatedHeader() {
        assertThrows(AssertionFailedError.class, () -> SpirvTestAssertions.assertValidSpirv(new byte[8]));

        byte[] badMagic = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0xDEADBEEF)
                .putInt(0x00010500)
                .putInt(0)
                .putInt(1)
                .putInt(0)
                .array();
        assertThrows(AssertionFailedError.class, () -> SpirvTestAssertions.assertValidSpirv(badMagic));
    }

    private static byte[] buildSyntheticSpirv(int version, int[][] instructions) {
        int totalWords = 5;
        for (int[] inst : instructions) {
            totalWords += inst.length;
        }
        ByteBuffer buf = ByteBuffer.allocate(totalWords * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(SpirvTestAssertions.SPIRV_MAGIC);
        buf.putInt(version);
        buf.putInt(0);
        buf.putInt(32);
        buf.putInt(0);
        for (int[] inst : instructions) {
            for (int w : inst) {
                buf.putInt(w);
            }
        }
        return buf.array();
    }
}
