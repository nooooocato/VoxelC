package dev.voxelc.debug.core.offline;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * CLI entrypoint for {@code java tools/VoxelCDebugCli.java vclod-inspect <subcommand> <cacheDir>}
 * launched via {@code voxelc-debug-core/build/trace-classpath.argfile} ({@code FR-4}).
 */
public final class VclodInspectCli {

    private VclodInspectCli() {}

    public static void main(String[] args) {
        int rc = run(args, System.out, System.err);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    /**
     * Executes {@code summary|audit|column|page|map <cacheDir> [flags]} returning a POSIX exit
     * code.
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage(out);
            return 0;
        }
        String sub = args[0].trim().toLowerCase(Locale.ROOT);
        List<String> positional = new ArrayList<>();
        Integer cx = null;
        Integer cz = null;
        Integer lod = null;
        Integer px = null;
        Integer pz = null;
        Path pngOut = null;
        long policyHash = 0L;
        boolean strict = false;

        try {
            for (int i = 1; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--cx" -> cx = Integer.parseInt(requireArg(args, ++i, a));
                    case "--cz" -> cz = Integer.parseInt(requireArg(args, ++i, a));
                    case "--lod" -> lod = Integer.parseInt(requireArg(args, ++i, a));
                    case "--px" -> px = Integer.parseInt(requireArg(args, ++i, a));
                    case "--pz" -> pz = Integer.parseInt(requireArg(args, ++i, a));
                    case "--out" -> pngOut = Path.of(requireArg(args, ++i, a));
                    case "--policy-hash" -> policyHash = Long.decode(requireArg(args, ++i, a));
                    case "--strict" -> strict = true;
                    default -> positional.add(a);
                }
            }
            if (positional.isEmpty()) {
                err.println("Missing <cacheDir> argument");
                printUsage(err);
                return 2;
            }
            Path cacheDir = Path.of(positional.getFirst());
            VclodPackReader.PackIndex index = VclodPackReader.readDirectory(cacheDir);
            switch (sub) {
                case "summary" -> out.println(VclodOfflineAnalyzer.summarize(index).toJson());
                case "audit" -> {
                    VclodOfflineAnalyzer.AuditReport report =
                            VclodOfflineAnalyzer.audit(index, policyHash);
                    out.println(report.toJson());
                    if (strict && !report.passed()) {
                        return 1;
                    }
                }
                case "column" -> {
                    int cX = cx != null ? cx : parsePositionalInt(positional, 1, 0);
                    int cZ = cz != null ? cz : parsePositionalInt(positional, 2, 0);
                    String json = VclodOfflineAnalyzer.inspectColumnJson(index, cX, cZ);
                    out.println(json);
                    if (!isJsonOk(json)) {
                        return 1;
                    }
                }
                case "page" -> {
                    int pLod = lod != null ? lod : parsePositionalInt(positional, 1, 1);
                    int pX = px != null ? px : parsePositionalInt(positional, 2, 0);
                    int pZ = pz != null ? pz : parsePositionalInt(positional, 3, 0);
                    String json = VclodOfflineAnalyzer.inspectPageJson(index, pLod, pX, pZ);
                    out.println(json);
                    if (!isJsonOk(json)) {
                        return 1;
                    }
                }
                case "map" -> out.println(VclodOfflineAnalyzer.exportMapJsonAndPng(index, pngOut));
                case "delta-histogram", "delta_histogram" -> {
                    String json = VclodOfflineAnalyzer.analyzeDeltaHistogram(index).toJson();
                    if (pngOut != null) {
                        if (pngOut.getParent() != null) {
                            Files.createDirectories(pngOut.getParent());
                        }
                        Files.writeString(pngOut, json + "\n", StandardCharsets.UTF_8);
                    }
                    out.println(json);
                }
                default -> {
                    err.println("Unknown vclod-inspect subcommand: " + sub);
                    printUsage(err);
                    return 2;
                }
            }
            return 0;
        } catch (Exception ex) {
            err.println("vclod-inspect failed: " + ex.getMessage());
            return 1;
        }
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static int parsePositionalInt(List<String> positional, int idx, int fallback) {
        return idx < positional.size() ? Integer.parseInt(positional.get(idx)) : fallback;
    }

    private static boolean isJsonOk(String json) {
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        return !obj.has("ok") || obj.get("ok").getAsBoolean();
    }

    private static void printUsage(PrintStream out) {
        out.println(
                """
                Usage: vclod-inspect <summary|audit|column|page|map|delta-histogram> <cacheDir> [options]
                  summary         <cacheDir>
                  audit           <cacheDir> [--policy-hash HEX] [--strict]
                  column          <cacheDir> [--cx X --cz Z | X Z]
                  page            <cacheDir> [--lod L --px X --pz Z | L X Z]
                  map             <cacheDir> [--out lod_map.png]
                  delta-histogram <cacheDir> [--out report.json]\
                """);
    }
}
