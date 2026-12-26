package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Contract tests confirming all VisBuffer passes compile cleanly on the unified 8x4-swizzled {@code
 * VisBufferSsbo} path across all 3 wired SSBO profiles (after retiring unwired {@code R64_UINT}).
 */
@Tag("contract")
final class Tier2VisImageAndBarContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "passes/clear, clearMain",
        "passes/quad_setup, quadSetupMain",
        "passes/quad_setup_dynamic, quadSetupDynamicMain",
        "passes/raster_larrabee, rasterLarrabeeMain",
        "passes/hiz_build_pass_a, hiZBuildPassAMain",
        "passes/hiz_build_pass_b, hiZBuildPassBMain",
        "passes/blit_voxel, blitVoxelMain",
        "passes/blit_general, blitGeneralMain",
        "passes/debug_blit, debugBlitMain"
    })
    void visBufferPassesCompileAcrossWiredSsboProfiles(String moduleName, String entryPoint) {
        for (BackendProfile profile : BackendProfile.values()) {
            CompiledArtifact compiled =
                    compiler.compile(
                            CompileRequest.classpath(
                                    moduleName,
                                    entryPoint,
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(
                                            Map.of(),
                                            BackendConfigGenerator.generateOverlay(profile))));
            SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
            SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
        }
    }

    @Test
    void unwiredR64VisBufferAndILightGridAreRetiredFromBackendInterfaces() throws IOException {
        String ifaces =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/backend_interfaces.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(ifaces.contains("VisBufferImageR64"));
        assertFalse(ifaces.contains("interface IVisBuffer"));
        assertFalse(ifaces.contains("interface ILightGrid"));
        assertTrue(ifaces.contains("struct VisBufferSsbo"));
    }
}
