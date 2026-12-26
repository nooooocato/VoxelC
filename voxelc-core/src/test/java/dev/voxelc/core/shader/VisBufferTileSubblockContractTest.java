package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Contract tests for Phase 3 Task 1: Tile-Subblock-Major {@code VisBufferSsbo} layout, {@code
 * ViewportSizing} padded allocation, coalesced {@code clear.slang}, and zero raw linear {@code
 * visBuffer} indexing outside {@code backend_interfaces.slang}.
 */
@Tag("contract")
final class VisBufferTileSubblockContractTest {

    private static final Path SHADERS_ROOT = Path.of("src/main/resources/assets/voxelc/shaders");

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

    private static int visSsboTileSubblockIndex(int x, int y, int width) {
        int numTilesX = (width + 31) >>> 5;
        int tx = x >>> 5;
        int ty = y >>> 5;
        int lx = x & 31;
        int ly = y & 31;
        int sb = (ly & 0x1C) | (lx >>> 3);
        int lane = ((ly & 3) << 3) | (lx & 7);
        return ((ty * numTilesX + tx) << 10) | (sb << 5) | lane;
    }

    @Test
    void tileSubblockMappingIsBijectiveAndMatchesLarrabeeSubblocks() {
        int[][] dims = {{1, 1}, {32, 32}, {65, 33}, {1920, 1009}};
        for (int[] dim : dims) {
            int w = dim[0];
            int h = dim[1];
            ViewportSizing sizing = ViewportSizing.compute(w, h, 1024, 1024);
            int expectedSlots = sizing.totalTiles() * 1024;
            assertEquals(
                    (long) expectedSlots * VisBuffer64.BYTE_SIZE,
                    sizing.visBufferBytes(),
                    "visBufferBytes must allocate full 32x32 tiles for " + w + "x" + h);

            BitSet seen = new BitSet(expectedSlots);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int idx = visSsboTileSubblockIndex(x, y, w);
                    assertTrue(
                            idx >= 0 && idx < expectedSlots,
                            "Index out of bounds at " + x + "," + y);
                    assertFalse(seen.get(idx), "Duplicate SSBO index at " + x + "," + y);
                    seen.set(idx);
                }
            }
            assertEquals(w * h, seen.cardinality());

            if (w >= 32 && h >= 32) {
                for (int sb = 0; sb < 32; sb++) {
                    int base = visSsboTileSubblockIndex((sb & 3) * 8, (sb >>> 2) * 4, w);
                    for (int lane = 0; lane < 32; lane++) {
                        int px = (sb & 3) * 8 + (lane & 7);
                        int py = (sb >>> 2) * 4 + (lane >>> 3);
                        assertEquals(
                                base + lane,
                                visSsboTileSubblockIndex(px, py, w),
                                "8x4 subblock must map contiguously to Larrabee slot sb*32+lane");
                    }
                }
            }
        }
    }

    @Test
    void backendInterfacesUsesTileSubblockSsboAnd2dImageWithoutLinearPassIndexing()
            throws IOException {
        String backend =
                Files.readString(
                        SHADERS_ROOT.resolve("common/backend_interfaces.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                backend.contains("visPixelTileSubblockIndex("),
                "backend_interfaces.slang must expose visPixelTileSubblockIndex");
        assertTrue(
                backend.contains("clearEntry("),
                "VisBufferSsbo must expose clearEntry for backend-optimal VisBuffer clearing");
        assertFalse(
                backend.contains("coord.y * width + coord.x"),
                "VisBufferSsbo must not use row-major coord.y * width + coord.x indexing");
        assertFalse(
                backend.contains("VisBufferImageR64"),
                "Unwired VisBufferImageR64 must remain retired");

        String clearSrc =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/clear.slang"), StandardCharsets.UTF_8);
        assertTrue(
                clearSrc.contains("clearVisEntry("),
                "clear.slang must clear uVisBuffer via clearVisEntry abstraction");
        assertFalse(
                clearSrc.contains("idx % width"),
                "clear.slang must not divide by width when clearing via ActiveVisBuffer");

        List<String> guardedFiles =
                List.of(
                        "api/voxelc_api.slang",
                        "common/visibility.slang",
                        "common/quad_setup_common.slang",
                        "passes/clear.slang",
                        "passes/quad_setup.slang",
                        "passes/quad_setup_general.slang",
                        "passes/quad_setup_dynamic.slang",
                        "passes/raster_larrabee.slang",
                        "passes/hiz_build_pass_a.slang",
                        "passes/blit_voxel.slang",
                        "passes/blit_general.slang",
                        "passes/debug_blit.slang");
        for (String rel : guardedFiles) {
            String src = Files.readString(SHADERS_ROOT.resolve(rel), StandardCharsets.UTF_8);
            assertFalse(
                    src.contains("visBuffer["),
                    rel + " must not index raw visBuffer[...] directly");
            assertFalse(
                    src.contains("uVisBuffer["),
                    rel + " must not index raw uVisBuffer[...] directly");
            assertFalse(
                    src.contains("g_VisBuffer["),
                    rel + " must not index raw g_VisBuffer[...] directly");
            assertFalse(
                    src.contains("coord.y * width"),
                    rel + " must not compute linear row-major coord.y * width");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "passes/clear, clearMain",
        "passes/raster_larrabee, rasterLarrabeeMain",
        "passes/hiz_build_pass_a, hiZBuildPassAMain",
        "passes/blit_voxel, blitVoxelMain"
    })
    void updatedVisBufferPassesCompileUnderSsboProfiles(String moduleName, String entryPoint) {
        for (BackendProfile profile :
                new BackendProfile[] {
                    BackendProfile.BASELINE_SSBO, BackendProfile.IMR_SSBO_MINMAX
                }) {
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
}
