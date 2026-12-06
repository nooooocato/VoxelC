package dev.voxelc.adapter.render;

import java.util.Objects;

/**
 * Structured outcome of an awaitable live {@code .slang} shader hot-reload after render-thread
 * {@code VulkanComputePipelineSet} swap and {@code /api/shader-isa} publication.
 *
 * @param ok                    {@code true} when compilation, PSO swap, and ISA refresh succeeded
 * @param shaderRecompileCount  cumulative count of successful seamless shader swaps
 * @param reloadAttemptCount    cumulative count of seamless reload attempts initiated
 * @param compileDurationMs     elapsed shader compilation time in milliseconds
 * @param lastError             empty on success, or diagnostic failure message
 * @param refreshedIsaPassCount number of compute passes whose ISA reports were refreshed
 */
public record ShaderReloadOutcome(
        boolean ok,
        int shaderRecompileCount,
        int reloadAttemptCount,
        long compileDurationMs,
        String lastError,
        int refreshedIsaPassCount
) {

    /** Validates non-null error string. */
    public ShaderReloadOutcome {
        lastError = Objects.requireNonNullElse(lastError, "");
    }
}
