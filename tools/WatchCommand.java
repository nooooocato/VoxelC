import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * JDK 25 JEP 458 sibling CLI handler for {@code watch arm|status|dump|wait|stop}, driving VoxelC's
 * in-engine Black-Box Flight Recorder &amp; Oscilloscope Trigger Engine.
 */
public final class WatchCommand {

    private WatchCommand() {}

    static int handleWatch(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String op =
                args.isEmpty() || args.getFirst().startsWith("--")
                        ? "status"
                        : args.getFirst().toLowerCase(Locale.ROOT);
        List<String> opts =
                !args.isEmpty() && !args.getFirst().startsWith("--")
                        ? args.subList(1, args.size())
                        : args;
        return switch (op) {
            case "status" ->
                    postWatch(http, port, "{\"mode\":\"watch\",\"op\":\"status\"}", 15, out, err);
            case "stop", "disarm" ->
                    postWatch(http, port, "{\"mode\":\"watch\",\"op\":\"stop\"}", 15, out, err);
            case "dump" -> {
                String reason = VoxelCDebugCli.parseStrOpt(opts, "--reason", "manual");
                int timeout = VoxelCDebugCli.parseIntOpt(opts, "--timeout", 20);
                String body =
                        "{\"mode\":\"watch\",\"op\":\"dump\",\"reason\":"
                                + VoxelCDebugCli.quote(reason)
                                + ",\"timeoutSec\":"
                                + timeout
                                + "}";
                yield postWatch(http, port, body, timeout + 10, out, err);
            }
            case "wait" -> {
                int timeout = VoxelCDebugCli.parseIntOpt(opts, "--timeout", 30);
                int since = VoxelCDebugCli.parseIntOpt(opts, "--since", 0);
                String body =
                        "{\"mode\":\"watch\",\"op\":\"wait\",\"timeoutSec\":"
                                + timeout
                                + ",\"sinceDumps\":"
                                + since
                                + "}";
                yield postWatch(http, port, body, timeout + 10, out, err);
            }
            case "arm" -> handleArm(http, port, opts, out, err);
            default -> {
                err.println(
                        "Unknown watch subcommand: "
                                + op
                                + " (expected arm|status|dump|wait|stop)");
                yield 2;
            }
        };
    }

    private static int handleArm(
            HttpClient http, int port, List<String> opts, PrintStream out, PrintStream err)
            throws Exception {
        String shorthand = VoxelCDebugCli.parseStrOpt(opts, "--shorthand", "");
        if (!shorthand.isBlank()) {
            String body =
                    "{\"mode\":\"watch\",\"op\":\"arm\",\"shorthand\":"
                            + VoxelCDebugCli.quote(shorthand)
                            + "}";
            return postWatch(http, port, body, 15, out, err);
        }
        String preset = VoxelCDebugCli.parseStrOpt(opts, "--preset", "").toLowerCase(Locale.ROOT);
        String triggersRaw =
                VoxelCDebugCli.parseStrOpt(
                        opts, "--triggers", VoxelCDebugCli.parseStrOpt(opts, "--trigger", ""));
        List<String> triggers = new ArrayList<>();
        if ("world_join".equals(preset)) {
            triggers.add("world_join");
        } else if ("anomaly".equals(preset)) {
            triggers.addAll(
                    List.of(
                            "disk_flush",
                            "dark_spike",
                            "sky_spike",
                            "luma_flash",
                            "capacity_rollback"));
        }
        if (!triggersRaw.isBlank()) {
            for (String tok : triggersRaw.split("[,;]+")) {
                if (!tok.isBlank()) {
                    triggers.add(tok.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (triggers.isEmpty()) {
            triggers.add("manual");
        }
        boolean isWorldJoinOnly = triggers.size() == 1 && "world_join".equals(triggers.getFirst());
        int ringSlots =
                VoxelCDebugCli.parseIntOpt(
                        opts,
                        "--frames",
                        VoxelCDebugCli.parseIntOpt(opts, "--ring", isWorldJoinOnly ? 16 : 24));
        int pre =
                VoxelCDebugCli.parseIntOpt(
                        opts, "--pre", isWorldJoinOnly ? 0 : Math.min(8, ringSlots / 2));
        int post =
                VoxelCDebugCli.parseIntOpt(
                        opts,
                        "--post",
                        isWorldJoinOnly
                                ? Math.max(0, ringSlots - 1)
                                : Math.min(7, ringSlots - 1 - pre));
        int stride = VoxelCDebugCli.parseIntOpt(opts, "--stride", isWorldJoinOnly ? 3 : 1);
        String label =
                VoxelCDebugCli.parseStrOpt(
                        opts, "--label", isWorldJoinOnly ? "world_join" : "watch");
        boolean autoFreeze = opts.contains("--auto-freeze") || opts.contains("--freeze");
        boolean rearm = !opts.contains("--oneshot") && !autoFreeze;
        int maxDumps = VoxelCDebugCli.parseIntOpt(opts, "--max-dumps", 4);
        int retireMin = VoxelCDebugCli.parseIntOpt(opts, "--retire-min", 64);
        int viewJump = VoxelCDebugCli.parseIntOpt(opts, "--view-jump", 2);
        String darkDelta = VoxelCDebugCli.parseStrOpt(opts, "--dark-delta", "0.015");
        String skyDelta = VoxelCDebugCli.parseStrOpt(opts, "--sky-delta", "0.025");
        String lumaDelta = VoxelCDebugCli.parseStrOpt(opts, "--luma-delta", "0.15");

        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"mode\":\"watch\",\"op\":\"arm\",\"label\":")
                .append(VoxelCDebugCli.quote(label));
        sb.append(",\"ringSlots\":").append(ringSlots);
        sb.append(",\"preFrames\":").append(pre);
        sb.append(",\"postFrames\":").append(post);
        sb.append(",\"sampleStride\":").append(stride);
        sb.append(",\"triggers\":[");
        for (int i = 0; i < triggers.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(VoxelCDebugCli.quote(triggers.get(i)));
        }
        sb.append("],\"darkSpikeDelta\":").append(darkDelta);
        sb.append(",\"skySpikeDelta\":").append(skyDelta);
        sb.append(",\"lumaFlashDelta\":").append(lumaDelta);
        sb.append(",\"retireSpikeMin\":").append(retireMin);
        sb.append(",\"viewJumpChunks\":").append(viewJump);
        sb.append(",\"autoFreeze\":").append(autoFreeze);
        sb.append(",\"rearm\":").append(rearm);
        sb.append(",\"maxDumps\":").append(maxDumps).append('}');
        return postWatch(http, port, sb.toString(), 15, out, err);
    }

    private static int postWatch(
            HttpClient http,
            int port,
            String body,
            int timeoutSec,
            PrintStream out,
            PrintStream err)
            throws Exception {
        HttpResponse<String> res =
                VoxelCDebugCli.post(http, port, "/api/capture/run", body, timeoutSec);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        if (res.statusCode() != 200 || resp.contains("\"ok\":false")) {
            err.println("watch command failed (HTTP " + res.statusCode() + ")");
            return 1;
        }
        return 0;
    }
}
