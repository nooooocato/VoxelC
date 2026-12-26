package dev.voxelc.core.atlas;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.rendergraph.BarrierBatch;
import dev.voxelc.core.rendergraph.BarrierPlanner;
import dev.voxelc.core.rendergraph.ProductionRenderGraphBuilder;
import dev.voxelc.core.rendergraph.RenderGraph;
import dev.voxelc.core.rendergraph.RenderPassSpec;
import dev.voxelc.core.rendergraph.ResourceUsage;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L4 Repo Atlas exporter generating live {@code
 * build/reports/atlas/{rendergraph,gpu-contracts,slang-imports,large-files}.md}.
 */
@Tag("atlas")
final class RenderGraphAtlasExporterTest {

    private static final List<String> MODULES =
            List.of(
                    "voxelc-api",
                    "voxelc-schema",
                    "voxelc-lod",
                    "voxelc-texture",
                    "voxelc-shader-compiler",
                    "voxelc-core",
                    "voxelc-adapter",
                    "voxelc-agent",
                    "voxelc-debug-core",
                    "voxelc-debug-fabric");

    private static final Map<String, String> JAVA_LAYOUT_BY_SLANG =
            Map.ofEntries(
                    Map.entry("QuadData", "QuadData"),
                    Map.entry("TileWorkItem", "TileWorkItemLayout"),
                    Map.entry("TileMeta", "TileMetaLayout"),
                    Map.entry("MaterialVariant", "MaterialVariantLayout"),
                    Map.entry("MaterialEntry", "MaterialEntryLayout"),
                    Map.entry("DynamicAnimFrame", "DynamicAnimFrameLayout"),
                    Map.entry("SectionMeta", "SectionMetaLayout"),
                    Map.entry("MacroMaskHeader", "MacroMaskHeaderLayout"),
                    Map.entry("GeneralQuad", "GeneralQuadLayout"),
                    Map.entry("ShadingUniforms", "ShadingUniformsLayout"),
                    Map.entry("RasterQuad", "RasterQuadLayout"),
                    Map.entry("FrameUniforms", "FrameUniformsLayout"),
                    Map.entry("SkyAndCloudUniforms", "SkyAndCloudUniformsLayout"));

    @Test
    void exportVoxelCAtlasSubReports() throws IOException {
        Path repoRoot = findRepoRoot();
        Path atlasDir = repoRoot.resolve("build/reports/atlas");
        Files.createDirectories(atlasDir);

        exportRenderGraph(atlasDir.resolve("rendergraph.md"));
        exportGpuContracts(atlasDir.resolve("gpu-contracts.md"));
        exportSlangImports(repoRoot, atlasDir.resolve("slang-imports.md"));
        exportLargeFiles(repoRoot, atlasDir.resolve("large-files.md"));
    }

    private static void exportRenderGraph(Path out) throws IOException {
        RenderGraph.CompiledRenderGraph world =
                ProductionRenderGraphBuilder.buildWorldGraph(1920, 1080, false).compile(1920, 1080);
        RenderGraph.CompiledRenderGraph hand =
                ProductionRenderGraphBuilder.buildHandSubGraph(1920, 1080, false)
                        .compile(1920, 1080);
        BarrierPlanner.DualBarrierPlans worldBarriers = world.planStaticBarriers();
        BarrierPlanner.DualBarrierPlans handBarriers = hand.planStaticBarriers();

        StringBuilder md = new StringBuilder();
        md.append("# RenderGraph Pass DAG & Barriers\n\n");
        md.append("- **World Live Passes**: ")
                .append(world.livePasses().size())
                .append(" (pruned: ")
                .append(world.prunedPassIds().size())
                .append(", live resources: ")
                .append(world.liveResources().size())
                .append(")\n");
        md.append("- **World Barriers**: initial=")
                .append(worldBarriers.initialPlan().totalBarrierCount())
                .append(", steady=")
                .append(worldBarriers.steadyStatePlan().totalBarrierCount())
                .append('\n');
        md.append("- **Hand Live Passes**: ")
                .append(hand.livePasses().size())
                .append(" (barriers initial=")
                .append(handBarriers.initialPlan().totalBarrierCount())
                .append(", steady=")
                .append(handBarriers.steadyStatePlan().totalBarrierCount())
                .append(")\n\n");

        md.append("## World RenderGraph Order (`1920x1080`)\n\n```mermaid\nflowchart TD\n");
        List<RenderPassSpec> wPasses = world.livePasses();
        for (int i = 0; i < wPasses.size(); i++) {
            RenderPassSpec p = wPasses.get(i);
            String label =
                    p.id()
                            + (p.computePassId() != null
                                    ? " [" + p.computePassId().name() + "]"
                                    : "");
            md.append("    ").append(p.id()).append("[\"").append(label).append("\"]\n");
            if (i > 0) {
                md.append("    ")
                        .append(wPasses.get(i - 1).id())
                        .append(" --> ")
                        .append(p.id())
                        .append('\n');
            }
        }
        md.append("```\n\n");

        appendPassTable(md, "World Passes", world, worldBarriers);
        appendPassTable(md, "First-Person Hand Passes", hand, handBarriers);
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
    }

