import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic fail-closed change-domain classifier, profile coverage verifier, and cross-lane
 * escalation router shared by {@code e2a-plan}, {@code e2a-run}, and {@code verify-verdict}.
 */
public final class E2aScopeClassifier {

    public static final String DOMAIN_OFFLINE = "OFFLINE";
    public static final String DOMAIN_SHADER_OPTICS = "SHADER_OPTICS";
    public static final String DOMAIN_STREAM1_ENTITY = "STREAM1_ENTITY";
    public static final String DOMAIN_LOD_STREAMING = "LOD_STREAMING";
    public static final String DOMAIN_SYNC_GRAPH = "SYNC_GRAPH";
    public static final String DOMAIN_PERF_HOTPATH = "PERF_HOTPATH";
    public static final String DOMAIN_FULL = "FULL";

    private static final Set<String> KNOWN_TOP_DIRS =
            Set.of(
                    "voxelc-api",
                    "voxelc-schema",
                    "voxelc-lod",
                    "voxelc-texture",
                    "voxelc-shader-compiler",
                    "voxelc-core",
                    "voxelc-adapter",
                    "voxelc-agent",
                    "voxelc-debug-core",
                    "voxelc-debug-fabric",
                    "kratos",
                    "scripts",
                    "tools",
                    "config",
                    "gradle",
                    "research");

    private static final Set<String> OFFLINE_ROOT_FILES =
            Set.of(
                    "README.md",
                    "AGENTS.md",
                    "AGENTS.local.md",
                    "LICENSE",
                    ".editorconfig",
                    ".gitattributes",
                    ".gitignore",
                    ".git-blame-ignore-revs",
                    ".oxlintrc.json",
                    "package.json",
                    "package-lock.json");

    private static final List<String> RENDER_LANE_PREFIXES =
            List.of(
                    "voxelc-schema/src/main/",
                    "voxelc-lod/src/main/",
                    "voxelc-texture/src/main/",
                    "voxelc-core/src/main/",
                    "voxelc-adapter/src/client/",
                    "voxelc-debug-core/src/main/",
                    "voxelc-debug-fabric/src/client/",
                    "tools/");

    private static final List<String> FULL_BLAST_PREFIXES =
            List.of(
                    "voxelc-api/src/main/",
                    "voxelc-agent/src/main/",
                    "voxelc-adapter/src/main/",
                    "voxelc-debug-fabric/src/main/",
                    "gradle/");

    private static final List<String> FULL_BLAST_FILES =
            List.of(
                    "tools/ProbeCommand.java",
                    "tools/E2aLive",
                    "tools/E2aScopeClassifier.java",
                    "tools/E2aGateThresholds.java",
                    "tools/VisualOracleProbes.java",
                    "v2_types.slang",
                    "frame_bindings.slang");

    private static final List<String> SYNC_MARKERS =
            List.of(
                    "VulkanSync2",
                    "RenderGraph",
                    "ResourceState",
                    "ViewportResourceSet",
                    "VulkanFrameExecutor",
                    "RingStagingBelt",
                    "DynamicQuadRing",
                    "StagingSlab",
                    "CaptureCommandSink",
                    "visBuffer",
                    "/mixin/");

    private static final List<String> STREAM1_ENTITY_MARKERS =
            List.of(
                    "voxelc-texture/src/main/",
                    "BlockMaterialRegistry",
                    "BlockStateDescriptorBaker",
                    "FluidQuad",
                    "MinecraftSubchunk",
                    "Custom3DModelCache",
                    "DecoArchetypeClassifier",
                    "SubchunkStream1Baker",
                    "TierATexture",
                    "ResourcePack",
                    "CutoutSpriteMaskHelper",
                    "FenceLod1SpriteBaker",
                    "HandTileRoi",
                    "/dynamic/");

    private static final List<String> LOD_SHADER_MARKERS =
            List.of("quad_setup", "visibility.slang", "cutout_lod.slang", "chain_lod.slang");

    private static final List<String> PERF_SHADER_MARKERS =
            List.of("raster_larrabee.slang", "micro_quad_raster.slang", "tile_");

    private static final List<String> PERF_LANE_MARKERS =
            List.of(
                    "voxelc-lod/src/main/java/dev/voxelc/lod/control/",
                    "voxelc-lod/src/main/java/dev/voxelc/lod/storage/",
                    "Streaming",
                    "Visibility",
                    "Residency",
                    "Vclod",
                    "Arena",
                    "MacroCell",
                    "MacroSection",
                    "Snapshot",
                    "TerrainCoordinator",
                    "SubchunkSource",
                    "LodParameter",
                    "RingStagingBelt",
                    "E2aLive",
                    "Pyramid",
                    "CutSet",
                    "LodDesired",
                    "DualWatermark",
                    "Rollup",
                    "Downsampler",
                    "Stage1CruiseInterleavePolicy",
                    "ClientFramePipeline");

