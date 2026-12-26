package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.GpuOccupancyModel;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilationException;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Offline static shader metrics report for all VoxelC compute passes.
 *
 * <p>Compiles every {@link ComputePassId} to SPIR-V 1.5 to collect static instruction, SSA bound,
 * control-flow, texture, atomic, barrier, and Workgroup shared-memory counts, then attempts {@code
 * ShaderTarget.PTX} compilation and invokes local {@code ptxas -v} (when present on {@code PATH})
 * to extract NVIDIA register, spill, and shared-memory statistics.
 *
 * <p>Run on demand with:
 *
 * <pre>
 * ./gradlew :voxelc-core:test --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --info
 * </pre>
 */
@Tag("contract")
final class ShaderStaticMetricsReportTest {

    private static final Pattern REGS_PATTERN = Pattern.compile("Used\\s+(\\d+)\\s+registers");
    private static final Pattern SPILL_STORE_PATTERN =
            Pattern.compile("(\\d+)\\s+bytes\\s+spill\\s+stores");
    private static final Pattern SPILL_LOAD_PATTERN =
            Pattern.compile("(\\d+)\\s+bytes\\s+spill\\s+loads");
    private static final Pattern SMEM_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+smem");
    private static final Pattern SM_NUMBER_PATTERN = Pattern.compile("sm_(\\d+)");
    private static final Pattern PTX_TARGET_PATTERN =
            Pattern.compile("^\\s*\\.target\\s+(sm_\\d+)", Pattern.MULTILINE);
    private static final Pattern WAVE_READ_LANE_XOR_PATTERN =
            Pattern.compile("WaveReadLaneAt\\s*\\([^;)]*\\^\\s*(\\d+)u?");
    private static final Pattern WAVE_LANE_COUNT_GE_PATTERN =
            Pattern.compile("WaveGetLaneCount\\s*\\(\\s*\\)\\s*>=\\s*(\\d+)u?");
    private static final Pattern POSITIVE_WAVE32_GUARD_PATTERN =
            Pattern.compile(
                    "(?<!\\!)\\b(?:ActiveSubgroupMath\\s*\\.\\s*)?(?:isWave32\\s*\\(\\s*\\)|isWave32|kIsWave32Guaranteed)\\b");

    // Selected SPIR-V opcodes and capability IDs for static complexity and cross-vendor subgroup
    // lint.
    private static final int OP_BRANCH_CONDITIONAL = 250;
    private static final int OP_SWITCH = 251;
    private static final int OP_CONTROL_BARRIER = 224;
    private static final int OP_IMAGE_SAMPLE_IMPLICIT_LOD = 87;
    private static final int OP_IMAGE_SAMPLE_EXPLICIT_LOD = 88;
    private static final int OP_IMAGE_FETCH = 95;
    private static final int OP_IMAGE_READ = 98;
    private static final int OP_IMAGE_WRITE = 99;
    private static final int OP_ATOMIC_FIRST = 227;
    private static final int OP_ATOMIC_OR = 241;
    private static final int OP_ATOMIC_LAST = 244;
    private static final int OP_GROUP_NON_UNIFORM_SHUFFLE = 345;
    private static final int OP_GROUP_NON_UNIFORM_SHUFFLE_XOR = 346;

    private static final int CAPABILITY_FLOAT16 = 9;
    private static final int CAPABILITY_INT16 = 22;
    private static final int CAPABILITY_STORAGE_BUFFER_16BIT_ACCESS = 4433;
    private static final int CAPABILITY_STORAGE_UNIFORM_16 = 4434;
    private static final int CAPABILITY_STORAGE_PUSH_CONSTANT_16 = 4435;
    private static final int CAPABILITY_STORAGE_INPUT_OUTPUT_16 = 4436;

    private static final Set<ComputePassId> WAVE32_BALLOT_FALLBACK_PASSES =
            Set.of(
                    ComputePassId.RASTER_LARRABEE,
                    ComputePassId.RASTER_LARRABEE_CUTOUT,
                    ComputePassId.RASTER_TRANSLUCENT);
    private static final Path SHADERS_ROOT = Path.of("src/main/resources/assets/voxelc/shaders");

    private static final Set<String> COLD_DEBUG_PASSES = Set.of("DEBUG_BLIT");

    /**
     * Hot passes warn above 1.0x SPIR-V instruction/branch budget and hard-fail only on runaway
     * inlining (>1.20x).
     */
    private static final double HOT_SPIRV_RUNAWAY_FACTOR = 1.20;

    private static final Map<String, PassBudget> STRICT_BUDGETS =
            Map.ofEntries(
                    Map.entry("CLEAR", new PassBudget(360, 18, 32)),
                    Map.entry("QUAD_SETUP", new PassBudget(3000, 200, 76)),
                    Map.entry("QUAD_SETUP_GENERAL", new PassBudget(7000, 500, 72)),
                    Map.entry("RASTER_MICRO_CUTOUT", new PassBudget(5000, 320, 92)),
                    Map.entry("QUAD_SETUP_DYNAMIC", new PassBudget(3000, 200, 104)),
                    Map.entry("TILE_PREFIX_SUM", new PassBudget(1300, 95, 76)),
                    Map.entry("TILE_SCATTER", new PassBudget(700, 48, 64)),
                    Map.entry("RASTER_LARRABEE", new PassBudget(1500, 80, 76)),
                    Map.entry("RASTER_LARRABEE_CUTOUT", new PassBudget(3220, 180, 96)),
                    Map.entry("HIZ_BUILD_PASS_A", new PassBudget(1600, 90, 60)),
                    Map.entry("HIZ_BUILD_PASS_B", new PassBudget(1400, 80, 64)),
                    Map.entry("SEED_VANILLA_SOLID", new PassBudget(300, 15, 32)),
                    Map.entry("TILE_CLASSIFY", new PassBudget(650, 45, 64)),
                    Map.entry("BLIT_VOXEL", new PassBudget(3500, 162, 76)),
                    Map.entry("ENV_SKY_CLOUDS", new PassBudget(2200, 120, 64)),
                    Map.entry("BLIT_GENERAL", new PassBudget(4200, 240, 64)),
                    Map.entry("DEBUG_BLIT", new PassBudget(6000, 260, 96)),
                    Map.entry("RASTER_TRANSLUCENT", new PassBudget(6200, 355, 94)));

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
    void generateSpirvAndPtxStaticMetricsReport() throws IOException {
        BackendProfile profile =
                BackendProfile.valueOf(
                        System.getProperty(
                                "voxelc.metrics.profile", BackendProfile.IMR_SSBO_MINMAX.name()));
        String ptxArch = System.getProperty("voxelc.ptxas.arch", "sm_61");
        String rgaAsic = System.getProperty("voxelc.rga.asic", "gfx1100");
        boolean enforceBudgets =
                Boolean.parseBoolean(System.getProperty("voxelc.metrics.enforce", "true"));
        VirtualShaderOverlay overlay = BackendConfigGenerator.generateOverlay(profile);
        String ptxasVersion = probeToolVersion("ptxas", "--version");
        String rgaVersion = probeToolVersion("rga", "--version");
        boolean ptxasAvailable = ptxasVersion != null;
        boolean rgaAvailable = rgaVersion != null;
        Path isaCacheDir =
                SharedTestShaderCompiler.isCacheEnabled()
                        ? SharedTestShaderCompiler.cacheRoot().resolve("offline-isa")
                        : null;
        if (isaCacheDir != null) {
            Files.createDirectories(isaCacheDir);
        }

        record CompiledPassInputs(
                ComputePassId pass,
                SpirvStats spirvStats,
                byte[] spirvBytes,
                String ptxText,
                PtxStats precompiledPtxError) {}

        ComputePassId[] allPasses = ComputePassId.values();
        List<CompiledPassInputs> compiledInputs = new ArrayList<>(allPasses.length);
        for (ComputePassId pass : allPasses) {
            String moduleName = stripSlangSuffix(pass.shaderPath());
            CompiledArtifact spirv =
                    compiler.compile(
                            CompileRequest.classpath(
                                    moduleName,
                                    pass.entryPoint(),
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(pass.compileMacros(), overlay)));

            SpirvStats spirvStats = analyzeSpirv(spirv.bytecode());
            String ptxText = null;
            PtxStats ptxError = null;
            try {
                CompiledArtifact ptx =
                        compiler.compile(
                                CompileRequest.classpath(
                                        moduleName,
                                        pass.entryPoint(),
                                        ShaderStage.COMPUTE,
                                        ShaderCompileOptions.ptx(pass.compileMacros(), overlay)));
                ptxText = ptx.asUtf8Text();
                if (!ptxasAvailable) {
                    ptxError = PtxStats.ptxOnly(ptxText.length());
                }
            } catch (ShaderCompilationException ex) {
                ptxError =
                        PtxStats.unsupported(
                                firstMeaningfulLine(ex.diagnostics(), ex.getMessage()));
            } catch (Exception ex) {
                ptxError = PtxStats.unsupported(firstMeaningfulLine("", ex.getMessage()));
            }
            compiledInputs.add(
                    new CompiledPassInputs(pass, spirvStats, spirv.bytecode(), ptxText, ptxError));
        }

        int workers = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        List<PassMetrics> rows = new ArrayList<>(compiledInputs.size());
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            List<CompletableFuture<PassMetrics>> futures =
                    compiledInputs.stream()
                            .map(item ->
                                    CompletableFuture.supplyAsync(
                                            () -> {
                                                PtxStats ptxStats =
                                                        item.precompiledPtxError() != null
                                                                ? item.precompiledPtxError()
                                                                : analyzePtxCached(
                                                                        item.pass().name(),
                                                                        item.ptxText(),
                                                                        ptxArch,
                                                                        ptxasVersion,
                                                                        isaCacheDir);
                                                RgaStats rgaStats =
                                                        analyzeWithRgaCached(
                                                                item.pass().name(),
                                                                item.spirvBytes(),
                                                                rgaAvailable,
                                                                rgaAsic,
                                                                rgaVersion,
                                                                isaCacheDir);
                                                return new PassMetrics(
                                                        item.pass(),
                                                        item.spirvStats(),
                                                        ptxStats,
                                                        rgaStats);
                                            },
                                            pool))
                            .toList();
            for (CompletableFuture<PassMetrics> future : futures) {
                rows.add(future.join());
            }
        }

