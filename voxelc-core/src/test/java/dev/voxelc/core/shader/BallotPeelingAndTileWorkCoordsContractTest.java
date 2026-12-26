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
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Contract tests for Stage 1 Phase 2 Task 2:
 *
 * <ul>
 *   <li>{@code common/subgroup_ballot.slang}: bounded {@code kMaxPeelIters = 2u} {@code
 *       VOTE.BALLOT} peeling with fire-and-forget 2-arg {@code RED.E.ADD} fallback and zero {@code
 *       WaveMatch} / {@code OpGroupNonUniformPartitionNV} (opcode 5296).
 *   <li>{@code TileWorkItem.flags[31:4]} packs 14-bit {@code (tx, ty)} coordinates while preserving
 *       linear {@code +0 tileId}, eliminating per-workgroup {@code / numTilesX} and {@code %
 *       numTilesX} in {@code raster_larrabee.slang} and {@code raster_translucent.slang}.
 * </ul>
 */
@Tag("contract")
final class BallotPeelingAndTileWorkCoordsContractTest {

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

    @Test
    void subgroupBallotLibraryDefinesBoundedTwoIterPeelingAndIsWiredIntoSetupAndScatter()
            throws IOException {
        Path ballotPath = SHADERS_ROOT.resolve("common/subgroup_ballot.slang");
        assertTrue(Files.exists(ballotPath), "common/subgroup_ballot.slang must exist");

        String ballotSrc = Files.readString(ballotPath, StandardCharsets.UTF_8);
        assertTrue(
                ballotSrc.contains("kMaxPeelIters = 2u"),
                "subgroup_ballot.slang must bound peeling to kMaxPeelIters = 2u");
        assertTrue(
                ballotSrc.contains("WaveReadLaneFirst("),
                "subgroup_ballot.slang must elect leader key via WaveReadLaneFirst");
        assertTrue(
                ballotSrc.contains("ActiveSubgroupMath.ballotCount("),
                "subgroup_ballot.slang must count matching lanes via ActiveSubgroupMath.ballotCount");
        assertTrue(
                ballotSrc.contains("wavePeelAddTileCountsAndFlags("),
                "subgroup_ballot.slang must expose wavePeelAddTileCountsAndFlags");
        assertTrue(
                ballotSrc.contains("wavePeelScatterSingleTile("),
                "subgroup_ballot.slang must expose wavePeelScatterSingleTile");
        assertFalse(
                ballotSrc.contains("WaveMatch"),
                "subgroup_ballot.slang must never use WaveMatch / OpGroupNonUniformPartitionNV");
        assertFalse(
                ballotSrc.contains("while (") || ballotSrc.contains("while("),
                "subgroup_ballot.slang must never use unbounded while loops");

        String setupCommon =
                Files.readString(
                        SHADERS_ROOT.resolve("common/quad_setup_common.slang"),
                        StandardCharsets.UTF_8);
        String tileScatter =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/tile_scatter.slang"), StandardCharsets.UTF_8);
        assertTrue(
                setupCommon.contains("import common.subgroup_ballot;")
                        && setupCommon.contains("wavePeelAddTileCountsAndFlags("),
                "quad_setup_common.slang must use wavePeelAddTileCountsAndFlags for non-uniform single-tile waves");
        assertTrue(
                tileScatter.contains("import common.subgroup_ballot;")
                        && tileScatter.contains("wavePeelScatterSingleTile("),
                "tile_scatter.slang must use wavePeelScatterSingleTile for non-uniform single-tile waves");
    }

    @Test
    void tileWorkItemPacksTileCoordsInFlagsAndEliminatesDivModInRasterizers() throws IOException {
        String v2Types =
                Files.readString(
                        SHADERS_ROOT.resolve("common/v2_types.slang"), StandardCharsets.UTF_8);
        String prefixSum =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        String larrabee =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        String translucent =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);

        assertTrue(
                v2Types.contains("packTileWorkItemFlags(")
                        && v2Types.contains("unpackTileWorkItemTx(")
                        && v2Types.contains("unpackTileWorkItemTy("),
                "v2_types.slang must expose packTileWorkItemFlags/unpackTileWorkItemTx/unpackTileWorkItemTy");
        assertTrue(
                prefixSum.contains("packTileWorkItemFlags("),
                "tile_prefix_sum.slang must pack (tx, ty) into TileWorkItem.flags[31:4]");

        assertTrue(
                larrabee.contains("unpackTileWorkItemTx(work)")
                        && larrabee.contains("unpackTileWorkItemTy(work)"),
                "raster_larrabee.slang must decode tileOriginX/Y from TileWorkItem.flags[31:4]");
        assertFalse(
                larrabee.contains("tileId % numTilesX") || larrabee.contains("tileId / numTilesX"),
                "raster_larrabee.slang must not compute tileId % numTilesX or tileId / numTilesX");

        assertTrue(
                translucent.contains("unpackTileWorkItemTx(work)")
                        && translucent.contains("unpackTileWorkItemTy(work)"),
                "raster_translucent.slang must decode tileOriginX/Y from TileWorkItem.flags[31:4]");
        assertFalse(
                translucent.contains("tileId % numTilesX")
                        || translucent.contains("tileId / numTilesX"),
                "raster_translucent.slang must not compute tileId % numTilesX or tileId / numTilesX");
    }

    @ParameterizedTest
    @CsvSource({
        "passes/quad_setup, quadSetupMain",
        "passes/quad_setup_general, quadSetupGeneralMain",
        "passes/quad_setup_dynamic, quadSetupDynamicMain",
        "passes/tile_scatter, tileScatterMain",
        "passes/tile_prefix_sum, tilePrefixSumMain",
        "passes/raster_larrabee, rasterLarrabeeMain",
        "passes/raster_larrabee, rasterLarrabeeCutoutMain",
        "passes/raster_translucent, rasterTranslucentMain"
    })
    void compiledSpirvEmitsZeroGroupNonUniformPartitionNvAcrossProfiles(
            String moduleName, String entryPoint) {
        for (BackendProfile profile :
                new BackendProfile[] {
                    BackendProfile.IMR_SSBO_MINMAX, BackendProfile.BASELINE_SSBO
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
            byte[] spirv = compiled.bytecode();
            SpirvTestAssertions.assertValidSpirv(spirv);
            SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
            assertEquals(
                    0,
                    SpirvTestAssertions.countOpcode(
                            spirv, SpirvTestAssertions.OP_GROUP_NON_UNIFORM_PARTITION_NV),
                    moduleName
                            + ":"
                            + entryPoint
                            + " ("
                            + profile
                            + ") must emit 0 OpGroupNonUniformPartitionNV instructions");
            Set<Integer> caps = SpirvTestAssertions.extractCapabilities(spirv);
            assertFalse(
                    caps.contains(SpirvTestAssertions.CAPABILITY_GROUP_NON_UNIFORM_PARTITIONED_NV),
                    moduleName
                            + ":"
                            + entryPoint
                            + " ("
                            + profile
                            + ") must not require GroupNonUniformPartitionedNV capability");
        }
    }
}
