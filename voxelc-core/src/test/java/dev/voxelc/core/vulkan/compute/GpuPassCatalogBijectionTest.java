package dev.voxelc.core.vulkan.compute;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.GpuPassId;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L1 contract test enforcing 100% bijection between {@link ComputePassId} and {@link
 * GpuPassId#shaderPassNames()}, plus verifying {@code tools/LiveGpuCheck.java} consumes the
 * server-served pass catalog instead of maintaining a duplicate hardcoded pass-name array.
 */
@Tag("contract")
final class GpuPassCatalogBijectionTest {

    /**
     * Explicit non-compute profiler/graphics pass names permitted in {@link
     * GpuPassId#shaderPassNames()}.
     */
    private static final Set<String> NON_COMPUTE_PROFILER_PASS_NAMES =
            Set.of("HIZ_BUILD", "PHASE2", "RESOLVE", "TRANSFER", "HAND_SUBFRAME");

    @Test
    void computePassIdsAndGpuPassShaderNamesMaintainExactBijection() {
        Map<String, GpuPassId> ownerByShaderName = new HashMap<>();
        List<String> duplicates = new ArrayList<>();
        for (GpuPassId pass : GpuPassId.values()) {
            for (String shaderName : pass.shaderPassNames()) {
                GpuPassId prev = ownerByShaderName.put(shaderName, pass);
                if (prev != null) {
                    duplicates.add(shaderName + " mapped by both " + prev + " and " + pass);
                }
            }
        }
        assertTrue(
                duplicates.isEmpty(),
                "Duplicate shaderPassNames across GpuPassId entries: " + duplicates);

        Set<String> computePassNames = new HashSet<>();
        List<String> missingComputePasses = new ArrayList<>();
        for (ComputePassId computePass : ComputePassId.values()) {
            computePassNames.add(computePass.name());
            if (!ownerByShaderName.containsKey(computePass.name())) {
                missingComputePasses.add(computePass.name());
            }
        }
        assertTrue(
                missingComputePasses.isEmpty(),
                "ComputePassId entries missing from GpuPassId.shaderPassNames(): "
                        + missingComputePasses);

        List<String> orphanShaderNames = new ArrayList<>();
        for (String shaderName : ownerByShaderName.keySet()) {
            if (!computePassNames.contains(shaderName)
                    && !NON_COMPUTE_PROFILER_PASS_NAMES.contains(shaderName)) {
                orphanShaderNames.add(
                        shaderName + " (in " + ownerByShaderName.get(shaderName) + ")");
            }
        }
        assertTrue(
                orphanShaderNames.isEmpty(),
                "Orphan GpuPassId.shaderPassNames() with no matching ComputePassId or profiler pass: "
                        + orphanShaderNames);
    }

    @Test
    void liveGpuCheckUsesDynamicPassCatalogWithoutHardcodedPassNamesArray() throws Exception {
        Path repoRoot = findRepoRoot();
        String src = Files.readString(repoRoot.resolve("tools/LiveGpuCheck.java"));
        assertFalse(
                src.contains("PASS_NAMES"),
                "tools/LiveGpuCheck.java must consume /api/metrics & /api/shader-isa passCatalog dynamically "
                        + "rather than maintaining a hardcoded PASS_NAMES array");
        assertTrue(
                src.contains("passCatalog"),
                "tools/LiveGpuCheck.java must read passCatalog from the Web Inspector API");
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
