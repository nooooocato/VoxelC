package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilationException;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Offline static shader metrics report for all VoxelC compute passes.
 *
 * <p>Compiles every {@link ComputePassId} to SPIR-V 1.5 to collect static instruction, SSA bound,
 * control-flow, texture, atomic, barrier, and Workgroup shared-memory counts, then attempts
 * {@code ShaderTarget.PTX} compilation and invokes local {@code ptxas -v} (when present on
 * {@code PATH}) to extract NVIDIA register, spill, and shared-memory statistics.
 *
 * <p>Run on demand with:
 * <pre>
 * ./gradlew :voxelc-core:test --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --info
 * </pre>
 */
@Tag("contract")
final class ShaderStaticMetricsReportTest {

    private static final Pattern REGS_PATTERN = Pattern.compile("Used\\s+(\\d+)\\s+registers");
    private static final Pattern SPILL_STORE_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+spill\\s+stores");
    private static final Pattern SPILL_LOAD_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+spill\\s+loads");
    private static final Pattern SMEM_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+smem");
    private static final Pattern SM_NUMBER_PATTERN = Pattern.compile("sm_(\\d+)");
    private static final Pattern PTX_TARGET_PATTERN = Pattern.compile("^\\s*\\.target\\s+(sm_\\d+)", Pattern.MULTILINE);

    // Selected SPIR-V opcodes for static complexity profiling.
    private static final int OP_BRANCH_CONDITIONAL = 250;
    private static final int OP_SWITCH = 251;
    private static final int OP_CONTROL_BARRIER = 224;
    private static final int OP_IMAGE_SAMPLE_IMPLICIT_LOD = 87;
    private static final int OP_IMAGE_SAMPLE_EXPLICIT_LOD = 88;
    private static final int OP_IMAGE_FETCH = 95;
    private static final int OP_IMAGE_READ = 98;
    private static final int OP_IMAGE_WRITE = 99;
    private static final int OP_ATOMIC_FIRST = 227;
    private static final int OP_ATOMIC_LAST = 244;

    private static final Map<String, PassBudget> STRICT_BUDGETS = Map.ofEntries(
            Map.entry("CLEAR", new PassBudget(300, 15, 76)),
            Map.entry("QUAD_SETUP", new PassBudget(3000, 200, 76)),
            Map.entry("QUAD_SETUP_GENERAL", new PassBudget(7000, 500, 96)),
            Map.entry("QUAD_SETUP_DYNAMIC", new PassBudget(3000, 200, 104)),
            Map.entry("TILE_PREFIX_SUM", new PassBudget(1300, 95, 76)),
            Map.entry("TILE_SCATTER", new PassBudget(350, 20, 76)),
            Map.entry("RASTER_LARRABEE", new PassBudget(1500, 80, 76)),
            Map.entry("RASTER_LARRABEE_CUTOUT", new PassBudget(2750, 160, 96)),
            Map.entry("HIZ_BUILD", new PassBudget(1900, 100, 76)),
            Map.entry("BLIT_VOXEL", new PassBudget(3500, 150, 76)),
            Map.entry("ENV_SKY_CLOUDS", new PassBudget(2200, 120, 64)),
            Map.entry("BLIT_GENERAL", new PassBudget(6797, 450, 76)),
            Map.entry("DEBUG_BLIT", new PassBudget(3200, 150, 76)),
            Map.entry("RASTER_TRANSLUCENT", new PassBudget(5972, 353, 94)));

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = new RefuxSlangBackend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void generateSpirvAndPtxStaticMetricsReport() throws IOException {
        BackendProfile profile = BackendProfile.valueOf(
                System.getProperty("voxelc.metrics.profile", BackendProfile.IMR_SSBO_MINMAX.name()));
        String ptxArch = System.getProperty("voxelc.ptxas.arch", "sm_61");
        boolean enforceBudgets = Boolean.parseBoolean(System.getProperty("voxelc.metrics.enforce", "true"));
        VirtualShaderOverlay overlay = BackendConfigGenerator.generateOverlay(profile);
        boolean ptxasAvailable = isPtxasAvailable();

        List<PassMetrics> rows = new ArrayList<>();
        for (ComputePassId pass : ComputePassId.values()) {
            String moduleName = stripSlangSuffix(pass.shaderPath());
            CompiledArtifact spirv = compiler.compile(CompileRequest.classpath(
                    moduleName,
                    pass.entryPoint(),
                    ShaderStage.COMPUTE,
                    ShaderCompileOptions.spirv15(pass.compileMacros(), overlay)));

            SpirvStats spirvStats = analyzeSpirv(spirv.bytecode());
            PtxStats ptxStats = compileAndAnalyzePtx(moduleName, pass, overlay, ptxasAvailable, ptxArch);
            rows.add(new PassMetrics(pass, spirvStats, ptxStats));
        }

        assertEquals(ComputePassId.values().length, rows.size());

        String report = formatMarkdownReport(profile, ptxArch, ptxasAvailable, rows);
        Path reportPath = Path.of("build/reports/shader-static-metrics.md");
        Files.createDirectories(reportPath.getParent());
        Files.writeString(reportPath, report, StandardCharsets.UTF_8);
        System.out.println(report);

        assertBaselineMetrics(rows, ptxasAvailable);
        if (enforceBudgets) {
            assertStrictBudgets(rows, profile, ptxArch, ptxasAvailable);
        }
    }

