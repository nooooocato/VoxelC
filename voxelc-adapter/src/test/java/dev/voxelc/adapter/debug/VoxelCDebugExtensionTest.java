package dev.voxelc.adapter.debug;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import org.junit.jupiter.api.Test;

final class VoxelCDebugExtensionTest {

    @Test
    void noOpExtensionNeverEvaluatesShiftHeldSupplierOnClientTick() {
        assertDoesNotThrow(
                () ->
                        VoxelCDebugExtension.NO_OP.onClientTick(
                                null,
                                () -> {
                                    throw new AssertionError(
                                            "NO_OP must not eagerly evaluate shiftHeldSupplier");
                                }),
                "Production NO_OP extension must stay strictly zero-allocation on client tick");
    }
}
