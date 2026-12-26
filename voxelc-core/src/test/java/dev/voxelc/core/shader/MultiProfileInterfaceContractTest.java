package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Verifies Slang {@code interface} abstractions and multi-profile compilation across all discrete
 * {@link BackendProfile}s without hardware {@code #if} branching in compute passes.
 */
@Tag("contract")
class MultiProfileInterfaceContractTest {

    private static final List<String> FORBIDDEN_MACROS =
            List.of(
                    "USE_VIS_R64_IMAGE",
                    "USE_SAMPLER_FILTER_MINMAX",
                    "USE_SAMPLER_MINMAX",
                    "USE_FAST_HALF",
                    "USE_SHARED_INT64_ATOMICS");

    @Test
    void noHardwareMacroBranchingInPassesOrCommonModules() throws IOException {
        Path shaderRoot = Path.of("src/main/resources/assets/voxelc/shaders");
        if (!Files.isDirectory(shaderRoot)) {
            shaderRoot = Path.of("voxelc-core/src/main/resources/assets/voxelc/shaders");
        }
        assertTrue(Files.isDirectory(shaderRoot), "Shader root not found: " + shaderRoot);

        try (Stream<Path> walk = Files.walk(shaderRoot.resolve("passes"))) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(file);
                for (String macro : FORBIDDEN_MACROS) {
                    assertFalse(
                            text.contains("#if " + macro) || text.contains("#if !" + macro),
                            "Forbidden macro #if " + macro + " in " + file.getFileName());
                }
            }
        }

        String interfacesText =
                Files.readString(shaderRoot.resolve("common/backend_interfaces.slang"));
        assertFalse(interfacesText.contains("interface IVisBuffer"));
        assertFalse(interfacesText.contains("VisBufferImageR64"));
        assertFalse(interfacesText.contains("interface ILightGrid"));
        assertTrue(interfacesText.contains("struct VisBufferSsbo"));
        assertTrue(interfacesText.contains("interface IHiZQuery"));
        assertTrue(interfacesText.contains("interface ISubgroupMath"));
        assertTrue(
                interfacesText.contains("kIsWave32Guaranteed"),
                "ISubgroupMath must expose compile-time constant kIsWave32Guaranteed");
        assertTrue(interfacesText.contains("interface IPrecisionPolicy"));
        assertTrue(interfacesText.contains("interface IPackedMath"));
    }

    @Test
    void wave32ProfilePrunesNonWave32FallbackInstructionsInSpirv() {
        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            VirtualShaderOverlay wave32Overlay =
                    BackendConfigGenerator.generateOverlay(BackendProfile.IMR_SSBO_MINMAX);
            for (ComputePassId pass :
                    List.of(
                            ComputePassId.RASTER_LARRABEE,
                            ComputePassId.RASTER_LARRABEE_CUTOUT,
                            ComputePassId.RASTER_TRANSLUCENT)) {
                String path = pass.shaderPath();
                String moduleName =
                        path.endsWith(".slang")
                                ? path.substring(0, path.length() - ".slang".length())
                                : path;
                CompiledArtifact artifact =
                        backend.compile(
                                CompileRequest.classpath(
                                        moduleName,
                                        pass.entryPoint(),
                                        ShaderCompileOptions.spirv15(
                                                pass.compileMacros(), wave32Overlay)));
                assertFalse(
                        SpirvTestAssertions.hasBuiltInDecoration(
                                artifact.bytecode(), SpirvTestAssertions.BUILT_IN_SUBGROUP_SIZE),
                        pass
                                + " under kProfileWave32=true must prune SubgroupGeneric/SubgroupSize fallback");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(BackendProfile.class)
    void allComputePassesCompileAcrossDiscreteBackendProfile(BackendProfile profile) {
        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            VirtualShaderOverlay overlay = BackendConfigGenerator.generateOverlay(profile);
            for (ComputePassId pass : ComputePassId.values()) {
                String path = pass.shaderPath();
                String moduleName =
                        path.endsWith(".slang")
                                ? path.substring(0, path.length() - ".slang".length())
                                : path;
                ShaderCompileOptions options =
                        ShaderCompileOptions.spirv15(pass.compileMacros(), overlay);
                CompiledArtifact artifact =
                        backend.compile(
                                CompileRequest.classpath(moduleName, pass.entryPoint(), options));
                assertTrue(
                        artifact.bytecode().length > 16,
                        "Empty SPIR-V for " + pass + " under profile " + profile);
            }
        }
    }
}