    private static void assertBaselineMetrics(List<PassMetrics> rows, boolean ptxasAvailable) {
        for (PassMetrics row : rows) {
            ComputePassId pass = row.pass();
            SpirvStats spirv = row.spirv();
            assertTrue(spirv.byteSize() > 20 && spirv.byteSize() % Integer.BYTES == 0,
                    "Expected valid SPIR-V byte stream for " + pass);
            assertTrue(spirv.instructions() > 0, "Expected non-empty SPIR-V for " + pass);
            assertTrue(spirv.ssaBound() > 0, "Expected positive SSA bound for " + pass);
            assertTrue(spirv.wgThreads() > 0, "Expected positive workgroup thread count for " + pass);
            assertTrue(spirv.bindings() > 0, "Expected reflected descriptor bindings for " + pass);
            assertTrue(spirv.branches() >= 0, "Expected non-negative branch count for " + pass);

            if (ptxasAvailable) {
                PtxStats ptx = row.ptx();
                assertEquals("OK", ptx.status(), "ptxas failed for " + pass + ": " + ptx.note());
                assertTrue(ptx.regs() > 0, "Expected positive register count for " + pass);
                assertEquals(0, ptx.spillStores(), "Non-zero spill stores for " + pass);
                assertEquals(0, ptx.spillLoads(), "Non-zero spill loads for " + pass);
            }
        }
    }

    private static void assertStrictBudgets(
            List<PassMetrics> rows,
            BackendProfile profile,
            String ptxArch,
            boolean ptxasAvailable) {
        List<String> violations = new ArrayList<>();
        boolean checkPtxRegs = ptxasAvailable
                && profile == BackendProfile.IMR_SSBO_MINMAX;

        for (PassMetrics row : rows) {
            String name = row.pass().name();
            PassBudget budget = STRICT_BUDGETS.get(name);
            if (budget == null) {
                violations.add(name + ": missing strict budget definition");
                continue;
            }
            if (row.spirv().instructions() > budget.maxInstructions()) {
                violations.add(name + " SPIR-V instructions=" + row.spirv().instructions()
                        + " > budget " + budget.maxInstructions());
            }
            if (row.spirv().branches() > budget.maxBranches()) {
                violations.add(name + " SPIR-V branches=" + row.spirv().branches()
                        + " > budget " + budget.maxBranches());
            }
            if (checkPtxRegs && row.ptx().regs() > budget.maxPtxRegs()) {
                violations.add(name + " ptxas regs=" + row.ptx().regs()
                        + " > budget " + budget.maxPtxRegs());
            }
        }
        assertTrue(violations.isEmpty(),
                "Strict shader static metrics budget violations:\n - " + String.join("\n - ", violations));
    }

    private static PtxStats compileAndAnalyzePtx(
            String moduleName,
            ComputePassId pass,
            VirtualShaderOverlay overlay,
            boolean ptxasAvailable,
            String ptxArch) {
        try {
            CompiledArtifact ptx = compiler.compile(CompileRequest.classpath(
                    moduleName,
                    pass.entryPoint(),
                    ShaderStage.COMPUTE,
                    ShaderCompileOptions.ptx(pass.compileMacros(), overlay)));
            String ptxText = ptx.asUtf8Text();
            if (!ptxasAvailable) {
                return PtxStats.ptxOnly(ptxText.length());
            }
            return runPtxas(pass.name(), ptxText, ptxArch);
        } catch (ShaderCompilationException ex) {
            return PtxStats.unsupported(firstMeaningfulLine(ex.diagnostics(), ex.getMessage()));
        } catch (Exception ex) {
            return PtxStats.unsupported(firstMeaningfulLine("", ex.getMessage()));
        }
    }

