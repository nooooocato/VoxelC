import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LiveGpuCheck {
    private static final Pattern REPORT_OBJ = Pattern.compile(
            "\\{\"passName\":\"([^\"]+)\",\"executableName\":\"([^\"]*)\",\"stages\":\"([^\"]*)\",\"subgroupSize\":(\\d+),\"statistics\":\\[(.*?)\\]");
    private static final Pattern STAT_OBJ = Pattern.compile(
            "\\{\"name\":\"([^\"]+)\",\"description\":\"[^\"]*\",\"format\":\"[^\"]*\",\"value\":\"([^\"]*)\"\\}");

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 26300;
        Path outFile = args.length > 1 ? Path.of(args[1]) : Path.of("build/reports/live-gpu-check.md");
        Files.createDirectories(outFile.getParent());

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String metricsJson;
        String isaJson;
        try {
            metricsJson = get(client, "http://127.0.0.1:" + port + "/api/metrics");
            isaJson = get(client, "http://127.0.0.1:" + port + "/api/shader-isa");
        } catch (ConnectException ex) {
            String msg = "# Live GPU Check\n\nNo running VoxelC Web Inspector found at `http://127.0.0.1:"
                    + port + "`.\nStart `./gradlew :voxelc-adapter:runClientWithAgent` or `runClientVvl` first.\n";
            Files.writeString(outFile, msg, StandardCharsets.UTF_8);
            System.out.println(msg);
            return;
        }

        if (!metricsJson.contains("\"latest\"") || !isaJson.contains("\"reports\"")) {
            throw new IllegalStateException("Malformed Web Inspector JSON payload on port " + port);
        }

        StringBuilder md = new StringBuilder();
        md.append("# Live GPU Check (`127.0.0.1:").append(port).append("`)\n\n");
        md.append("## Telemetry Snapshot (`/api/metrics`)\n\n");
        md.append("- **viewMode**: `").append(extractJsonField(metricsJson, "viewMode", "null")).append("`\n");
        md.append("- **viewport**: `").append(extractJsonField(metricsJson, "viewportWidth", "?"))
                .append('x').append(extractJsonField(metricsJson, "viewportHeight", "?")).append("`\n");
        md.append("- **cpuTotalMs**: `").append(extractJsonField(metricsJson, "cpuTotalMs", "null")).append("`\n");
        md.append("- **gpuTotalMs**: `").append(extractJsonField(metricsJson, "gpuTotalMs", "null")).append("`\n");
        md.append("- **bottleneck**: `").append(extractJsonField(metricsJson, "bottleneck", "null")).append("`\n\n");

        md.append("## Pipeline ISA & Register Audit (`/api/shader-isa`)\n\n");
        md.append("| Pass | Subgroup | Key Driver Statistics |\n");
        md.append("| :--- | :---: | :--- |\n");

        List<String> spillViolations = new ArrayList<>();
        Matcher rm = REPORT_OBJ.matcher(isaJson);
        int reportCount = 0;
        while (rm.find()) {
            reportCount++;
            String passName = rm.group(1);
            String subgroup = rm.group(4);
            String statsBody = rm.group(5);
            List<String> highlights = new ArrayList<>();
            Matcher sm = STAT_OBJ.matcher(statsBody);
            while (sm.find()) {
                String statName = sm.group(1);
                String statVal = sm.group(2);
                String lower = statName.toLowerCase();
                if (lower.contains("register") || lower.contains("vgpr") || lower.contains("sgpr")
                        || lower.contains("spill") || lower.contains("scratch") || lower.contains("shared")
                        || lower.contains("occupancy") || lower.contains("local") || lower.contains("instruction")) {
                    highlights.add(statName + "=" + statVal);
                }
                if ((lower.contains("spill") || lower.contains("scratch")) && isNonZeroNumeric(statVal)) {
                    spillViolations.add(passName + " -> " + statName + "=" + statVal);
                }
            }
            md.append("| `").append(passName).append("` | ").append(subgroup).append(" | ")
                    .append(highlights.isEmpty() ? "(no driver stats)" : String.join(", ", highlights))
                    .append(" |\n");
        }
        if (reportCount == 0) {
            md.append("| *(none)* | - | No pipeline executable reports captured yet |\n");
        }
        md.append('\n');

        if (!spillViolations.isEmpty()) {
            md.append("## Spill Violations\n\n");
            spillViolations.forEach(v -> md.append("- `").append(v).append("`\n"));
        }

        Files.writeString(outFile, md.toString(), StandardCharsets.UTF_8);
        System.out.println(md);
        if (!spillViolations.isEmpty()) {
            System.err.println("ERROR: Non-zero driver spill/scratch detected: " + spillViolations);
            System.exit(2);
        }
    }

    private static String get(HttpClient client, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + url);
        }
        return resp.body();
    }

    private static String extractJsonField(String json, String key, String fallback) {
        Matcher m = Pattern.compile("\"" + key + "\":(?:\"([^\"]*)\"|([0-9eE.+\\-]+|null|true|false))").matcher(json);
        if (!m.find()) {
            return fallback;
        }
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static boolean isNonZeroNumeric(String raw) {
        try {
            return Double.parseDouble(raw.trim()) > 0.0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
