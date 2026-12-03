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
final class ShaderStaticMetricsReportTest {

    private static final Pattern REGS_PATTERN = Pattern.compile("Used\\s+(\\d+)\\s+registers");
    private static final Pattern SPILL_STORE_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+spill\\s+stores");
    private static final Pattern SPILL_LOAD_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+spill\\s+loads");
    private static final Pattern SMEM_PATTERN = Pattern.compile("(\\d+)\\s+bytes\\s+smem");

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
        String ptxArch = System.getProperty("voxelc.ptxas.arch", "sm_86");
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
        for (PassMetrics row : rows) {
            assertTrue(row.spirv().instructions() > 0, "Expected non-empty SPIR-V for " + row.pass());
        }

        String report = formatMarkdownReport(profile, ptxArch, ptxasAvailable, rows);
        Path reportPath = Path.of("build/reports/shader-static-metrics.md");
        Files.createDirectories(reportPath.getParent());
        Files.writeString(reportPath, report, StandardCharsets.UTF_8);
        System.out.println(report);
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

            Process process = new ProcessBuilder(
                    "ptxas", "-v", "-arch=" + ptxArch,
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
}