    private static PtxStats runPtxas(String passName, String ptxText, String ptxArch) {
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("voxelc-ptxas-");
            Path ptxFile = tempDir.resolve(passName + ".ptx");
            Path cubinFile = tempDir.resolve(passName + ".cubin");
            Files.writeString(ptxFile, ptxText, StandardCharsets.UTF_8);

            String effectiveArch = resolveEffectivePtxArch(ptxText, ptxArch);
            Process process = new ProcessBuilder(
                    "ptxas", "-v", "-arch=" + effectiveArch,
                    ptxFile.toAbsolutePath().toString(),
                    "-o", cubinFile.toAbsolutePath().toString())
                    .redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return PtxStats.unsupported("ptxas timeout");
            }
            if (process.exitValue() != 0) {
                return PtxStats.unsupported("ptxas err: " + firstMeaningfulLine(output, "exit=" + process.exitValue()));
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

    private static boolean isPtxasAvailable() {
        try {
            Process p = new ProcessBuilder("ptxas", "--version")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception _) {
            return false;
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

        int wgThreads = reflection.workgroupSize().isEmpty()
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
                wgThreads,
                reflection.sharedMemoryBytes(),
                reflection.bindings().size(),
                reflection.specConstants().size());
    }

    private static String formatMarkdownReport(
            BackendProfile profile,
            String ptxArch,
            boolean ptxasAvailable,
            List<PassMetrics> rows) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("\n# VoxelC Compute Shader Static Metrics Report\n\n");
        sb.append("- Profile: `").append(profile.name()).append("`\n");
        sb.append("- `ptxas`: ").append(ptxasAvailable ? ("available (`" + ptxArch + "`)") : "not found on PATH").append('\n');
        sb.append("\n| Pass | WG | Bind | SpecC | SPIR-V Inst | SSA Bound | Branches | Tex/Img | Atomics | Barriers | LDS (B) | PTX/ptxas Regs | Spill (S/L B) | PTX Status |\n");
        sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |\n");
        for (PassMetrics row : rows) {
            SpirvStats s = row.spirv();
            PtxStats p = row.ptx();
            String regsCol = p.regs() >= 0 ? Integer.toString(p.regs()) : "-";
            String spillCol = p.regs() >= 0 ? (p.spillStores() + "/" + p.spillLoads()) : "-";
            String statusCol = p.note().isEmpty() ? p.status() : (p.status() + ": " + p.note());
            sb.append("| ").append(row.pass().name())
                    .append(" | ").append(s.wgThreads())
                    .append(" | ").append(s.bindings())
                    .append(" | ").append(s.specConstants())
                    .append(" | ").append(s.instructions())
                    .append(" | ").append(s.ssaBound())
                    .append(" | ").append(s.branches())
                    .append(" | ").append(s.texOps())
                    .append(" | ").append(s.atomics())
                    .append(" | ").append(s.barriers())
                    .append(" | ").append(s.sharedMemBytes())
                    .append(" | ").append(regsCol)
                    .append(" | ").append(spillCol)
                    .append(" | ").append(statusCol.replace("|", "/"))
                    .append(" |\n");
        }
        sb.append('\n');
        return sb.toString();
    }

    private static String stripSlangSuffix(String path) {
        return path.endsWith(".slang") ? path.substring(0, path.length() - ".slang".length()) : path;
    }

    private static int matchInt(Pattern pattern, String text, int fallback) {
        Matcher m = pattern.matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : fallback;
    }

    private static String firstMeaningfulLine(String diagnostics, String fallback) {
        String source = (diagnostics != null && !diagnostics.isBlank()) ? diagnostics : (fallback == null ? "" : fallback);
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
            int wgThreads,
            int sharedMemBytes,
            int bindings,
            int specConstants) {
    }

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

    private record PassMetrics(ComputePassId pass, SpirvStats spirv, PtxStats ptx) {
    }

    private record PassBudget(int maxInstructions, int maxBranches, int maxPtxRegs) {
    }
}