    public record PlanResult(
            int changedCount,
            boolean unknownAreaTriggered,
            String profile,
            List<String> domains,
            String e2aRunProfile,
            List<String> playtestAxes,
            boolean laneTa,
            boolean laneTb,
            boolean laneTc,
            boolean laneTp,
            List<String> lanes,
            List<String> recommendedCommands) {

        public String toJson() {
            return "{\"changedCount\":"
                    + changedCount
                    + ",\"unknownAreaTriggered\":"
                    + unknownAreaTriggered
                    + ",\"profile\":"
                    + VoxelCDebugCli.quote(profile)
                    + ",\"domains\":"
                    + CliSupport.quoteStringList(domains)
                    + ",\"e2aRunProfile\":"
                    + VoxelCDebugCli.quote(e2aRunProfile)
                    + ",\"playtestAxes\":"
                    + CliSupport.quoteStringList(playtestAxes)
                    + ",\"T-A\":"
                    + laneTa
                    + ",\"T-B\":"
                    + laneTb
                    + ",\"T-C\":"
                    + laneTc
                    + ",\"T-P\":"
                    + laneTp
                    + ",\"lanes\":"
                    + CliSupport.quoteStringList(lanes)
                    + ",\"recommendedCommands\":"
                    + CliSupport.quoteStringList(recommendedCommands)
                    + "}";
        }
    }

    private E2aScopeClassifier() {}

    public static PlanResult classify(List<String> rawPaths, boolean forceFull) {
        boolean tA = forceFull;
        boolean tB = forceFull;
        boolean tC = forceFull;
        boolean tP = forceFull;
        boolean unknownArea = false;
        LinkedHashSet<String> domains = new LinkedHashSet<>();

        for (String p : rawPaths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            String n = normalizeRelPath(p);
            if (n.isEmpty()) {
                continue;
            }
            if (isUnknownTopLevelArea(n)) {
                unknownArea = true;
                tA = true;
                tB = true;
                tC = true;
                tP = true;
                domains.add(DOMAIN_FULL);
                continue;
            }
            if (isOfflineOnlyPath(n)) {
                continue;
            }
            if (isRootBuildOrUnknownFile(n)
                    || startsWithAny(n, FULL_BLAST_PREFIXES)
                    || containsAny(n, FULL_BLAST_FILES)) {
                tA = true;
                tB = true;
                tC = true;
                tP = true;
                domains.add(DOMAIN_FULL);
                continue;
            }
            if (containsAny(n, SYNC_MARKERS)) {
                tC = true;
                tB = true;
                tA = true;
                domains.add(DOMAIN_SYNC_GRAPH);
            } else if (n.endsWith(".slang")) {
                tB = true;
                tA = true;
                if (containsAny(n, LOD_SHADER_MARKERS)) {
                    domains.add(DOMAIN_LOD_STREAMING);
                } else {
                    domains.add(DOMAIN_SHADER_OPTICS);
                    if (containsAny(n, PERF_SHADER_MARKERS)) {
                        tP = true;
                        domains.add(DOMAIN_PERF_HOTPATH);
                    }
                }
            } else if (n.startsWith("voxelc-shader-compiler/src/main/")) {
                tA = true;
                domains.add(DOMAIN_SHADER_OPTICS);
            } else if (containsAny(n, STREAM1_ENTITY_MARKERS)) {
                tB = true;
                tA = true;
                domains.add(DOMAIN_STREAM1_ENTITY);
            } else if (startsWithAny(n, RENDER_LANE_PREFIXES)) {
                tB = true;
                tA = true;
                domains.add(DOMAIN_LOD_STREAMING);
            }
            if (containsAny(n, PERF_LANE_MARKERS)) {
                tP = true;
                domains.add(DOMAIN_PERF_HOTPATH);
            }
        }

        if (forceFull) {
            domains.clear();
            domains.add(DOMAIN_FULL);
        } else if (domains.isEmpty()) {
            domains.add(DOMAIN_OFFLINE);
        }

        int distinctLane2Domains = countDistinctLane2Domains(domains);
        if (unknownArea || domains.contains(DOMAIN_FULL) || distinctLane2Domains >= 3) {
            if (distinctLane2Domains >= 3) {
                tA = true;
                tB = true;
                tC = true;
                tP = true;
            }
            domains.add(DOMAIN_FULL);
        }

        String profile = resolvePrimaryProfile(domains);
        String e2aRunProfile = tB ? toCliProfile(profile) : "";
        List<String> playtestAxes = resolvePlaytestAxes(profile, tB);
        List<String> lanes = new ArrayList<>();
        List<String> cmds = new ArrayList<>();
        if (!tA && !tB && !tC && !tP) {
            lanes.add("L0");
            cmds.add("node ./scripts/run-gradle.mjs fastTest");
        } else {
            if (tA) {
                lanes.add("T-A");
                cmds.add("node ./scripts/run-gradle.mjs gpuSmoke");
            }
            if (tB) {
                lanes.add("T-B");
                if ("full".equals(e2aRunProfile) || "lod_streaming".equals(e2aRunProfile)) {
                    cmds.add(
                            "npm run debug:cli -- e2a-run --profile "
                                    + e2aRunProfile
                                    + " --nonce <uuid>");
                } else {
                    cmds.add(
                            "npm run debug:cli -- e2a-run --profile "
                                    + e2aRunProfile
                                    + " --auto-escalate --nonce <uuid>");
                }
            }
            if (tC) {
                lanes.add("T-C");
                cmds.add(
                        "node ./scripts/run-gradle.mjs :voxelc-adapter:runClientSyncVal \"-Dvoxelc.automation=true\"");
            }
            if (tP) {
                lanes.add("T-P");
                cmds.add("npm run debug:cli -- e2a-live --mode warm --nonce <uuid>");
            }
        }
        return new PlanResult(
                rawPaths.size(),
                unknownArea,
                profile,
                List.copyOf(domains),
                e2aRunProfile,
                playtestAxes,
                tA,
                tB,
                tC,
                tP,
                List.copyOf(lanes),
                List.copyOf(cmds));
    }