        assertEquals(ComputePassId.values().length, rows.size());

        String report =
                formatMarkdownReport(profile, ptxArch, ptxasAvailable, rgaAsic, rgaAvailable, rows);
        Path reportPath = Path.of("build/reports/shader-static-metrics.md");
        Files.createDirectories(reportPath.getParent());
        Files.writeString(reportPath, report, StandardCharsets.UTF_8);
        System.out.println(report);

        assertBaselineMetrics(rows, ptxasAvailable, rgaAvailable, rgaAsic);
        if (enforceBudgets) {
            assertStrictBudgets(rows, profile, ptxasAvailable);
        }
    }

    @Test
    void parsesRgaCsvAndCountsSpirvSfuOps() {
        String sampleCsv =
                """
                DEVICE,SOURCE_FILE,STAGE,USED_VGPRs,USED_SGPRs,SCRATCH_REGS,LDS_SIZE_USED
                gfx1100,clear.spv,CS,18,34,0,0
                """;
        RgaStats parsed = parseRgaCsv(sampleCsv);
        assertEquals("OK", parsed.status());
        assertEquals(18, parsed.vgprs());
        assertEquals(34, parsed.sgprs());
        assertEquals(0, parsed.scratchBytes());
        assertEquals(0, parsed.ldsBytes());

        CompiledArtifact sky =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/sky_and_clouds",
                                "skyAndCloudsMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvStats stats = analyzeSpirv(sky.bytecode());
        assertTrue(stats.sfuOps() > 0, "Expected transcendental SFU ops in sky_and_clouds SPIR-V");

        CompiledArtifact blitVoxel =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvStats blitVoxelStats = analyzeSpirv(blitVoxel.bytecode());
        assertTrue(
                blitVoxelStats.sfuOps() > 0,
                "Expected non-zero SFU ops in blit_voxel SPIR-V (OpFDiv / GLSL Length/Distance/Normalize/Pow)");
    }

    @Test
    void compilesAllPassesAcrossAllBackendProfilesAndSubgroupModesWithoutHazards()
            throws IOException {
        BackendProfile[] profiles = BackendProfile.values();
        ComputePassId[] passes = ComputePassId.values();
        assertEquals(3, profiles.length, "Expected 3 BackendProfile entries");
        assertEquals(18, passes.length, "Expected 18 ComputePassId compute passes");

        List<String> violations = new ArrayList<>();
        int compiledVariants = 0;
        for (BackendProfile profile : profiles) {
            boolean[] subgroupModes = {true, false};
            for (boolean supportsWave32 : subgroupModes) {
                boolean effectiveWave32 = profile.usesWave32FastPath() && supportsWave32;
                VirtualShaderOverlay overlay =
                        BackendConfigGenerator.generateOverlay(profile, supportsWave32, false);
                String modeTag =
                        "reqW32="
                                + supportsWave32
                                + "->"
                                + (effectiveWave32 ? "Wave32" : "SubgroupGeneric");
                for (ComputePassId pass : passes) {
                    String moduleName = stripSlangSuffix(pass.shaderPath());
                    String label = pass.name() + "[" + profile.name() + "/" + modeTag + "]";
                    CompiledArtifact artifact =
                            compiler.compile(
                                    CompileRequest.classpath(
                                            moduleName,
                                            pass.entryPoint(),
                                            ShaderStage.COMPUTE,
                                            ShaderCompileOptions.spirv15(
                                                    pass.compileMacros(), overlay)));
                    byte[] spirv = artifact.bytecode();
                    SpirvTestAssertions.assertValidSpirv(spirv);
                    SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
                    assertFalse(
                            SpirvTestAssertions.extractEntryPointNames(spirv).isEmpty(),
                            "Missing SPIR-V OpEntryPoint for " + label);

                    ShaderReflection reflection = SpirvInspector.inspect(spirv);
                    assertFalse(
                            reflection.workgroupSize().isEmpty(), "Missing LocalSize for " + label);
                    assertFalse(
                            reflection.bindings().isEmpty(),
                            "Missing descriptor bindings for " + label);

                    Set<Integer> capabilities = SpirvTestAssertions.extractCapabilities(spirv);
                    violations.addAll(findCapabilityViolations(capabilities, profile, label));
                    if (SpirvTestAssertions.countOpcode(
                                    spirv, SpirvTestAssertions.OP_GROUP_NON_UNIFORM_PARTITION_NV)
                            > 0) {
                        violations.add(label + ": forbidden OpGroupNonUniformPartitionNV");
                    }
                    violations.addAll(
                            findSpirvSubgroupViolations(
                                    spirv, reflection, pass, effectiveWave32, label));
                    compiledVariants++;
                }
            }
        }
        assertEquals(passes.length * profiles.length * 2, compiledVariants);

        violations.addAll(lintShaderTreeForSubgroupHazards(SHADERS_ROOT));
        assertTrue(
                violations.isEmpty(),
                "Cross-vendor SPIR-V / subgroup static lint violations:\n - "
                        + String.join("\n - ", violations));
    }

    @Test
    void subgroupAndCapabilityLintRejectsPlantedHazards() {
        List<String> unguardedBallot =
                findSubgroupSourceHazards(
                        "planted_ballot.slang",
                        """
                        void main() {
                            let mask = WaveActiveBallot(covered).x & 0xFFu;
                        }
                        """);
        assertFalse(unguardedBallot.isEmpty(), "Must reject unguarded WaveActiveBallot");

        List<String> negatedBallot =
                findSubgroupSourceHazards(
                        "negated_ballot.slang",
                        """
                        void main() {
                            if (!isWave32) {
                                let mask = WaveActiveBallot(covered).x & 0xFFu;
                            }
                        }
                        """);
        assertFalse(
                negatedBallot.isEmpty(),
                "Must reject WaveActiveBallot inside negated !isWave32 branch");

        List<String> guardedBallot =
                findSubgroupSourceHazards(
                        "guarded_ballot.slang",
                        """
                        void main() {
                            if (isWave32) {
                                let mask = WaveActiveBallot(covered).x & 0xFFu;
                            }
                        }
                        """);
        assertTrue(
                guardedBallot.isEmpty(), "Guarded WaveActiveBallot should pass: " + guardedBallot);

        List<String> singleLineGuardedBallot =
                findSubgroupSourceHazards(
                        "single_line_ballot.slang",
                        "void main() { if (isWave32) { let m = WaveActiveBallot(covered).x; } }");
        assertTrue(
                singleLineGuardedBallot.isEmpty(),
                "Single-line guarded WaveActiveBallot should pass: " + singleLineGuardedBallot);

        List<String> unguardedXor8 =
                findSubgroupSourceHazards(
                        "planted_xor8.slang",
                        """
                        void main() {
                            d1 = min(d1, WaveReadLaneAt(d1, hwLane ^ 8u));
                        }
                        """);
        assertFalse(unguardedXor8.isEmpty(), "Must reject unguarded WaveReadLaneAt(..., ^ 8u)");

        List<String> weakGuardXor8 =
                findSubgroupSourceHazards(
                        "weak_guard_xor8.slang",
                        """
                        void main() {
                            if (WaveGetLaneCount() >= 8u) {
                                d1 = min(d1, WaveReadLaneAt(d1, hwLane ^ 8u));
                            }
                        }
                        """);
        assertFalse(
                weakGuardXor8.isEmpty(),
                "Must reject ^ 8u under insufficient WaveGetLaneCount() >= 8u guard");

        List<String> guardedXor8 =
                findSubgroupSourceHazards(
                        "guarded_xor8.slang",
                        """
                        void main() {
                            if (ActiveSubgroupMath.kIsWave32Guaranteed || WaveGetLaneCount() >= 16u) {
                                d1 = min(d1, WaveReadLaneAt(d1, hwLane ^ 8u));
                            }
                        }
                        """);
        assertTrue(guardedXor8.isEmpty(), "Properly guarded ^ 8u should pass: " + guardedXor8);

        assertFalse(
                findCapabilityViolations(
                                Set.of(CAPABILITY_FLOAT16), BackendProfile.IMR_SSBO_MINMAX, "t")
                        .isEmpty());
        assertFalse(
                findCapabilityViolations(
                                Set.of(CAPABILITY_FLOAT16), BackendProfile.BASELINE_SSBO, "t")
                        .isEmpty());
        assertTrue(
                findCapabilityViolations(
                                Set.of(CAPABILITY_FLOAT16),
                                BackendProfile.IMR_SSBO_MODERN_FP16,
                                "t")
                        .isEmpty());
        assertFalse(
                findCapabilityViolations(
                                Set.of(CAPABILITY_INT16), BackendProfile.IMR_SSBO_MODERN_FP16, "t")
                        .isEmpty());
        assertFalse(
                findCapabilityViolations(
                                Set.of(CAPABILITY_STORAGE_BUFFER_16BIT_ACCESS),
                                BackendProfile.IMR_SSBO_MODERN_FP16,
                                "t")
                        .isEmpty());
    }

    @Test
    void emitsCiStaticOnlyBannerWhenOfflineIsaToolsAbsent() {
        List<PassMetrics> sampleRows =
                List.of(
                        new PassMetrics(
                                ComputePassId.CLEAR,
                                new SpirvStats(400, 100, 80, 4, 0, 0, 0, 0, 64, 0, 8, 0),
                                PtxStats.ptxOnly(512),
                                RgaStats.unavailable("no rga")));

        String ciReport =
                formatMarkdownReport(
                        BackendProfile.IMR_SSBO_MINMAX,
                        "sm_61",
                        false,
                        "gfx1100",
                        false,
                        sampleRows);
        assertTrue(
                ciReport.contains("[CI_STATIC_ONLY]"),
                "Report must emit explicit [CI_STATIC_ONLY] banner when both ptxas and rga are absent");

        String localPtxReport =
                formatMarkdownReport(
                        BackendProfile.IMR_SSBO_MINMAX,
                        "sm_61",
                        true,
                        "gfx1100",
                        false,
                        sampleRows);
        assertFalse(
                localPtxReport.contains("[CI_STATIC_ONLY]"),
                "Report must not emit [CI_STATIC_ONLY] banner when ptxas offline ISA verification is active");
    }

    @Test
    void hiZPassASimd8LdsFallbackMatchesExactMinAcrossAll256PixelImpulses() {
        // Exhaustively plant a single 0.0f minimum at every (px, py) in a 16x16 workgroup (all
        // others 1.0f)
        // and verify hiz_build_pass_a.slang's SIMD8/generic LDS index mapping routes it to the
        // exact mip 1..4 ancestor.
        float[] sWarpMin = new float[256];
        float[] d1 = new float[256];
        for (int py = 0; py < 16; py++) {
            for (int px = 0; px < 16; px++) {
                for (int gtid = 0; gtid < 256; gtid++) {
                    int warpId = gtid >>> 5;
                    int lane = gtid & 31;
                    int lx = ((warpId & 1) << 3) | (lane & 7);
                    int ly = ((warpId >>> 1) << 2) | (lane >>> 3);
                    sWarpMin[gtid] = (lx == px && ly == py) ? 0.0f : 1.0f;
                }
                for (int gtid = 0; gtid < 256; gtid++) {
                    if ((gtid & 9) == 0) {
                        d1[gtid] =
                                Math.min(
                                        Math.min(sWarpMin[gtid], sWarpMin[gtid ^ 1]),
                                        Math.min(sWarpMin[gtid ^ 8], sWarpMin[gtid ^ 9]));
                    }
                }
                for (int gtid = 0; gtid < 256; gtid++) {
                    if ((gtid & 9) == 0) {
                        int warpId = gtid >>> 5;
                        int lane = gtid & 31;
                        int mx1 = (((warpId & 1) << 3) | (lane & 7)) >>> 1;
                        int my1 = (((warpId >>> 1) << 2) | (lane >>> 3)) >>> 1;
                        float expectedMip1 = (mx1 == (px >>> 1) && my1 == (py >>> 1)) ? 0.0f : 1.0f;
                        assertEquals(
                                expectedMip1,
                                d1[gtid],
                                "Mip 1 mismatch for impulse (" + px + "," + py + ")");
                        sWarpMin[(my1 << 3) | mx1] = d1[gtid];
                    }
                }
                for (int gtid = 0; gtid < 16; gtid++) {
                    int mx2 = gtid & 3;
                    int my2 = gtid >>> 2;
                    int r0 = ((my2 << 1) << 3) + (mx2 << 1);
                    float d2 =
                            Math.min(
                                    Math.min(sWarpMin[r0], sWarpMin[r0 + 1]),
                                    Math.min(sWarpMin[r0 + 8], sWarpMin[r0 + 9]));
                    float expectedMip2 = (mx2 == (px >>> 2) && my2 == (py >>> 2)) ? 0.0f : 1.0f;
                    assertEquals(
                            expectedMip2, d2, "Mip 2 mismatch for impulse (" + px + "," + py + ")");
                    sWarpMin[64 + gtid] = d2;
                }
                for (int gtid = 0; gtid < 4; gtid++) {
                    int mx3 = gtid & 1;
                    int my3 = gtid >>> 1;
                    int r0 = 64 + ((my3 << 1) << 2) + (mx3 << 1);
                    float d3 =
                            Math.min(
                                    Math.min(sWarpMin[r0], sWarpMin[r0 + 1]),
                                    Math.min(sWarpMin[r0 + 4], sWarpMin[r0 + 5]));
                    float expectedMip3 = (mx3 == (px >>> 3) && my3 == (py >>> 3)) ? 0.0f : 1.0f;
                    assertEquals(
                            expectedMip3, d3, "Mip 3 mismatch for impulse (" + px + "," + py + ")");
                    sWarpMin[gtid] = d3;
                }
                float d4 =
                        Math.min(
                                Math.min(sWarpMin[0], sWarpMin[1]),
                                Math.min(sWarpMin[2], sWarpMin[3]));
                assertEquals(0.0f, d4, "Mip 4 mismatch for impulse (" + px + "," + py + ")");
            }
        }
    }

    private static List<String> findCapabilityViolations(
            Set<Integer> capabilities, BackendProfile profile, String label) {
        List<String> violations = new ArrayList<>();
        if (!profile.usesFastHalf() && capabilities.contains(CAPABILITY_FLOAT16)) {
            violations.add(label + ": unexpected OpCapability Float16 (9) on FP32 profile");
        }
        if (capabilities.contains(CAPABILITY_INT16)) {
            violations.add(label + ": unexpected OpCapability Int16 (22)");
        }
        if (capabilities.contains(CAPABILITY_STORAGE_BUFFER_16BIT_ACCESS)
                || capabilities.contains(CAPABILITY_STORAGE_UNIFORM_16)
                || capabilities.contains(CAPABILITY_STORAGE_PUSH_CONSTANT_16)
                || capabilities.contains(CAPABILITY_STORAGE_INPUT_OUTPUT_16)) {
            violations.add(label + ": unexpected 16-bit storage/IO SPIR-V capability");
        }
        if (capabilities.contains(
                SpirvTestAssertions.CAPABILITY_GROUP_NON_UNIFORM_PARTITIONED_NV)) {
            violations.add(
                    label + ": forbidden vendor OpCapability GroupNonUniformPartitionedNV (5297)");
        }
        return violations;
    }

    private static List<String> findSpirvSubgroupViolations(
            byte[] spirv,
            ShaderReflection reflection,
            ComputePassId pass,
            boolean effectiveWave32,
            String label) {
        List<String> violations = new ArrayList<>();
        boolean usesSubgroupSize =
                SpirvTestAssertions.hasBuiltInDecoration(
                        spirv, SpirvTestAssertions.BUILT_IN_SUBGROUP_SIZE);
        int shuffleOps =
                SpirvTestAssertions.countOpcode(spirv, OP_GROUP_NON_UNIFORM_SHUFFLE)
                        + SpirvTestAssertions.countOpcode(spirv, OP_GROUP_NON_UNIFORM_SHUFFLE_XOR);
        int atomicOrOps = SpirvTestAssertions.countOpcode(spirv, OP_ATOMIC_OR);

        if (!effectiveWave32) {
            if (shuffleOps > 0 && !usesSubgroupSize) {
                violations.add(
                        label
                                + ": SubgroupGeneric emits subgroup shuffle without BuiltIn SubgroupSize guard");
            }
            if (pass == ComputePassId.HIZ_BUILD_PASS_A && reflection.sharedMemoryBytes() < 512) {
                violations.add(
                        label
                                + ": HIZ_BUILD_PASS_A SubgroupGeneric LDS too small for SIMD8 fallback ("
                                + reflection.sharedMemoryBytes()
                                + " B)");
            }
            if (WAVE32_BALLOT_FALLBACK_PASSES.contains(pass)) {
                if (!usesSubgroupSize) {
                    violations.add(
                            label
                                    + ": SubgroupGeneric missing BuiltIn SubgroupSize guard for ballot fallback");
                }
                if (atomicOrOps == 0) {
                    violations.add(
                            label
                                    + ": SubgroupGeneric missing InterlockedOr (OpAtomicOr) mask fallback");
                }
            }
        } else {
            if (pass == ComputePassId.HIZ_BUILD_PASS_A) {
                if (reflection.sharedMemoryBytes() > 32) {
                    violations.add(
                            label
                                    + ": HIZ_BUILD_PASS_A Wave32 LDS regressed ("
                                    + reflection.sharedMemoryBytes()
                                    + " B > 32 B)");
                }
                if (usesSubgroupSize) {
                    violations.add(
                            label
                                    + ": HIZ_BUILD_PASS_A Wave32 failed to DCE SubgroupSize runtime check");
                }
            }
            if (pass == ComputePassId.RASTER_TRANSLUCENT && usesSubgroupSize) {
                violations.add(
                        label
                                + ": RASTER_TRANSLUCENT Wave32 failed to DCE SubgroupSize runtime check");
            }
        }
        return violations;
    }

    private static List<String> lintShaderTreeForSubgroupHazards(Path shadersRoot)
            throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(shadersRoot)) {
            List<Path> slangFiles =
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".slang"))
                            .sorted()
                            .toList();
            for (Path file : slangFiles) {
                String rel = shadersRoot.relativize(file).toString().replace('\\', '/');
                if ("common/backend_interfaces.slang".equals(rel)) {
                    continue;
                }
                String source = Files.readString(file, StandardCharsets.UTF_8);
                violations.addAll(findSubgroupSourceHazards(rel, source));
            }
        }
        return violations;
    }

    static List<String> findSubgroupSourceHazards(String fileLabel, String source) {
        String stripped = stripSlangComments(source);
        List<String> violations = new ArrayList<>();
        Deque<String> scopeGuards = new ArrayDeque<>();
        String pendingIfGuard = "";
        int len = stripped.length();
        int line = 1;
        int segmentStart = 0;

        for (int i = 0; i < len; i++) {
            char c = stripped.charAt(i);
            if (c == '\n') {
                checkSubgroupSegmentHazards(
                        fileLabel,
                        line,
                        stripped.substring(segmentStart, i),
                        scopeGuards,
                        pendingIfGuard,
                        violations);
                line++;
                segmentStart = i + 1;
                continue;
            }
            if (c == 'i'
                    && i + 1 < len
                    && stripped.charAt(i + 1) == 'f'
                    && isWordBoundaryBefore(stripped, i)
                    && isWordBoundaryAfter(stripped, i + 2)) {
                int openParen = skipWhitespace(stripped, i + 2);
                if (openParen < len && stripped.charAt(openParen) == '(') {
                    int closeParen = findMatchingParen(stripped, openParen);
                    if (closeParen > openParen) {
                        pendingIfGuard =
                                stripped.substring(openParen + 1, closeParen)
                                        .replaceAll("\\s+", " ")
                                        .trim();
                    }
                }
            } else if (c == '{') {
                checkSubgroupSegmentHazards(
                        fileLabel,
                        line,
                        stripped.substring(segmentStart, i),
                        scopeGuards,
                        "",
                        violations);
                scopeGuards.push(pendingIfGuard);
                pendingIfGuard = "";
                segmentStart = i + 1;
            } else if (c == '}') {
                checkSubgroupSegmentHazards(
                        fileLabel,
                        line,
                        stripped.substring(segmentStart, i),
                        scopeGuards,
                        pendingIfGuard,
                        violations);
                if (!scopeGuards.isEmpty()) {
                    scopeGuards.pop();
                }
                pendingIfGuard = "";
                segmentStart = i + 1;
            } else if (c == ';') {
                checkSubgroupSegmentHazards(
                        fileLabel,
                        line,
                        stripped.substring(segmentStart, i),
                        scopeGuards,
                        pendingIfGuard,
                        violations);
                pendingIfGuard = "";
                segmentStart = i + 1;
            }
        }
        if (segmentStart < len) {
            checkSubgroupSegmentHazards(
                    fileLabel,
                    line,
                    stripped.substring(segmentStart),
                    scopeGuards,
                    pendingIfGuard,
                    violations);
        }
        return violations;
    }

    private static void checkSubgroupSegmentHazards(
            String fileLabel,
            int lineNumber,
            String segmentText,
            Deque<String> scopeGuards,
            String pendingIfGuard,
            List<String> violations) {
        if (segmentText.contains("WaveActiveBallot(")
                && !hasWave32Guard(scopeGuards, pendingIfGuard)) {
            violations.add(
                    fileLabel
                            + ":"
                            + lineNumber
                            + ": unguarded WaveActiveBallot outside isWave32 / kIsWave32Guaranteed branch");
        }
        Matcher xorMatcher = WAVE_READ_LANE_XOR_PATTERN.matcher(segmentText);
        while (xorMatcher.find()) {
            int xorMask = Integer.parseInt(xorMatcher.group(1));
            if (xorMask >= 4 && !hasLaneWidthGuardForXor(scopeGuards, pendingIfGuard, xorMask)) {
                violations.add(
                        fileLabel
                                + ":"
                                + lineNumber
                                + ": unguarded WaveReadLaneAt(..., ^ "
                                + xorMask
                                + ") hazard for narrow subgroups");
            }
        }
    }

    private static boolean isPositiveWave32Guard(String guard) {
        if (guard == null || guard.isEmpty()) {
            return false;
        }
        String compact = guard.replaceAll("!\\s+", "!");
        return POSITIVE_WAVE32_GUARD_PATTERN.matcher(compact).find();
    }

    private static boolean hasWave32Guard(Deque<String> scopeGuards, String pendingIfGuard) {
        if (isPositiveWave32Guard(pendingIfGuard)) {
            return true;
        }
        for (String guard : scopeGuards) {
            if (isPositiveWave32Guard(guard)) {
                return true;
            }
        }
        return false;
    }

    private static boolean guardSatisfiesXor(String guard, int minRequiredLanes) {
        if (guard == null || guard.isEmpty()) {
            return false;
        }
        if (isPositiveWave32Guard(guard)) {
            if (!guard.contains("||")) {
                return true;
            }
            // For compound "kIsWave32Guaranteed || WaveGetLaneCount() >= N", also verify N >=
            // minRequiredLanes.
            Matcher m = WAVE_LANE_COUNT_GE_PATTERN.matcher(guard);
            return m.find() && Integer.parseInt(m.group(1)) >= minRequiredLanes;
        }
        Matcher m = WAVE_LANE_COUNT_GE_PATTERN.matcher(guard);
        return m.find() && Integer.parseInt(m.group(1)) >= minRequiredLanes;
    }

    private static boolean hasLaneWidthGuardForXor(
            Deque<String> scopeGuards, String pendingIfGuard, int xorMask) {
        int minRequiredLanes = Integer.highestOneBit(xorMask) << 1;
        if (guardSatisfiesXor(pendingIfGuard, minRequiredLanes)) {
            return true;
        }
        for (String guard : scopeGuards) {
            if (guardSatisfiesXor(guard, minRequiredLanes)) {
                return true;
            }
        }
        return false;
    }

    private static String stripSlangComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        for (int i = 0; i < len; i++) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len && source.charAt(i + 1) == '/') {
                i += 2;
                while (i < len && source.charAt(i) != '\n') {
                    i++;
                }
                if (i < len) {
                    out.append('\n');
                }
            } else if (c == '/' && i + 1 < len && source.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) {
                    if (source.charAt(i) == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isWordBoundaryBefore(String text, int index) {
        return index == 0 || !Character.isJavaIdentifierPart(text.charAt(index - 1));
    }

    private static boolean isWordBoundaryAfter(String text, int index) {
        return index >= text.length() || !Character.isJavaIdentifierPart(text.charAt(index));
    }

    private static int skipWhitespace(String text, int index) {
        int i = index;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int findMatchingParen(String text, int openIndex) {
        int depth = 0;
        for (int i = openIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static void assertBaselineMetrics(
            List<PassMetrics> rows, boolean ptxasAvailable, boolean rgaAvailable, String rgaAsic) {
        GpuOccupancyModel.ArchProfile rgaProfile = GpuOccupancyModel.fromId(rgaAsic);
        for (PassMetrics row : rows) {
            ComputePassId pass = row.pass();
            SpirvStats spirv = row.spirv();
            assertTrue(
                    spirv.byteSize() > 20 && spirv.byteSize() % Integer.BYTES == 0,
                    "Expected valid SPIR-V byte stream for " + pass);
            assertTrue(spirv.instructions() > 0, "Expected non-empty SPIR-V for " + pass);
            assertTrue(spirv.ssaBound() > 0, "Expected positive SSA bound for " + pass);
            assertTrue(
                    spirv.wgThreads() > 0, "Expected positive workgroup thread count for " + pass);
            assertTrue(spirv.bindings() > 0, "Expected reflected descriptor bindings for " + pass);
            assertTrue(spirv.branches() >= 0, "Expected non-negative branch count for " + pass);
            assertTrue(spirv.sfuOps() >= 0, "Expected non-negative SFU op count for " + pass);

            if (ptxasAvailable) {
                PtxStats ptx = row.ptx();
                assertEquals("OK", ptx.status(), "ptxas failed for " + pass + ": " + ptx.note());
                assertTrue(ptx.regs() > 0, "Expected positive register count for " + pass);
                assertEquals(0, ptx.spillStores(), "Non-zero spill stores for " + pass);
                assertEquals(0, ptx.spillLoads(), "Non-zero spill loads for " + pass);
            }
            if (rgaAvailable && "OK".equals(row.rga().status())) {
                RgaStats rga = row.rga();
                assertEquals(0, rga.scratchBytes(), "Non-zero AMD RGA scratch for " + pass);
                if (rgaProfile.sgprArchCap() > 0) {
                    assertTrue(
                            rga.sgprs() <= rgaProfile.sgprArchCap(),
                            "AMD RGA SGPRs="
                                    + rga.sgprs()
                                    + " > cap "
                                    + rgaProfile.sgprArchCap()
                                    + " for "
                                    + pass);
                }
            }
        }
    }

    private static void assertStrictBudgets(
            List<PassMetrics> rows, BackendProfile profile, boolean ptxasAvailable) {
        List<String> violations = new ArrayList<>();
        List<String> softWarnings = new ArrayList<>();
        boolean checkPtxRegs = ptxasAvailable && profile == BackendProfile.IMR_SSBO_MINMAX;

        for (PassMetrics row : rows) {
            String name = row.pass().name();
            PassBudget budget = STRICT_BUDGETS.get(name);
            if (budget == null) {
                violations.add(name + ": missing strict budget definition");
                continue;
            }
            boolean coldDebug = COLD_DEBUG_PASSES.contains(name);
            int instr = row.spirv().instructions();
            int branches = row.spirv().branches();
            if (coldDebug) {
                // Cold debug passes still enforce 0/0 spills and valid compilation in
                // assertBaselineMetrics;
                // SPIR-V size and register targets stay observational so debug overlays never
                // deadlock commits.
                if (instr > budget.maxInstructions()) {
                    softWarnings.add(
                            name
                                    + " (cold debug) SPIR-V instructions="
                                    + instr
                                    + " > ref "
                                    + budget.maxInstructions());
                }
                if (branches > budget.maxBranches()) {
                    softWarnings.add(
                            name
                                    + " (cold debug) SPIR-V branches="
                                    + branches
                                    + " > ref "
                                    + budget.maxBranches());
                }
                if (checkPtxRegs && row.ptx().regs() > budget.maxPtxRegs()) {
                    softWarnings.add(
                            name
                                    + " (cold debug) ptxas regs="
                                    + row.ptx().regs()
                                    + " > ref "
                                    + budget.maxPtxRegs());
                }
                continue;
            }
            long runawayInstr = Math.round(budget.maxInstructions() * HOT_SPIRV_RUNAWAY_FACTOR);
            long runawayBranches = Math.round(budget.maxBranches() * HOT_SPIRV_RUNAWAY_FACTOR);
            if (instr > runawayInstr) {
                violations.add(
                        name
                                + " SPIR-V instructions="
                                + instr
                                + " > runaway cap "
                                + runawayInstr
                                + " (ref "
                                + budget.maxInstructions()
                                + ")");
            } else if (instr > budget.maxInstructions()) {
                softWarnings.add(
                        name
                                + " SPIR-V instructions="
                                + instr
                                + " > soft ref "
                                + budget.maxInstructions());
            }
            if (branches > runawayBranches) {
                violations.add(
                        name
                                + " SPIR-V branches="
                                + branches
                                + " > runaway cap "
                                + runawayBranches
                                + " (ref "
                                + budget.maxBranches()
                                + ")");
            } else if (branches > budget.maxBranches()) {
                softWarnings.add(
                        name
                                + " SPIR-V branches="
                                + branches
                                + " > soft ref "
                                + budget.maxBranches());
            }
            if (checkPtxRegs && row.ptx().regs() > budget.maxPtxRegs()) {
                violations.add(
                        name
                                + " ptxas regs="
                                + row.ptx().regs()
                                + " > budget "
                                + budget.maxPtxRegs());
            }
        }
        if (!softWarnings.isEmpty()) {
            System.out.println(
                    "[SOFT_WARN] Shader static metrics advisory:\n - "
                            + String.join("\n - ", softWarnings));
        }
        assertTrue(
                violations.isEmpty(),
                "Strict shader static metrics budget violations:\n - "
                        + String.join("\n - ", violations));
    }

    private static PtxStats analyzePtxCached(
            String passName,
            String ptxText,
            String ptxArch,
            String ptxasVersion,
            Path isaCacheDir) {
        String effectiveArch = resolveEffectivePtxArch(ptxText, ptxArch);
        Path cacheFile = null;
        if (isaCacheDir != null) {
            String ptxHash = ShaderCacheKey.sha256Hex(ptxText);
            String key =
                    ShaderCacheKey.sha256Hex(
                            "ptxas|" + ptxasVersion + "|" + effectiveArch + "|" + ptxHash);
            cacheFile = isaCacheDir.resolve("ptxas-" + key + ".properties");
            PtxStats cached = loadCachedPtx(cacheFile, ptxText.length());
            if (cached != null) {
                return cached;
            }
        }
        PtxStats fresh = runPtxas(passName, ptxText, ptxArch);
        if (cacheFile != null) {
            storeCachedPtx(cacheFile, fresh);
        }
        return fresh;
    }

    private static PtxStats loadCachedPtx(Path cacheFile, int ptxBytes) {
        if (!Files.isRegularFile(cacheFile)) {
            return null;
        }
        try {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(cacheFile)) {
                props.load(in);
            }
            String status = props.getProperty("status");
            if (status == null) {
                return null;
            }
            return new PtxStats(
                    status,
                    Integer.parseInt(props.getProperty("regs", "-1")),
                    Integer.parseInt(props.getProperty("spillStores", "0")),
                    Integer.parseInt(props.getProperty("spillLoads", "0")),
                    Integer.parseInt(props.getProperty("smemBytes", "0")),
                    ptxBytes,
                    props.getProperty("note", ""));
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static void storeCachedPtx(Path cacheFile, PtxStats stats) {
        Properties props = new Properties();
        props.setProperty("status", stats.status());
        props.setProperty("regs", Integer.toString(stats.regs()));
        props.setProperty("spillStores", Integer.toString(stats.spillStores()));
        props.setProperty("spillLoads", Integer.toString(stats.spillLoads()));
        props.setProperty("smemBytes", Integer.toString(stats.smemBytes()));
        props.setProperty("note", stats.note());
        writePropertiesAtomically(cacheFile, props);
    }

    private static PtxStats runPtxas(String passName, String ptxText, String ptxArch) {
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("voxelc-ptxas-");
            Path ptxFile = tempDir.resolve(passName + ".ptx");
            Path cubinFile = tempDir.resolve(passName + ".cubin");
            Files.writeString(ptxFile, ptxText, StandardCharsets.UTF_8);

            String effectiveArch = resolveEffectivePtxArch(ptxText, ptxArch);
            Process process =
                    new ProcessBuilder(
                                    "ptxas",
                                    "-v",
                                    "-arch=" + effectiveArch,
                                    ptxFile.toAbsolutePath().toString(),
                                    "-o",
                                    cubinFile.toAbsolutePath().toString())
                            .redirectErrorStream(true)
                            .start();
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return PtxStats.unsupported("ptxas timeout");
            }
            if (process.exitValue() != 0) {
                return PtxStats.unsupported(
                        "ptxas err: " + firstMeaningfulLine(output, "exit=" + process.exitValue()));
            }
            int regs = matchInt(REGS_PATTERN, output, -1);
            int spillStores = matchInt(SPILL_STORE_PATTERN, output, 0);
            int spillLoads = matchInt(SPILL_LOAD_PATTERN, output, 0);
            int smem = matchInt(SMEM_PATTERN, output, 0);
            return new PtxStats("OK", regs, spillStores, spillLoads, smem, ptxText.length(), "");
        } catch (Exception ex) {
            return PtxStats.unsupported("ptxas io: " + ex.getMessage());
        } finally {
            if (tempDir != null) {
                try (var stream = Files.list(tempDir)) {
                    for (Path p : stream.toList()) {
                        Files.deleteIfExists(p);
                    }
                    Files.deleteIfExists(tempDir);
                } catch (IOException _) {
                    // Best-effort temp cleanup.
                }
            }
        }
    }

    private static String resolveEffectivePtxArch(String ptxText, String requestedArch) {
        Matcher targetMatcher = PTX_TARGET_PATTERN.matcher(ptxText);
        if (!targetMatcher.find()) {
            return requestedArch;
        }
        String emittedArch = targetMatcher.group(1);
        int requestedSm = matchInt(SM_NUMBER_PATTERN, requestedArch, -1);
        int emittedSm = matchInt(SM_NUMBER_PATTERN, emittedArch, -1);
        return (requestedSm > 0 && emittedSm > requestedSm) ? emittedArch : requestedArch;
    }

    private static RgaStats analyzeWithRgaCached(
            String passName,
            byte[] spirv,
            boolean rgaAvailable,
            String asic,
            String rgaVersion,
            Path isaCacheDir) {
        if (!rgaAvailable) {
            return RgaStats.unavailable("no rga");
        }
        Path cacheFile = null;
        if (isaCacheDir != null) {
            String spvHash =
                    ShaderCacheKey.sha256Hex(new String(spirv, StandardCharsets.ISO_8859_1));
            String key = ShaderCacheKey.sha256Hex("rga|" + rgaVersion + "|" + asic + "|" + spvHash);
            cacheFile = isaCacheDir.resolve("rga-" + key + ".properties");
            RgaStats cached = loadCachedRga(cacheFile);
            if (cached != null) {
                return cached;
            }
        }
        RgaStats fresh = analyzeWithRga(passName, spirv, true, asic);
        if (cacheFile != null) {
            storeCachedRga(cacheFile, fresh);
        }
        return fresh;
    }

    private static RgaStats loadCachedRga(Path cacheFile) {
        if (!Files.isRegularFile(cacheFile)) {
            return null;
        }
        try {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(cacheFile)) {
                props.load(in);
            }
            String status = props.getProperty("status");
            if (status == null) {
                return null;
            }
            return new RgaStats(
                    status,
                    Integer.parseInt(props.getProperty("vgprs", "-1")),
                    Integer.parseInt(props.getProperty("sgprs", "-1")),
                    Integer.parseInt(props.getProperty("scratchBytes", "0")),
                    Integer.parseInt(props.getProperty("ldsBytes", "0")),
                    props.getProperty("note", ""));
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static void storeCachedRga(Path cacheFile, RgaStats stats) {
        Properties props = new Properties();
        props.setProperty("status", stats.status());
        props.setProperty("vgprs", Integer.toString(stats.vgprs()));
        props.setProperty("sgprs", Integer.toString(stats.sgprs()));
        props.setProperty("scratchBytes", Integer.toString(stats.scratchBytes()));
        props.setProperty("ldsBytes", Integer.toString(stats.ldsBytes()));
        props.setProperty("note", stats.note());
        writePropertiesAtomically(cacheFile, props);
    }

    private static void writePropertiesAtomically(Path target, Properties props) {
        Path tmp = null;
        try {
            Files.createDirectories(target.getParent());
            tmp =
                    Files.createTempFile(
                            target.getParent(), target.getFileName().toString() + ".", ".tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                props.store(out, "VoxelC offline ISA cache");
            }
            try {
                Files.move(
                        tmp,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (FileSystemException ex) {
                if (!Files.isRegularFile(target)) {
                    throw ex;
                }
            }
        } catch (IOException _) {
            // Best-effort offline ISA cache write.
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException _) {
                    // Best-effort temp cleanup.
                }
            }
        }
    }

    private static RgaStats analyzeWithRga(
            String passName, byte[] spirv, boolean rgaAvailable, String asic) {
        if (!rgaAvailable) {
            return RgaStats.unavailable("no rga");
        }
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("voxelc-rga-");
            Path spvFile = tempDir.resolve(passName + ".spv");
            Path statsFile = tempDir.resolve(passName + "_stats.csv");
            Files.write(spvFile, spirv);
            Process process =
                    new ProcessBuilder(
                                    "rga",
                                    "-s",
                                    "vk-spv-offline",
                                    "-c",
                                    asic,
                                    "--comp",
                                    spvFile.toAbsolutePath().toString(),
                                    "-a",
                                    statsFile.toAbsolutePath().toString())
                            .redirectErrorStream(true)
                            .start();
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return RgaStats.unavailable("rga timeout");
            }
            if (process.exitValue() != 0) {
                return RgaStats.unavailable(
                        "rga err: " + firstMeaningfulLine(output, "exit=" + process.exitValue()));
            }
            Path csvPath = findFirstCsv(tempDir);
            if (csvPath == null) {
                return RgaStats.unavailable("no csv output");
            }
            return parseRgaCsv(Files.readString(csvPath, StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return RgaStats.unavailable("rga io: " + ex.getMessage());
        } finally {
            deleteTempDir(tempDir);
        }
    }

    private static Path findFirstCsv(Path dir) throws IOException {
        try (Stream<Path> walk = Files.list(dir)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p ->
                            p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                    .findFirst()
                    .orElse(null);
        }
    }

    static RgaStats parseRgaCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return RgaStats.unavailable("empty csv");
        }
        String[] lines = csv.split("\\R");
        int headerIdx = -1;
        String[] headers = null;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.isEmpty() && trimmed.toLowerCase(Locale.ROOT).contains("vgpr")) {
                headerIdx = i;
                headers = trimmed.split(",");
                break;
            }
        }
        if (headerIdx < 0 || headerIdx + 1 >= lines.length) {
            return RgaStats.unavailable("unrecognized csv");
        }
        for (int i = headerIdx + 1; i < lines.length; i++) {
            String rowLine = lines[i].trim();
            if (rowLine.isEmpty()) {
                continue;
            }
            String[] cols = rowLine.split(",");
            int vgpr = -1;
            int sgpr = -1;
            int scratch = 0;
            int lds = 0;
            for (int c = 0; c < Math.min(headers.length, cols.length); c++) {
                String h = headers[c].trim().toLowerCase(Locale.ROOT);
                int val = parseIntOrFallback(cols[c], -1);
                if (val < 0) {
                    continue;
                }
                if (h.contains("vgpr")) {
                    vgpr = val;
                } else if (h.contains("sgpr")) {
                    sgpr = val;
                } else if (h.contains("scratch") || h.contains("spill")) {
                    scratch = val;
                } else if (h.contains("lds") || h.contains("shared")) {
                    lds = val;
                }
            }
            if (vgpr >= 0 || sgpr >= 0) {
                return new RgaStats("OK", Math.max(0, vgpr), Math.max(0, sgpr), scratch, lds, "");
            }
        }
        return RgaStats.unavailable("no data row");
    }

    private static int parseIntOrFallback(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException _) {
            return fallback;
        }
    }

    private static void deleteTempDir(Path tempDir) {
        if (tempDir != null) {
            try (Stream<Path> stream = Files.list(tempDir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
                Files.deleteIfExists(tempDir);
            } catch (IOException _) {
                // Best-effort temp cleanup.
            }
        }
    }

    private static String probeToolVersion(String tool, String flag) {
        try {
            Process p = new ProcessBuilder(tool, flag).redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            if (p.exitValue() != 0) {
                return null;
            }
            return firstMeaningfulLine(output, tool);
        } catch (Exception _) {
            return null;
        }
    }

    private static SpirvStats analyzeSpirv(byte[] spirv) {
        ShaderReflection reflection = SpirvInspector.inspect(spirv);
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int wordCount = spirv.length / Integer.BYTES;
        int ssaBound = buf.getInt(3 * Integer.BYTES);

        int instructions = 0;
        int branches = 0;
        int texOps = 0;
        int atomics = 0;
        int barriers = 0;

        int idx = 5;
        while (idx < wordCount) {
            int word0 = buf.getInt(idx * Integer.BYTES);
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            instructions++;
            if (opcode == OP_BRANCH_CONDITIONAL || opcode == OP_SWITCH) {
                branches++;
            } else if (opcode == OP_CONTROL_BARRIER) {
                barriers++;
            } else if (opcode == OP_IMAGE_SAMPLE_IMPLICIT_LOD
                    || opcode == OP_IMAGE_SAMPLE_EXPLICIT_LOD
                    || opcode == OP_IMAGE_FETCH
                    || opcode == OP_IMAGE_READ
                    || opcode == OP_IMAGE_WRITE) {
                texOps++;
            } else if (opcode >= OP_ATOMIC_FIRST && opcode <= OP_ATOMIC_LAST) {
                atomics++;
            }
            idx += wc;
        }

        int sfuOps = SpirvInspector.countSfuOps(spirv);

        int wgThreads =
                reflection.workgroupSize().isEmpty()
                        ? 0
                        : reflection.workgroupSize().stream().reduce(1, (a, b) -> a * b);
        return new SpirvStats(
                spirv.length,
                instructions,
                ssaBound,
                branches,
                texOps,
                atomics,
                barriers,
                sfuOps,
                wgThreads,
                reflection.sharedMemoryBytes(),
                reflection.bindings().size(),
                reflection.specConstants().size());
    }

    private static String formatMarkdownReport(
            BackendProfile profile,
            String ptxArch,
            boolean ptxasAvailable,
            String rgaAsic,
            boolean rgaAvailable,
            List<PassMetrics> rows) {
        GpuOccupancyModel.ArchProfile primaryNv = GpuOccupancyModel.fromId(ptxArch);
        GpuOccupancyModel.ArchProfile ampere = GpuOccupancyModel.ArchProfile.AMPERE_SM86;
        GpuOccupancyModel.ArchProfile amdProfile = GpuOccupancyModel.fromId(rgaAsic);

        StringBuilder sb = new StringBuilder(4096);
        sb.append("\n# VoxelC Compute Shader Static Metrics Report\n\n");
        if (!ptxasAvailable && !rgaAvailable) {
            sb.append(
                            "> **[CI_STATIC_ONLY]** Offline ISA compilers (`ptxas` and `rga`) are absent on `PATH`. ")
                    .append(
                            "This report verifies SPIR-V static compilation, capabilities, and subgroup guards only ")
                    .append(
                            "and MUST NOT be treated as live GPU ISA / VGPR / spill verification.\n\n");
        }
        sb.append("- Profile: `").append(profile.name()).append("`\n");
        sb.append("- `ptxas`: ")
                .append(ptxasAvailable ? ("available (`" + ptxArch + "`)") : "not found on PATH")
                .append('\n');
        sb.append("- `rga` (AMD Radeon GPU Analyzer): ")
                .append(
                        rgaAvailable
                                ? ("available (`" + rgaAsic + "`)")
                                : "not found on PATH (columns show `-`)")
                .append('\n');
        sb.append("\n## SPIR-V & Offline Compiler Static Metrics\n\n");
        sb.append(
                "| Pass | WG | Bind | SpecC | Inst | SSA | Branch | Tex | Atom | Bar | SFU | LDS (B) | ptxas Regs | Spill (S/L) | RGA V/S/Scr | Status |\n");
        sb.append(
                "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |\n");
        for (PassMetrics row : rows) {
            SpirvStats s = row.spirv();
            PtxStats p = row.ptx();
            RgaStats r = row.rga();
            String regsCol = p.regs() >= 0 ? Integer.toString(p.regs()) : "-";
            String spillCol = p.regs() >= 0 ? (p.spillStores() + "/" + p.spillLoads()) : "-";
            String rgaCol =
                    "OK".equals(r.status())
                            ? (r.vgprs() + "/" + r.sgprs() + "/" + r.scratchBytes())
                            : "-";
            String statusCol = p.note().isEmpty() ? p.status() : (p.status() + ": " + p.note());
            sb.append("| ")
                    .append(row.pass().name())
                    .append(" | ")
                    .append(s.wgThreads())
                    .append(" | ")
                    .append(s.bindings())
                    .append(" | ")
                    .append(s.specConstants())
                    .append(" | ")
                    .append(s.instructions())
                    .append(" | ")
                    .append(s.ssaBound())
                    .append(" | ")
                    .append(s.branches())
                    .append(" | ")
                    .append(s.texOps())
                    .append(" | ")
                    .append(s.atomics())
                    .append(" | ")
                    .append(s.barriers())
                    .append(" | ")
                    .append(s.sfuOps())
                    .append(" | ")
                    .append(s.sharedMemBytes())
                    .append(" | ")
                    .append(regsCol)
                    .append(" | ")
                    .append(spillCol)
                    .append(" | ")
                    .append(rgaCol)
                    .append(" | ")
                    .append(statusCol.replace("|", "/"))
                    .append(" |\n");
        }

        sb.append(
                "\n## Theoretical Occupancy Proxy (CUDA PTX / Offline RGA — Trend Reference Only)\n\n");
        sb.append("| Pass | WG | Regs | LDS (B) | ")
                .append(primaryNv.id())
                .append(" Occ (Blk/SM, Limiter) | sm_86 Occ (Blk/SM, Limiter) | ")
                .append(rgaAsic)
                .append(" Occ (Blk/SM, Limiter) |\n");
        sb.append("| --- | ---: | ---: | ---: | --- | --- | --- |\n");
        for (PassMetrics row : rows) {
            SpirvStats s = row.spirv();
            PtxStats p = row.ptx();
            RgaStats r = row.rga();
            long effectiveLds = Math.max(s.sharedMemBytes(), Math.max(0, p.smemBytes()));
            String nvOcc1 =
                    p.regs() >= 0
                            ? GpuOccupancyModel.calculate(
                                            primaryNv, s.wgThreads(), p.regs(), 0, effectiveLds)
                                    .formatCompact()
                            : "-";
            String nvOcc2 =
                    p.regs() >= 0
                            ? GpuOccupancyModel.calculate(
                                            ampere, s.wgThreads(), p.regs(), 0, effectiveLds)
                                    .formatCompact()
                            : "-";
            String amdOcc =
                    "OK".equals(r.status())
                            ? GpuOccupancyModel.calculate(
                                            amdProfile,
                                            s.wgThreads(),
                                            r.vgprs(),
                                            r.sgprs(),
                                            Math.max(s.sharedMemBytes(), r.ldsBytes()))
                                    .formatCompact()
                            : "-";
            sb.append("| ")
                    .append(row.pass().name())
                    .append(" | ")
                    .append(s.wgThreads())
                    .append(" | ")
                    .append(p.regs() >= 0 ? p.regs() : "-")
                    .append(" | ")
                    .append(effectiveLds)
                    .append(" | ")
                    .append(nvOcc1)
                    .append(" | ")
                    .append(nvOcc2)
                    .append(" | ")
                    .append(amdOcc)
                    .append(" |\n");
        }

        sb.append("\n### Notes & PMU Triage Reference\n\n");
        sb.append(
                "- **Proxy Caveat**: Offline `ptxas` compiles Slang's CUDA PTX target (not Vulkan SPIR-V) and SPIR-V reflection omits driver-internal shared memory; always use live Vulkan driver ISA (`gpu-smoke-report.md` / `/api/shader-isa`) and real-GPU pass timings for optimization decisions.\n");
        sb.append(
                "- **SFU Ops**: Static count of SPIR-V `OpFDiv` (`136`, `MUFU.RCP`) plus `GLSL.std.450` opcodes `13..32` (`Sin..InverseSqrt`, incl. `Pow`) and `66` (`Length`), `67` (`Distance`), `69` (`Normalize`).\n");
        sb.append(
                "- **SGPR Policy**: Enforce `0` explicit spill/scratch across all targets; AMD RDNA target `SGPR <= 96` (hard cap `106`), GCN reference `<= 80`.\n");
        sb.append(
                "- **Dynamic PMU Metrics**: Branch Divergence, Barrier Stall, Memory Coalescing, LDS Bank Conflicts, and L1/L2 Hit Rate are diagnosed at runtime via Web Inspector `/api/gpu-profile` + Nsight Graphics / AMD RGP.\n\n");
        return sb.toString();
    }

    private static String stripSlangSuffix(String path) {
        return path.endsWith(".slang")
                ? path.substring(0, path.length() - ".slang".length())
                : path;
    }

    private static int matchInt(Pattern pattern, String text, int fallback) {
        Matcher m = pattern.matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : fallback;
    }

    private static String firstMeaningfulLine(String diagnostics, String fallback) {
        String source =
                (diagnostics != null && !diagnostics.isBlank())
                        ? diagnostics
                        : (fallback == null ? "" : fallback);
        for (String line : source.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return trimmed.length() > 90 ? trimmed.substring(0, 90) + "..." : trimmed;
            }
        }
        return "unknown";
    }

    private record SpirvStats(
            int byteSize,
            int instructions,
            int ssaBound,
            int branches,
            int texOps,
            int atomics,
            int barriers,
            int sfuOps,
            int wgThreads,
            int sharedMemBytes,
            int bindings,
            int specConstants) {}

    private record PtxStats(
            String status,
            int regs,
            int spillStores,
            int spillLoads,
            int smemBytes,
            int ptxBytes,
            String note) {

        static PtxStats ptxOnly(int ptxBytes) {
            return new PtxStats("PTX_OK", -1, 0, 0, 0, ptxBytes, "no ptxas");
        }

        static PtxStats unsupported(String reason) {
            return new PtxStats("N/A", -1, 0, 0, 0, 0, reason);
        }
    }

    private record RgaStats(
            String status, int vgprs, int sgprs, int scratchBytes, int ldsBytes, String note) {

        static RgaStats unavailable(String reason) {
            return new RgaStats("N/A", -1, -1, 0, 0, reason);
        }
    }

    private record PassMetrics(ComputePassId pass, SpirvStats spirv, PtxStats ptx, RgaStats rga) {}

    private record PassBudget(int maxInstructions, int maxBranches, int maxPtxRegs) {}
}