    private static void appendPassTable(
            StringBuilder md,
            String title,
            RenderGraph.CompiledRenderGraph compiled,
            BarrierPlanner.DualBarrierPlans barriers) {
        md.append("## ").append(title).append("\n\n");
        md.append(
                "| # | Pass ID | Stage | ComputePassId | Reads | Writes | Init/Steady Barriers |\n");
        md.append("| :---: | :--- | :--- | :--- | :--- | :--- | :---: |\n");
        List<RenderPassSpec> passes = compiled.livePasses();
        for (int i = 0; i < passes.size(); i++) {
            RenderPassSpec p = passes.get(i);
            String reads = joinResources(p.readUsages());
            String writes = joinResources(p.writeUsages());
            BarrierBatch init = barriers.initialPlan().batchForPass(p.id());
            BarrierBatch steady = barriers.steadyStatePlan().batchForPass(p.id());
            int ib = init != null ? init.totalBarrierCount() : 0;
            int sb = steady != null ? steady.totalBarrierCount() : 0;
            md.append("| ")
                    .append(i + 1)
                    .append(" | `")
                    .append(p.id())
                    .append('`')
                    .append(" | `")
                    .append(p.stage().name())
                    .append('`')
                    .append(" | ")
                    .append(p.computePassId() != null ? "`" + p.computePassId().name() + "`" : "-")
                    .append(" | ")
                    .append(reads)
                    .append(" | ")
                    .append(writes)
                    .append(" | ")
                    .append(ib)
                    .append(" / ")
                    .append(sb)
                    .append(" |\n");
        }
        md.append('\n');
    }

    private static String joinResources(List<ResourceUsage> usages) {
        if (usages.isEmpty()) {
            return "-";
        }
        Set<String> names = new LinkedHashSet<>();
        for (ResourceUsage u : usages) {
            names.add("`" + u.resourceName() + "`");
        }
        return String.join(", ", names);
    }

