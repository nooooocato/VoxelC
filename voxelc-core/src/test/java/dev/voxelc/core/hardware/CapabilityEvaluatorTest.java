package dev.voxelc.core.hardware;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CapabilityEvaluatorTest {

    @Test
    void enforcesStrictPrecedenceOrder() {
        CapabilityEvaluator.CapabilityDecision disabled = CapabilityEvaluator.evaluate(
                new CapabilityEvaluator.CapabilityInput(
                        false, false, false, false, true, "init boom", true, true, true
                )
        );
        assertEquals(CapabilityEvaluator.BackendStatus.DISABLED_BY_USER, disabled.status());
        assertFalse(disabled.isActive());

        CapabilityEvaluator.CapabilityDecision unsupported = CapabilityEvaluator.evaluate(
                new CapabilityEvaluator.CapabilityInput(
                        true, false, false, false, true, "init boom", false, false, false
                )
        );
        assertEquals(CapabilityEvaluator.BackendStatus.UNSUPPORTED_BACKEND, unsupported.status());

        CapabilityEvaluator.CapabilityDecision missingShaderInt64 = CapabilityEvaluator.evaluate(
                new CapabilityEvaluator.CapabilityInput(
                        true, true, false, true, true, "init boom", false, false, false
                )
        );
        assertEquals(CapabilityEvaluator.BackendStatus.MISSING_INT64_ATOMICS, missingShaderInt64.status());

        CapabilityEvaluator.CapabilityDecision missingBufferAtomics = CapabilityEvaluator.evaluate(
                new CapabilityEvaluator.CapabilityInput(
                        true, true, true, false, true, "init boom", false, false, false
                )
        );
        assertEquals(CapabilityEvaluator.BackendStatus.MISSING_INT64_ATOMICS, missingBufferAtomics.status());

        CapabilityEvaluator.CapabilityDecision initFailed = CapabilityEvaluator.evaluate(
                new CapabilityEvaluator.CapabilityInput(
                        true, true, true, true, true, "pipeline compile failed", true, true, false
                )
        );
        assertEquals(CapabilityEvaluator.BackendStatus.INIT_FAILED, initFailed.status());
        assertEquals("pipeline compile failed", initFailed.reason());
    }

    @Test
    void returnsActiveAndPreservesOptionalCapabilities() {
        CapabilityEvaluator.CapabilityDecision active = CapabilityEvaluator.evaluate(
                new CapabilityEvaluator.CapabilityInput(
                        true, true, true, true, false, "", true, false, true
                )
        );
        assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, active.status());
        assertTrue(active.isActive());
        assertTrue(active.shaderSharedInt64Atomics());
        assertFalse(active.bindlessTextures());
        assertTrue(active.subgroupSizeControl());
    }
}
