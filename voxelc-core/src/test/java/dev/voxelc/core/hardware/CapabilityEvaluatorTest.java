package dev.voxelc.core.hardware;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CapabilityEvaluatorTest {

    @Test
    void enforcesStrictPrecedenceOrder() {
        CapabilityEvaluator.CapabilityDecision disabled = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .enabledByUser(false)
                        .initFailed(true)
                        .initFailureReason("init boom")
                        .shaderSharedInt64Atomics(true)
                        .bindlessTextures(true)
                        .subgroupSizeControl(true)
                        .build()
        );
        assertEquals(CapabilityEvaluator.BackendStatus.DISABLED_BY_USER, disabled.status());
        assertFalse(disabled.isActive());

        CapabilityEvaluator.CapabilityDecision unsupported = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .initFailed(true)
                        .initFailureReason("init boom")
                        .build()
        );
        assertEquals(CapabilityEvaluator.BackendStatus.UNSUPPORTED_BACKEND, unsupported.status());

        CapabilityEvaluator.CapabilityDecision missingShaderInt64 = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderBufferInt64Atomics(true)
                        .initFailed(true)
                        .initFailureReason("init boom")
                        .build()
        );
        assertEquals(CapabilityEvaluator.BackendStatus.MISSING_INT64_ATOMICS, missingShaderInt64.status());

        CapabilityEvaluator.CapabilityDecision missingBufferAtomics = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .initFailed(true)
                        .initFailureReason("init boom")
                        .build()
        );
        assertEquals(CapabilityEvaluator.BackendStatus.MISSING_INT64_ATOMICS, missingBufferAtomics.status());

        CapabilityEvaluator.CapabilityDecision initFailed = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .initFailed(true)
                        .initFailureReason("pipeline compile failed")
                        .shaderSharedInt64Atomics(true)
                        .bindlessTextures(true)
                        .build()
        );
        assertEquals(CapabilityEvaluator.BackendStatus.INIT_FAILED, initFailed.status());
        assertEquals("pipeline compile failed", initFailed.reason());
    }

    @Test
    void returnsActiveAndPreservesOptionalCapabilities() {
        CapabilityEvaluator.CapabilityDecision active = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .shaderSharedInt64Atomics(true)
                        .subgroupSizeControl(true)
                        .build()
        );
        assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, active.status());
        assertTrue(active.isActive());
        assertTrue(active.shaderSharedInt64Atomics());
        assertFalse(active.bindlessTextures());
        assertTrue(active.subgroupSizeControl());
    }
}
