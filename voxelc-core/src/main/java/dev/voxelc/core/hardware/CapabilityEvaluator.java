package dev.voxelc.core.hardware;

import java.util.Objects;

/**
 * Evaluates Vulkan backend readiness and optional compute extensions according to Spec Section 4.1.
 */
public final class CapabilityEvaluator {

    private CapabilityEvaluator() {
    }

    /**
     * Backend lifecycle and readiness status in strict evaluation precedence order.
     */
    public enum BackendStatus {
        DISABLED_BY_USER,
        UNSUPPORTED_BACKEND,
        MISSING_INT64_ATOMICS,
        INIT_FAILED,
        ACTIVE
    }

    /**
     * Probed capability input supplied by the adapter/Vulkan device probe.
     *
     * @param enabledByUser            whether VoxelC is enabled by user configuration
     * @param vulkanBackendAvailable   whether a Vulkan 1.2+ Renderpearl backend is active
     * @param shaderInt64              whether {@code shaderInt64} is enabled
     * @param shaderBufferInt64Atomics whether mandatory {@code shaderBufferInt64Atomics} is enabled
     * @param initFailed               whether pipeline/arena initialization previously failed
     * @param initFailureReason        optional failure detail when {@code initFailed} is true
     * @param shaderSharedInt64Atomics whether optional {@code shaderSharedInt64Atomics} is enabled
     * @param bindlessTextures         whether optional Vulkan 1.2 bindless descriptor indexing is enabled
     * @param subgroupSizeControl      whether optional subgroup size control is enabled
     * @param samplerFilterMinmax      whether optional Vulkan 1.2 {@code samplerFilterMinmax} is enabled
     * @param fastHalf                 whether {@code fast_half} ({@code USE_FAST_HALF=1}) should map to {@code half}
     */
    public record CapabilityInput(
            boolean enabledByUser,
            boolean vulkanBackendAvailable,
            boolean shaderInt64,
            boolean shaderBufferInt64Atomics,
            boolean initFailed,
            String initFailureReason,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl,
            boolean samplerFilterMinmax,
            boolean fastHalf
    ) {
        public CapabilityInput {
            initFailureReason = initFailureReason == null ? "" : initFailureReason;
        }

        /**
         * Returns a new {@link Builder} for constructing {@link CapabilityInput} instances.
         *
         * @return new builder
         */
        public static Builder builder() {
            return new Builder();
        }

        /**
         * Fluent builder for {@link CapabilityInput}.
         */
        public static final class Builder {
            private boolean enabledByUser = true;
            private boolean vulkanBackendAvailable;
            private boolean shaderInt64;
            private boolean shaderBufferInt64Atomics;
            private boolean initFailed;
            private String initFailureReason = "";
            private boolean shaderSharedInt64Atomics;
            private boolean bindlessTextures;
            private boolean subgroupSizeControl;
            private boolean samplerFilterMinmax;
            private boolean fastHalf;

            private Builder() {
            }

            public Builder enabledByUser(boolean v) { this.enabledByUser = v; return this; }
            public Builder vulkanBackendAvailable(boolean v) { this.vulkanBackendAvailable = v; return this; }
            public Builder shaderInt64(boolean v) { this.shaderInt64 = v; return this; }
            public Builder shaderBufferInt64Atomics(boolean v) { this.shaderBufferInt64Atomics = v; return this; }
            public Builder initFailed(boolean v) { this.initFailed = v; return this; }
            public Builder initFailureReason(String v) { this.initFailureReason = v; return this; }
            public Builder shaderSharedInt64Atomics(boolean v) { this.shaderSharedInt64Atomics = v; return this; }
            public Builder bindlessTextures(boolean v) { this.bindlessTextures = v; return this; }
            public Builder subgroupSizeControl(boolean v) { this.subgroupSizeControl = v; return this; }
            public Builder samplerFilterMinmax(boolean v) { this.samplerFilterMinmax = v; return this; }
            public Builder fastHalf(boolean v) { this.fastHalf = v; return this; }

            /**
             * Builds the immutable {@link CapabilityInput} record.
             *
             * @return new capability input instance
             */
            public CapabilityInput build() {
                return new CapabilityInput(
                        enabledByUser, vulkanBackendAvailable, shaderInt64,
                        shaderBufferInt64Atomics, initFailed, initFailureReason,
                        shaderSharedInt64Atomics, bindlessTextures, subgroupSizeControl,
                        samplerFilterMinmax, fastHalf
                );
            }
        }
    }

    /**
     * Evaluated capability decision preserving optional feature availability.
     *
     * @param status                   resulting backend status
     * @param reason                   human-readable diagnostic reason
     * @param shaderSharedInt64Atomics whether optional 64-bit shared-memory atomics are usable
     * @param bindlessTextures         whether optional bindless textures are usable
     * @param subgroupSizeControl      whether optional subgroup size control is usable
     * @param samplerFilterMinmax      whether optional {@code samplerFilterMinmax} MIN/MAX reduction is usable
     * @param fastHalf                 whether {@code fast_half} ({@code USE_FAST_HALF=1}) should map to {@code half}
     */
    public record CapabilityDecision(
            BackendStatus status,
            String reason,
            boolean shaderSharedInt64Atomics,
            boolean bindlessTextures,
            boolean subgroupSizeControl,
            boolean samplerFilterMinmax,
            boolean fastHalf
    ) {
        public CapabilityDecision {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(reason, "reason");
        }

        /**
         * Returns whether VoxelC compute rendering is active.
         *
         * @return {@code true} when {@link #status()} is {@link BackendStatus#ACTIVE}
         */
        public boolean isActive() {
            return status == BackendStatus.ACTIVE;
        }
    }

    /**
     * Evaluates capability precedence:
     * {@code DISABLED_BY_USER -> UNSUPPORTED_BACKEND -> MISSING_INT64_ATOMICS -> INIT_FAILED -> ACTIVE}.
     *
     * @param input capability probe inputs
     * @return evaluated decision
     */
    public static CapabilityDecision evaluate(CapabilityInput input) {
        Objects.requireNonNull(input, "input");
        if (!input.enabledByUser()) {
            return decision(BackendStatus.DISABLED_BY_USER, "Disabled by user configuration", input);
        }
        if (!input.vulkanBackendAvailable()) {
            return decision(BackendStatus.UNSUPPORTED_BACKEND, "Vulkan 1.2+ backend not available", input);
        }
        if (!input.shaderInt64() || !input.shaderBufferInt64Atomics()) {
            return decision(
                    BackendStatus.MISSING_INT64_ATOMICS,
                    "Missing mandatory Vulkan 1.2 shaderInt64 / shaderBufferInt64Atomics",
                    input
            );
        }
        if (input.initFailed()) {
            String reason = input.initFailureReason().isBlank()
                    ? "VoxelC initialization failed"
                    : input.initFailureReason();
            return decision(BackendStatus.INIT_FAILED, reason, input);
        }
        return decision(BackendStatus.ACTIVE, "Active", input);
    }

    private static CapabilityDecision decision(
            BackendStatus status,
            String reason,
            CapabilityInput input
    ) {
        return new CapabilityDecision(
                status,
                reason,
                input.shaderSharedInt64Atomics(),
                input.bindlessTextures(),
                input.subgroupSizeControl(),
                input.samplerFilterMinmax(),
                input.fastHalf()
        );
    }
}
