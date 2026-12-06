package dev.voxelc.compiler.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure Service Provider Interface (SPI) for compiling VoxelC shaders without exposing
 * third-party compiler bindings (such as {@code io.github.refux.slang.*}) to callers.
 */
public interface ShaderCompilerBackend extends AutoCloseable {

    /**
     * Returns a stable identifier for this compiler backend (e.g. {@code "refux-slang"}).
     *
     * @return backend identifier
     */
    String backendId();

    /**
     * Returns the underlying compiler build/version tag for diagnostics and cache keys.
     *
     * @return compiler version tag
     */
    String compilerVersionTag();

    /**
     * Compiles a single shader entry point according to {@code request}.
     *
     * @param request compilation request
     * @return compiled artifact and diagnostics
     * @throws ShaderCompilationException if compilation or linking fails
     */
    CompiledArtifact compile(CompileRequest request);

    /**
     * Compiles a batch of requests in request order.
     *
     * @param requests compilation requests
     * @return compiled artifacts in the same order as {@code requests}
     * @throws ShaderCompilationException if any request fails
     */
    default List<CompiledArtifact> compileBatch(List<CompileRequest> requests) {
        Objects.requireNonNull(requests, "requests");
        if (requests.isEmpty()) {
            return List.of();
        }
        List<CompiledArtifact> results = new ArrayList<>(requests.size());
        for (CompileRequest request : requests) {
            results.add(compile(request));
        }
        return results;
    }

    /**
     * Returns the on-disk cache hit count, or {@code 0} if caching is disabled.
     *
     * @return cache hit count
     */
    default long cacheHitCount() {
        return 0L;
    }

    /**
     * Returns the on-disk cache miss count, or {@code 0} if caching is disabled.
     *
     * @return cache miss count
     */
    default long cacheMissCount() {
        return 0L;
    }

    /**
     * Invalidates any in-memory shader source, digest, or pooled compiler session caches so
     * subsequent compilations re-read live workspace {@code .slang} files on disk.
     */
    default void invalidateSourceCaches() {
    }

    @Override
    void close();
}
