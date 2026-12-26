package dev.voxelc.debug.core.trace;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * Headless CLI runner for {@code L1.5} {@code .vctrace} streaming &amp; {@code VmaRegionArena}
 * replay benchmarks (invoked via {@code .\gradlew replayTrace -PtraceArgs="..."}).
 */
public final class StreamingTraceCli {

    private StreamingTraceCli() {}

    public static void main(String[] args) throws Exception {
        int rc = run(args, System.out, System.err);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    /** Programmatic entry point returning a POSIX exit code ({@code 0} = all scenarios passed). */
    public static int run(String[] args, PrintStream out, PrintStream err) throws Exception {
        String scenario = "all";
        String tracePath = "";
        String exportPath = "";
        String tsvPath = "";
        String label = "replay";
        int rd = 0;
        int ticks = 0;
        long seed = 2026_1211L;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "-h", "--help" -> {
                    printHelp(out);
                    return 0;
                }
                case "--scenario" -> scenario = requireArg(args, ++i, "--scenario");
                case "--trace" -> tracePath = requireArg(args, ++i, "--trace");
                case "--export" -> exportPath = requireArg(args, ++i, "--export");
                case "--append-tsv" -> tsvPath = requireArg(args, ++i, "--append-tsv");
                case "--label" -> label = requireArg(args, ++i, "--label");
                case "--rd" -> rd = Integer.parseInt(requireArg(args, ++i, "--rd"));
                case "--ticks" -> ticks = Integer.parseInt(requireArg(args, ++i, "--ticks"));
                case "--seed" -> seed = Long.parseLong(requireArg(args, ++i, "--seed"));
                default -> {
                    err.println("Unknown option: " + a + " (use --help)");
                    return 2;
                }
            }
        }

        if (!tracePath.isEmpty()) {
            StreamingTrace loaded = StreamingTraceCodec.read(Path.of(tracePath));
            StreamingTraceReplayer.ReplayMetrics m = StreamingTraceReplayer.replay(loaded);
            emitResult(m, tsvPath, label, out);
            return m.passed() ? 0 : 1;
        }

        List<String> targets =
                "all".equalsIgnoreCase(scenario)
                        ? StreamingTraceScenarios.scenarioNames()
                        : List.of(scenario);
        if (!exportPath.isEmpty() && targets.size() != 1) {
            err.println("--export requires a single --scenario (not 'all')");
            return 2;
        }

        boolean allPassed = true;
        for (String name : targets) {
            StreamingTrace trace = StreamingTraceScenarios.create(name, rd, ticks, seed);
            if (!exportPath.isEmpty()) {
                StreamingTraceCodec.write(Path.of(exportPath), trace);
            }
            StreamingTraceReplayer.ReplayMetrics m = StreamingTraceReplayer.replay(trace);
            emitResult(m, tsvPath, label, out);
            allPassed &= m.passed();
        }
        if ("all".equalsIgnoreCase(scenario)) {
            Epoch4SidecarReplayJudge.SidecarBenchmarkResult sidecarRes =
                    Epoch4SidecarReplayJudge.evaluate();
            out.println(sidecarRes.toJson());
            allPassed &= sidecarRes.passed();
        }
        return allPassed ? 0 : 1;
    }

    private static void emitResult(
            StreamingTraceReplayer.ReplayMetrics m, String tsvPath, String label, PrintStream out)
            throws Exception {
        out.println(m.toJson());
        if (!tsvPath.isEmpty()) {
            m.appendTsv(Path.of(tsvPath), label);
        }
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static void printHelp(PrintStream out) {
        out.println(
                """
                VoxelC L1.5 Headless .vctrace Streaming & Arena Replayer
                Usage: .\\gradlew replayTrace [-PtraceArgs="<options>"]

                Options:
                  --scenario <name|all>  Built-in scenario (high_rd_flight, yaw_oscillation, light_grid_pressure, mixed_lod_churn, all)
                  --trace <file.vctrace> Replay a recorded .vctrace v1 binary file
                  --export <file>        Save generated single scenario as a .vctrace v1 file
                  --rd <N>               Override render distance (chunks)
                  --ticks <N>            Override tick count
                  --seed <L>             Override deterministic PRNG seed
                  --append-tsv <file>    Append metrics row to TSV experiment ledger
                  --label <name>         Label recorded in --append-tsv
                  --help                 Show this help message\
                """);
    }
}