    private static void exportGpuContracts(Path out) throws IOException {
        Map<String, ShaderReflection.StructLayout> layouts = new TreeMap<>();
        Map<String, Set<String>> usedByPasses = new LinkedHashMap<>();

        try (ShaderCompilerBackend compiler = SharedTestShaderCompiler.backend()) {
            for (ComputePassId pass : ComputePassId.values()) {
                String mod =
                        pass.shaderPath().endsWith(".slang")
                                ? pass.shaderPath()
                                        .substring(
                                                0, pass.shaderPath().length() - ".slang".length())
                                : pass.shaderPath();
                CompiledArtifact artifact =
                        compiler.compile(
                                CompileRequest.classpath(
                                        mod,
                                        pass.entryPoint(),
                                        ShaderStage.COMPUTE,
                                        ShaderCompileOptions.spirv15()));
                ShaderReflection refl = SpirvInspector.inspect(artifact.bytecode());
                for (ShaderReflection.StructLayout s : refl.structs()) {
                    String canonical = canonicalStructName(s.name());
                    if (canonical.startsWith("_Array_")) {
                        continue;
                    }
                    layouts.putIfAbsent(canonical, s);
                    usedByPasses.computeIfAbsent(canonical, _ -> new TreeSet<>()).add(pass.name());
                }
            }
            String staged =
                    """
                    import common.v2_types;
                    [[vk::binding(0, 0)]] StructuredBuffer<MacroMaskHeader> g_M;
                    [[vk::binding(1, 0)]] RWStructuredBuffer<uint> g_O;
                    [shader("compute")][numthreads(1,1,1)]
                    void main(uint3 t : SV_DispatchThreadID) { g_O[0] = g_M[0].wordOffset; }
                    """;
            CompiledArtifact stagedArt =
                    compiler.compile(
                            CompileRequest.inline(
                                    "atlas_staged_probe",
                                    staged,
                                    "main",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            for (ShaderReflection.StructLayout s :
                    SpirvInspector.inspect(stagedArt.bytecode()).structs()) {
                String canonical = canonicalStructName(s.name());
                if (canonical.startsWith("_Array_")) {
                    continue;
                }
                layouts.putIfAbsent(canonical, s);
                usedByPasses.computeIfAbsent(canonical, _ -> new TreeSet<>()).add("(staged)");
            }
        }

        StringBuilder md = new StringBuilder();
        md.append("# CPU <-> GPU Struct ABI Contracts\n\n");
        md.append("Total reflected buffer-backed GPU structs: **")
                .append(layouts.size())
                .append("**\n\n");
        md.append(
                "| Slang Struct | Java Layout | ArrayStride (B) | Payload (B) | Padding (B) | Waste % | Used By Passes |\n");
        md.append("| :--- | :--- | :---: | :---: | :---: | :---: | :--- |\n");
        for (Map.Entry<String, ShaderReflection.StructLayout> e : layouts.entrySet()) {
            String name = e.getKey();
            ShaderReflection.StructLayout s = e.getValue();
            String javaClass = JAVA_LAYOUT_BY_SLANG.getOrDefault(name, "-");
            String passes = String.join(", ", usedByPasses.getOrDefault(name, Set.of()));
            md.append(
                    String.format(
                            "| `%s` | `%s` | %d | %d | %d | %.1f%% | %s |%n",
                            name,
                            javaClass,
                            s.arrayStride(),
                            s.memberBytesSum(),
                            s.paddingBytes(),
                            s.paddingWasteRatio() * 100.0,
                            passes));
        }
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
    }

    private static String canonicalStructName(String name) {
        int idx = name.lastIndexOf('_');
        if (idx > 0) {
            String suffix = name.substring(idx + 1);
            if (suffix.equals("std430") || suffix.equals("std140") || suffix.equals("natural")) {
                return name.substring(0, idx);
            }
        }
        return name;
    }

    private static void exportSlangImports(Path repoRoot, Path out) throws IOException {
        Path shadersRoot = repoRoot.resolve("voxelc-core/src/main/resources/assets/voxelc/shaders");
        Pattern impPattern =
                Pattern.compile(
                        "^\\s*(?:__exported\\s+)?import\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
        Pattern ifPattern = Pattern.compile("^\\s*#\\s*if(?:def|ndef)?\\b", Pattern.MULTILINE);

        Map<String, List<String>> importsByFile = new TreeMap<>();
        int totalIfDirectives = 0;
        try (Stream<Path> walk = Files.walk(shadersRoot)) {
            List<Path> files =
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".slang"))
                            .sorted()
                            .toList();
            for (Path f : files) {
                String rel = shadersRoot.relativize(f).toString().replace('\\', '/');
                String src = Files.readString(f, StandardCharsets.UTF_8);
                List<String> imps = new ArrayList<>();
                Matcher m = impPattern.matcher(src);
                while (m.find()) {
                    imps.add(m.group(1));
                }
                importsByFile.put(rel, imps);
                Matcher im = ifPattern.matcher(src);
                while (im.find()) {
                    totalIfDirectives++;
                }
            }
        }

        StringBuilder md = new StringBuilder();
        md.append("# Slang Shader Module Import Graph\n\n");
        md.append("- **Total `.slang` files**: ").append(importsByFile.size()).append('\n');
        md.append("- **Total `#if`/`#ifdef`/`#ifndef` directives**: ")
                .append(totalIfDirectives)
                .append("\n\n");
        md.append("## `common/*` Internal Module Graph\n\n```mermaid\nflowchart LR\n");
        for (Map.Entry<String, List<String>> e : importsByFile.entrySet()) {
            if (!e.getKey().startsWith("common/")) {
                continue;
            }
            String node = e.getKey().replace("common/", "").replace(".slang", "");
            for (String imp : e.getValue()) {
                String target = imp.startsWith("common.") ? imp.substring("common.".length()) : imp;
                md.append("    ").append(node).append(" --> ").append(target).append('\n');
            }
        }
        md.append(
                "```\n\n## All Slang Files & Imports\n\n| Shader File | Imports |\n| :--- | :--- |\n");
        for (Map.Entry<String, List<String>> e : importsByFile.entrySet()) {
            md.append("| `")
                    .append(e.getKey())
                    .append("` | ")
                    .append(e.getValue().isEmpty() ? "-" : String.join(", ", e.getValue()))
                    .append(" |\n");
        }
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
    }

    private static void exportLargeFiles(Path repoRoot, Path out) throws IOException {
        record FileSize(String path, int lines) {}
        List<FileSize> over800 = new ArrayList<>();
        List<FileSize> watchlist = new ArrayList<>();

        for (String mod : MODULES) {
            for (String ss : List.of("main", "client")) {
                Path dir = repoRoot.resolve(mod).resolve("src").resolve(ss).resolve("java");
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(dir)) {
                    for (Path p :
                            walk.filter(Files::isRegularFile)
                                    .filter(f -> f.toString().endsWith(".java"))
                                    .toList()) {
                        int lines = Files.readAllLines(p, StandardCharsets.UTF_8).size();
                        String rel = repoRoot.relativize(p).toString().replace('\\', '/');
                        if (lines >= 800) {
                            over800.add(new FileSize(rel, lines));
                        } else if (lines >= 600) {
                            watchlist.add(new FileSize(rel, lines));
                        }
                    }
                }
            }
        }
        Path slangCommon =
                repoRoot.resolve("voxelc-core/src/main/resources/assets/voxelc/shaders/common");
        if (Files.isDirectory(slangCommon)) {
            try (Stream<Path> walk = Files.list(slangCommon)) {
                for (Path p :
                        walk.filter(Files::isRegularFile)
                                .filter(f -> f.toString().endsWith(".slang"))
                                .toList()) {
                    int lines = Files.readAllLines(p, StandardCharsets.UTF_8).size();
                    String rel = repoRoot.relativize(p).toString().replace('\\', '/');
                    if (lines >= 800) {
                        over800.add(new FileSize(rel, lines));
                    } else if (lines >= 600) {
                        watchlist.add(new FileSize(rel, lines));
                    }
                }
            }
        }
        Comparator<FileSize> byLinesDesc =
                Comparator.comparingInt(FileSize::lines).reversed().thenComparing(FileSize::path);
        over800.sort(byLinesDesc);
        watchlist.sort(byLinesDesc);

        StringBuilder md = new StringBuilder();
        md.append("# File Size Soft Review Radar\n\n");
        md.append(
                "> Observational radar only (does not fail CI). Files `>= 800` lines are flagged for `conductor-review`.\n\n");
        md.append("## Review Required (`>= 800` lines — `conductor-review` flag): ")
                .append(over800.size())
                .append("\n\n");
        if (over800.isEmpty()) {
            md.append("- None.\n\n");
        } else {
            for (FileSize fs : over800) {
                md.append("- `")
                        .append(fs.path())
                        .append("` (**")
                        .append(fs.lines())
                        .append("** lines)\n");
            }
            md.append('\n');
        }
        md.append("## Watchlist (`600-799` lines): ").append(watchlist.size()).append("\n\n");
        if (watchlist.isEmpty()) {
            md.append("- None.\n");
        } else {
            for (FileSize fs : watchlist) {
                md.append("- `")
                        .append(fs.path())
                        .append("` (")
                        .append(fs.lines())
                        .append(" lines)\n");
            }
        }
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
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