    /** Normalizes CLI {@code --profile} input to canonical uppercase profile name. */
    public static String normalizeProfile(String raw) {
        if (raw == null || raw.isBlank()) {
            return DOMAIN_FULL;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT).replace('-', '_')) {
            case "full", "all" -> DOMAIN_FULL;
            case "shader", "shader_optics", "optics" -> DOMAIN_SHADER_OPTICS;
            case "stream1", "stream1_entity", "entity", "texture" -> DOMAIN_STREAM1_ENTITY;
            case "lod", "lod_streaming", "streaming" -> DOMAIN_LOD_STREAMING;
            case "sync", "sync_graph", "graph" -> DOMAIN_SYNC_GRAPH;
            default ->
                    throw new IllegalArgumentException(
                            "Unknown --profile '"
                                    + raw
                                    + "' (expected full|shader_optics|stream1_entity|lod_streaming|sync_graph)");
        };
    }

    /**
     * Mechanically checks whether a Lane-2 verdict {@code verdictProfile} covers every Lane-2
     * domain required by the git diff (fail-closed on unknown profile or uncovered domain).
     */
    public static boolean doesProfileCoverDomains(
            String verdictProfile, List<String> requiredDomains) {
        if (verdictProfile == null || verdictProfile.isBlank()) {
            return false;
        }
        String norm;
        try {
            norm = normalizeProfile(verdictProfile);
        } catch (IllegalArgumentException _) {
            return false;
        }
        if (DOMAIN_FULL.equals(norm)) {
            return true;
        }
        if (requiredDomains == null || requiredDomains.isEmpty()) {
            return false;
        }
        for (String req : requiredDomains) {
            if (req == null || req.isBlank()) {
                continue;
            }
            String r = req.trim().toUpperCase(Locale.ROOT);
            if (DOMAIN_OFFLINE.equals(r) || DOMAIN_PERF_HOTPATH.equals(r)) {
                continue;
            }
            if (DOMAIN_FULL.equals(r) || !norm.equals(r)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes deterministic structured cross-lane / full-matrix escalation advice for a Lane-2
     * verdict.
     */
    public static String computeEscalationJson(
            String profile,
            boolean passed,
            int vvlErrors,
            int maxHotVgpr,
            long localMemBytes,
            boolean escalatedInPlace) {
        if (vvlErrors > 0) {
            return escalationObject(
                    true,
                    DOMAIN_SYNC_GRAPH,
                    "vvl_errors_detected",
                    "node ./scripts/run-gradle.mjs :voxelc-adapter:runClientSyncVal \"-Dvoxelc.automation=true\"");
        }
        if (maxHotVgpr > E2aGateThresholds.MAX_HOT_VGPR
                || localMemBytes > E2aGateThresholds.MAX_LOCAL_MEM_BYTES) {
            return escalationObject(
                    true,
                    DOMAIN_PERF_HOTPATH,
                    "isa_budget_exceeded",
                    "npm run debug:cli -- e2a-live --mode warm");
        }
        String normProfile =
                (profile == null || profile.isBlank())
                        ? DOMAIN_FULL
                        : profile.trim().toUpperCase(Locale.ROOT);
        if (!passed && !DOMAIN_FULL.equals(normProfile) && !escalatedInPlace) {
            return escalationObject(
                    true,
                    DOMAIN_FULL,
                    "scoped_lane2_failure",
                    "npm run debug:cli -- e2a-run --profile full");
        }
        return escalationObject(false, "", "", "");
    }

    private static String escalationObject(
            boolean required, String targetDomain, String reason, String recommendedCommand) {
        return "{\"required\":"
                + required
                + ",\"targetDomain\":"
                + VoxelCDebugCli.quote(targetDomain)
                + ",\"reason\":"
                + VoxelCDebugCli.quote(reason)
                + ",\"recommendedCommand\":"
                + VoxelCDebugCli.quote(recommendedCommand)
                + "}";
    }

    private static String resolvePrimaryProfile(Set<String> domains) {
        if (domains.contains(DOMAIN_FULL)) {
            return DOMAIN_FULL;
        }
        List<String> lane2 = new ArrayList<>();
        for (String d : domains) {
            if (!DOMAIN_OFFLINE.equals(d) && !DOMAIN_PERF_HOTPATH.equals(d)) {
                lane2.add(d);
            }
        }
        if (lane2.isEmpty()) {
            return domains.contains(DOMAIN_PERF_HOTPATH) ? DOMAIN_PERF_HOTPATH : DOMAIN_OFFLINE;
        }
        return lane2.size() == 1 ? lane2.getFirst() : DOMAIN_FULL;
    }

    private static String toCliProfile(String profile) {
        return switch (profile) {
            case DOMAIN_SHADER_OPTICS -> "shader_optics";
            case DOMAIN_STREAM1_ENTITY -> "stream1_entity";
            case DOMAIN_LOD_STREAMING -> "lod_streaming";
            case DOMAIN_SYNC_GRAPH -> "sync_graph";
            default -> "full";
        };
    }

    private static List<String> resolvePlaytestAxes(String profile, boolean laneTb) {
        if (!laneTb || DOMAIN_OFFLINE.equals(profile)) {
            return List.of();
        }
        return switch (profile) {
            case DOMAIN_SHADER_OPTICS -> List.of("vanilla_compare", "dynamic_transition");
            case DOMAIN_STREAM1_ENTITY -> List.of("vanilla_compare", "dynamic_transition");
            case DOMAIN_SYNC_GRAPH -> List.of("dynamic_transition", "adversarial_motion");
            default ->
                    List.of(
                            "freecam_explore",
                            "vanilla_compare",
                            "dynamic_transition",
                            "adversarial_motion");
        };
    }

    private static int countDistinctLane2Domains(Set<String> domains) {
        int count = 0;
        for (String d : domains) {
            if (DOMAIN_SHADER_OPTICS.equals(d)
                    || DOMAIN_STREAM1_ENTITY.equals(d)
                    || DOMAIN_LOD_STREAMING.equals(d)
                    || DOMAIN_SYNC_GRAPH.equals(d)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isOfflineOnlyPath(String n) {
        return n.contains("/src/test/")
                || n.contains("/src/testFixtures/")
                || n.endsWith(".md")
                || n.startsWith("kratos/")
                || n.startsWith(".agents/")
                || n.startsWith(".github/")
                || n.startsWith("scripts/")
                || OFFLINE_ROOT_FILES.contains(n);
    }

    private static boolean isRootBuildOrUnknownFile(String n) {
        if (n.indexOf('/') < 0) {
            return !OFFLINE_ROOT_FILES.contains(n);
        }
        return n.endsWith("/build.gradle")
                || n.endsWith("/build.gradle.kts")
                || n.endsWith("/settings.gradle")
                || n.endsWith("/settings.gradle.kts")
                || n.endsWith("/gradle.properties");
    }

    private static String normalizeRelPath(String rawPath) {
        String n = rawPath.replace('\\', '/').trim();
        while (n.startsWith("./")) {
            n = n.substring(2);
        }
        while (n.startsWith("/")) {
            n = n.substring(1);
        }
        return n;
    }

    private static boolean isUnknownTopLevelArea(String normalizedPath) {
        if (normalizedPath.equals("..")
                || normalizedPath.startsWith("../")
                || normalizedPath.endsWith("/..")
                || normalizedPath.contains("/../")) {
            return true;
        }
        int slashIdx = normalizedPath.indexOf('/');
        if (slashIdx < 0) {
            return false;
        }
        String topDir = normalizedPath.substring(0, slashIdx);
        if (".agents".equals(topDir) || ".github".equals(topDir)) {
            return false;
        }
        return !KNOWN_TOP_DIRS.contains(topDir);
    }

    private static boolean containsAny(String value, List<String> needles) {
        for (String needle : needles) {
            if (value.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsWithAny(String value, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (value.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
