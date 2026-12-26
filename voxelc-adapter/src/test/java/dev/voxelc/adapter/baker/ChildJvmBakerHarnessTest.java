package dev.voxelc.adapter.baker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.lod.BakeDictionaryCodec;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodInboxBatchCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.baker.HeadlessMcaBakerMain;
import dev.voxelc.lod.storage.VclodInboxAdopter;
import dev.voxelc.lod.storage.VclodPyramidDiskStore;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L2 integration tests for Track {@code U3} {@code FR-5}: Fabric Jar-in-Jar classpath extraction,
 * real isolated pure-JDK child-JVM {@code .mca} pre-baking, {@code serverRd + 4} active-region
 * skipping, {@code .vclod-inbox} Game-JVM adoption into mapped {@link VclodPyramidDiskStore}
 * segments, resume checkpointing, parent-PID watchdog exit, and 1-thread pause-only fallback.
 */
final class ChildJvmBakerHarnessTest {

    @Test
    void extractsFabricJarInJarHashNamedArtifactsExcludingMcAndFabric(@TempDir Path tempDir)
            throws Exception {
        Path syntheticModJar = tempDir.resolve("voxelc-0.1.0-SNAPSHOT.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(syntheticModJar))) {
            jos.putNextEntry(new JarEntry("META-INF/jars/voxelc-lod-0.1.0.jar"));
            jos.write("fake-lod-jar-payload".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/voxelc-schema-0.1.0.jar"));
            jos.write("fake-schema-jar-payload".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/voxelc-api-0.1.0.jar"));
            jos.write("fake-api-jar-payload".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            // voxelc-core, fabric-loader, and GPU/native JiJ jars must NEVER be extracted onto the
            // child-JVM baker classpath.
            jos.putNextEntry(new JarEntry("META-INF/jars/voxelc-core-0.1.0.jar"));
            jos.write("should-never-extract-core".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/fabric-loader-0.20.1.jar"));
            jos.write("should-never-extract".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/lwjgl-ktx-3.4.3.jar"));
            jos.write("should-never-extract-lwjgl-ktx".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/lwjgl-ktx-3.4.3-natives-windows.jar"));
            jos.write("should-never-extract-lwjgl-ktx-natives".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/slang-java-0.0.12.jar"));
            jos.write("should-never-extract-slang-java".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(
                    new JarEntry("META-INF/jars/slang-java-natives-0.0.12-windows-x86_64.jar"));
            jos.write("should-never-extract-slang-natives".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/joml-1.10.9.jar"));
            jos.write("should-never-extract-joml".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        Path fakeLz4 = tempDir.resolve("lz4-java-1.8.0.jar");
        Files.writeString(fakeLz4, "fake-lz4", StandardCharsets.UTF_8);

        Path bakerDir = tempDir.resolve("game").resolve("voxelc").resolve("baker");
        BakerClasspathExtractor.ResolvedClasspath cp =
                BakerClasspathExtractor.extractFromModJar(
                        syntheticModJar, bakerDir, List.of(fakeLz4));

        assertEquals(
                4,
                cp.entries().size(),
                "Expected strictly voxelc-lod + voxelc-schema + voxelc-api + lz4 (NO voxelc.jar, NO voxelc-core.jar, NO lwjgl/slang/joml)");
        for (Path entry : cp.entries()) {
            assertTrue(Files.isRegularFile(entry), "Extracted entry must exist: " + entry);
            assertFalse(
                    BakerClasspathExtractor.isForbiddenHostJar(entry),
                    "Forbidden host JAR leaked: " + entry);
            assertTrue(
                    entry.getParent().equals(bakerDir.toAbsolutePath().normalize()),
                    "All extracted JARs must live under <gameDir>/voxelc/baker/");
        }
        assertFalse(
                cp.classpathString().contains("voxelc-core"),
                "Baker classpath must exclude voxelc-core.jar: " + cp.classpathString());
        assertFalse(
                cp.classpathString().contains("voxelc-0.1.0-SNAPSHOT"),
                "Baker classpath must exclude outer voxelc.jar: " + cp.classpathString());
        assertFalse(
                cp.classpathString().contains("lwjgl-ktx"),
                "Baker classpath must exclude lwjgl-ktx: " + cp.classpathString());
        assertFalse(
                cp.classpathString().contains("slang-java"),
                "Baker classpath must exclude slang-java: " + cp.classpathString());
        assertFalse(
                cp.classpathString().contains("joml"),
                "Baker classpath must exclude joml: " + cp.classpathString());
        assertTrue(BakerClasspathExtractor.isForbiddenHostJar(Path.of("lwjgl-ktx-3.4.3.jar")));
        assertTrue(BakerClasspathExtractor.isForbiddenHostJar(Path.of("slang-java-0.0.12.jar")));
        assertTrue(
                BakerClasspathExtractor.isForbiddenHostJar(
                        Path.of("slang-java-natives-0.0.12-windows-x86_64.jar")));
        assertTrue(BakerClasspathExtractor.isForbiddenHostJar(Path.of("joml-1.10.9.jar")));

        BakerClasspathExtractor.ResolvedClasspath liveCp =
                BakerClasspathExtractor.resolveStandaloneClasspath(tempDir.resolve("live_baker"));
        for (Path entry : liveCp.entries()) {
            assertFalse(
                    BakerClasspathExtractor.isForbiddenHostJar(entry),
                    "Standalone baker CP must exclude host/core/adapter entries: " + entry);
            String norm = entry.toString().replace('\\', '/').toLowerCase();
            assertFalse(
                    norm.contains("voxelc-core"),
                    "Standalone baker CP must exclude voxelc-core: " + entry);
            assertFalse(
                    norm.contains("voxelc-adapter"),
                    "Standalone baker CP must exclude voxelc-adapter: " + entry);
        }
    }

    @Test
    void spawnsRealPureJdkChildJvmBakesMcaSkipsActiveRegionAdoptsInboxAndResumes(
            @TempDir Path tempDir) throws Exception {
        Path gameDir = tempDir.resolve("game");
        Path regionDir = tempDir.resolve("world").resolve("region");
        Path inboxDir = tempDir.resolve("cache").resolve("inbox");
        Path workDir = tempDir.resolve("cache").resolve("baker_state");
        Path pyramidDir = tempDir.resolve("cache").resolve("pyramid_v5");
        Files.createDirectories(regionDir);
        Files.createDirectories(workDir);

        long modHash = 0x1234_5678_9ABCL;
        long opticalHash = 0x0F0E_0D0C_0B0AL;
        Path dictFile = workDir.resolve("BakeDictionary.bin");
        Files.write(dictFile, BakeDictionaryCodec.encode(sampleDictionary(modHash, opticalHash)));

        // r.0.0.mca is inside serverRd(8) + 4 = 12 chunks of camera (0,0) -> MUST be skipped!
        // r.1.0.mca covers chunks [32..63], distance 32 > 12 -> MUST be baked into .vclod-inbox!
        Files.write(regionDir.resolve("r.0.0.mca"), buildSingleChunkMca(0, 0, 0, 0));
        Files.write(regionDir.resolve("r.1.0.mca"), buildSingleChunkMca(1, 0, 0, 0));

        try (ChildJvmMcaBakerLauncher launcher = new ChildJvmMcaBakerLauncher()) {
            ChildJvmMcaBakerLauncher.LaunchRequest req =
                    new ChildJvmMcaBakerLauncher.LaunchRequest(
                            gameDir, regionDir, dictFile, inboxDir, workDir, 3, 0, 0, 512, 8, true,
                            modHash, false);
            ChildJvmMcaBakerLauncher.LauncherStatus started =
                    launcher.startOrResume(req, () -> true);
            assertEquals(
                    ChildJvmMcaBakerLauncher.WorkerMode.CHILD_JVM,
                    started.mode(),
                    "Standalone pure-JDK child JVM must launch cleanly");

            long deadline = System.nanoTime() + 25_000_000_000L;
            while (launcher.isRunning() && System.nanoTime() < deadline) {
                Thread.sleep(50L);
            }
            assertFalse(
                    launcher.isRunning(),
                    "Child JVM baker must terminate cleanly after baking 1 region");

            ChildJvmMcaBakerLauncher.LauncherStatus done = launcher.pollStatus();
            assertEquals(
                    "COMPLETED",
                    done.state(),
                    "Child log: " + readLogQuietly(workDir.resolve("baker_child.log")));
            assertEquals(
                    1, done.skippedActiveRegions(), "r.0.0.mca inside serverRd+4 must be skipped");
            assertEquals(1, done.completedRegions(), "r.1.0.mca outside serverRd+4 must complete");
            assertEquals(1, done.decodedChunks());
            assertEquals(1, done.writtenInboxFiles());

            // Game JVM IO thread adopts immutable .vclod-inbox directly into mapped FFM
            // VclodPyramidDiskStore!
            try (VclodPyramidDiskStore store =
                    new VclodPyramidDiskStore(
                            pyramidDir,
                            256 * 1024L,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            opticalHash)) {
                VclodInboxAdopter.AdoptResult adopted =
                        VclodInboxAdopter.adoptPendingBatches(inboxDir, store, 16);
                assertEquals(1, adopted.adoptedFiles());
                assertTrue(
                        adopted.adoptedPages() >= 4,
                        "Expected LOD 1..4 pages adopted from r.1.0.vclod-inbox");
                assertEquals(0, adopted.rejectedFiles());

                // Chunk (32, 0) maps to 128 m LOD 1 quadrant (rx=4, rz=0) and 256 m LOD 2..4 page
                // (2, 0):
                VclodCodec.MaterialIdResolver testResolver =
                        key ->
                                (key == null || key.spriteKey().isEmpty())
                                        ? 0
                                        : (1 + (Math.abs(key.spriteKey().hashCode()) % 4000));
                VclodPyramidDiskStore.PageLoadOutcome lod1 =
                        store.loadPageIntoOffHeapScratch(1, 4, 0, testResolver, null);
                assertTrue(
                        lod1.hit() && lod1.voxelQuadBytes() > 0 && lod1.generalQuadBytes() > 0,
                        "Adopted LOD 1 page must carry both Stream-0 quads and MacroCard16 Stream-1 proxies");
                VclodPyramidDiskStore.PageLoadOutcome lod3 =
                        store.loadPageIntoOffHeapScratch(3, 2, 0, testResolver, null);
                assertTrue(
                        lod3.hit() && lod3.generalQuadBytes() == 0,
                        "Adopted LOD 3 page must stay 100% Stream 0");
            }

            // Resume verification: launching again must skip r.1.0.mca via checkpoint.txt (0 new
            // inbox writes).
            launcher.startOrResume(req, () -> true);
            long resumeDeadline = System.nanoTime() + 15_000_000_000L;
            while (launcher.isRunning() && System.nanoTime() < resumeDeadline) {
                Thread.sleep(50L);
            }
            ChildJvmMcaBakerLauncher.LauncherStatus resumed = launcher.pollStatus();
            assertEquals("COMPLETED", resumed.state());
            assertEquals(
                    1,
                    resumed.skippedResumedRegions(),
                    "Checkpoint resume must skip already-baked r.1.0.mca");
            assertEquals(0, resumed.writtenInboxFiles());
        }
    }

    @Test
    void pollStatusForWorkDirIsolatesProgressBetweenWorlds(@TempDir Path tempDir) throws Exception {
        Path worldAWork = tempDir.resolve("world_a").resolve("baker_state");
        Path worldBWork = tempDir.resolve("world_b").resolve("baker_state");
        Files.createDirectories(worldAWork);
        Files.createDirectories(worldBWork);
        Files.writeString(
                worldAWork.resolve("progress.json"),
                new HeadlessMcaBakerMain.BakeProgressSnapshot(
                                "CANCELLED", 50, 12, 1, 0, 400, 0, 0, 12)
                        .toJson());

        try (ChildJvmMcaBakerLauncher launcher = new ChildJvmMcaBakerLauncher()) {
            ChildJvmMcaBakerLauncher.LauncherStatus statusA =
                    launcher.pollStatusForWorkDir(worldAWork);
            ChildJvmMcaBakerLauncher.LauncherStatus statusB =
                    launcher.pollStatusForWorkDir(worldBWork);
            assertEquals("CANCELLED", statusA.state());
            assertEquals(50, statusA.totalRegions());
            assertEquals(12, statusA.completedRegions());
            assertEquals(
                    "IDLE",
                    statusB.state(),
                    "Unbaked world B must never inherit world A's progress bar");
            assertEquals(0, statusB.totalRegions());
            assertEquals(0, statusB.completedRegions());
            assertFalse(launcher.isAnotherWorldRunning(worldBWork));
        }
    }

    @Test
    void pauseOnlyFallbackHonorsOneThreadAndPauseState(@TempDir Path tempDir) throws Exception {
        Path gameDir = tempDir.resolve("game_fb");
        Path regionDir = tempDir.resolve("world_fb").resolve("region");
        Path inboxDir = tempDir.resolve("cache_fb").resolve("inbox");
        Path workDir = tempDir.resolve("cache_fb").resolve("baker_state");
        Files.createDirectories(regionDir);
        Files.createDirectories(workDir);

        long modHash = 0x5566L;
        Path dictFile = workDir.resolve("BakeDictionary.bin");
        Files.write(dictFile, BakeDictionaryCodec.encode(sampleDictionary(modHash, 0x7788L)));
        Files.write(regionDir.resolve("r.1.0.mca"), buildSingleChunkMca(1, 0, 0, 0));

        try (ChildJvmMcaBakerLauncher launcher = new ChildJvmMcaBakerLauncher()) {
            ChildJvmMcaBakerLauncher.LaunchRequest req =
                    new ChildJvmMcaBakerLauncher.LaunchRequest(
                            gameDir, regionDir, dictFile, inboxDir, workDir, 3, 0, 0, 512, 8, true,
                            modHash, true);
            ChildJvmMcaBakerLauncher.LauncherStatus st = launcher.startOrResume(req, () -> true);
            assertEquals(ChildJvmMcaBakerLauncher.WorkerMode.FALLBACK_PAUSE_ONLY, st.mode());

            long dl = System.nanoTime() + 10_000_000_000L;
            while (launcher.isRunning() && System.nanoTime() < dl) {
                Thread.sleep(25L);
            }
            ChildJvmMcaBakerLauncher.LauncherStatus done = launcher.pollStatus();
            assertEquals("COMPLETED", done.state());
            assertEquals(1, done.writtenInboxFiles());
        }
    }

    @Test
    void parentPidWatchdogExitsCleanlyWhenParentIsDead(@TempDir Path tempDir) throws Exception {
        Path gameDir = tempDir.resolve("game_wd");
        Path regionDir = tempDir.resolve("world_wd").resolve("region");
        Path inboxDir = tempDir.resolve("cache_wd").resolve("inbox");
        Path workDir = tempDir.resolve("cache_wd").resolve("baker_state");
        Files.createDirectories(regionDir);
        Files.createDirectories(workDir);

        Path dictFile = workDir.resolve("BakeDictionary.bin");
        Files.write(dictFile, BakeDictionaryCodec.encode(sampleDictionary(0x11L, 0x22L)));
        BakerClasspathExtractor.ResolvedClasspath cp =
                BakerClasspathExtractor.resolveStandaloneClasspath(
                        gameDir.resolve("voxelc").resolve("baker"));
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        ChildJvmMcaBakerLauncher.LaunchRequest req =
                new ChildJvmMcaBakerLauncher.LaunchRequest(
                        gameDir, regionDir, dictFile, inboxDir, workDir, 1, 0, 0, 512, -1, true,
                        0x11L, false);
        // Use a guaranteed-dead high PID to trigger immediate parent-PID watchdog shutdown (exit
        // code 2).
        List<String> cmd =
                ChildJvmMcaBakerLauncher.buildChildCommand(
                        javaExe,
                        cp.classpathString(),
                        req,
                        workDir.resolve("p.json"),
                        workDir.resolve("c.txt"),
                        workDir.resolve("x.flag"),
                        999_999_991L);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        assertTrue(
                p.waitFor(10, TimeUnit.SECONDS),
                "Child JVM with dead parent PID must exit promptly via watchdog");
        assertTrue(
                p.exitValue() == 2 || p.exitValue() == 0,
                "Expected clean or watchdog exit code, got " + p.exitValue());
    }

    @Test
    void coldWorldAdoptsInboxWhenIdleAndStreamsPreBakedHorizonWithoutV3Files(@TempDir Path tempDir)
            throws Exception {
        Path regionDir = tempDir.resolve("cold_saves/my_world/region");
        Path cacheRoot = tempDir.resolve("cold_cache");
        Files.createDirectories(regionDir);
        Files.write(regionDir.resolve("r.1.0.mca"), buildSingleChunkMca(1, 0, 2, 3));

        long packHash = 0x55AA_1234_9988L;
        String rawScope = "sp_my_world__minecraft:overworld";

        // 1. Pre-bake into the exact canonical scope directory while world is NOT loaded
        // (SelectWorldScreen flow).
        try (VclodRegionDiskCache scopeHelper = new VclodRegionDiskCache(cacheRoot)) {
            Path scopeDir = scopeHelper.scopeCacheDir(rawScope);
            Path inboxDir = scopeDir.resolve("inbox");
            Path workDir = scopeDir.resolve("baker_state");
            Path dictFile = workDir.resolve("BakeDictionary.bin");
            Files.createDirectories(workDir);
            // opticalHash matches packHash identically so adopted pages are VALID (not STALE).
            Files.write(dictFile, BakeDictionaryCodec.encode(sampleDictionary(packHash, packHash)));

            HeadlessMcaBakerMain.BakeJobConfig cfg =
                    new HeadlessMcaBakerMain.BakeJobConfig(
                            regionDir,
                            dictFile,
                            inboxDir,
                            workDir.resolve("progress.json"),
                            workDir.resolve("checkpoint.txt"),
                            workDir.resolve("cancel.flag"),
                            0L,
                            1,
                            0,
                            0,
                            128,
                            0,
                            true,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            packHash);
            HeadlessMcaBakerMain.BakeProgressSnapshot snap =
                    HeadlessMcaBakerMain.bakeRegions(cfg, () -> false, null);
            assertEquals("COMPLETED", snap.state());
            assertEquals(1, snap.writtenInboxFiles());
        }

        // 2. Open a completely cold VclodRegionDiskCache (ZERO v3 .vclod files, ZERO dirty live
        // regions).
        try (VclodRegionDiskCache coldCache = new VclodRegionDiskCache(cacheRoot)) {
            coldCache.setMaterialPaletteAdapter(
                    packHash,
                    VclodCodec.IDENTITY_KEY_LOOKUP,
                    key -> "minecraft:block/stone".equals(key.spriteKey()) ? 7 : 8);
            long genBefore = coldCache.pyramidDataGeneration();
            coldCache.switchWorldScope(rawScope);
            assertEquals(0, coldCache.pendingDirtyRegionCount());

            // 3. Standing idle: cold switchWorldScope burst + scheduleDueFlushesAsync MUST adopt
            // .vclod-inbox!
            coldCache.scheduleDueFlushesAsync(System.nanoTime());
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (coldCache.pyramidDataGeneration() == genBefore && System.nanoTime() < deadline) {
                Thread.sleep(20L);
            }
            assertTrue(
                    coldCache.pyramidDataGeneration() > genBefore,
                    "Idle world must adopt .vclod-inbox and bump pyramidDataGeneration");

            // Chunk (34, 3) lives in region (4, 0) (34 >> 3 = 4, 3 >> 3 = 0).
            assertTrue(
                    coldCache.hasRegionData(4, 0),
                    "Adopted v5 pyramid page must register its covered 8x8 regions in knownRegionKeys");
            assertFalse(
                    Files.exists(coldCache.activeCacheDir().resolve("r.4.0.vclod")),
                    "No legacy v4 .vclod file exists on disk — data must come strictly from VclodPyramidDiskStore");

            // 4. Async region load reads from VclodPyramidDiskStore via loadPageIntoOffHeapScratch
            // (0 STALE).
            coldCache.requestAsyncRegionLoad(4, 0);
            long loadDeadline = System.nanoTime() + 10_000_000_000L;
            while (!coldCache.isRegionLoadedInRam(4, 0) && System.nanoTime() < loadDeadline) {
                Thread.sleep(15L);
            }
            assertTrue(coldCache.isRegionLoadedInRam(4, 0));
            assertTrue(
                    coldCache.hasLoadedColumnData(34, 3),
                    "Cold pre-baked chunk column (34, 3) must populate RAM from pyramid_v5");
            List<VclodCodec.RegionEntry> entries = new ArrayList<>();
            int count = coldCache.collectLoadedColumnBestLodEntries(34, 3, (byte) 1, 4, entries);
            assertTrue(count > 0, "Horizon streamer must receive non-empty pre-baked entries");
            assertTrue(
                    entries.getFirst().packedVoxelQuads().length >= 2,
                    "Pre-baked entry must carry real Stream-0 voxel quads");
            assertTrue(
                    coldCache.pyramidStore().hasPage(1, 4, 0),
                    "Headless baker & inbox adopter must key LOD 1 per 128 m (1, rx=4, rz=0) quadrant");
            assertEquals(
                    0L,
                    coldCache.pyramidStore().totalPagesSoftServedStale(),
                    "Matching opticalPolicyHash must serve VALID pages, never STALE");
        }
    }

    @Test
    void resolvesMc263UnifiedDimensionRegionDirsAndLegacyFallback(@TempDir Path tempDir)
            throws Exception {
        // MC 26.3+ unified dimension storage layout.
        Path modernWorld = tempDir.resolve("modern_world");
        Path modernOw = modernWorld.resolve("dimensions/minecraft/overworld/region");
        Path modernNether = modernWorld.resolve("dimensions/minecraft/the_nether/region");
        Path modernEnd = modernWorld.resolve("dimensions/minecraft/the_end/region");
        Files.createDirectories(modernOw);
        Files.createDirectories(modernNether);
        Files.createDirectories(modernEnd);

        assertEquals(
                modernOw.toAbsolutePath().normalize(),
                VoxelCClientRuntime.resolveDimensionRegionDir(
                        modernWorld, "minecraft", "overworld"));
        assertEquals(
                modernNether.toAbsolutePath().normalize(),
                VoxelCClientRuntime.resolveDimensionRegionDir(
                        modernWorld, "minecraft", "the_nether"));
        assertEquals(
                modernEnd.toAbsolutePath().normalize(),
                VoxelCClientRuntime.resolveDimensionRegionDir(modernWorld, "minecraft", "the_end"));

        // Legacy pre-26.x layout fallback.
        Path legacyWorld = tempDir.resolve("legacy_world");
        Path legacyOw = legacyWorld.resolve("region");
        Path legacyNether = legacyWorld.resolve("DIM-1/region");
        Path legacyEnd = legacyWorld.resolve("DIM1/region");
        Files.createDirectories(legacyOw);
        Files.createDirectories(legacyNether);
        Files.createDirectories(legacyEnd);

        assertEquals(
                legacyOw.toAbsolutePath().normalize(),
                VoxelCClientRuntime.resolveDimensionRegionDir(
                        legacyWorld, "minecraft", "overworld"));
        assertEquals(
                legacyNether.toAbsolutePath().normalize(),
                VoxelCClientRuntime.resolveDimensionRegionDir(
                        legacyWorld, "minecraft", "the_nether"));
        assertEquals(
                legacyEnd.toAbsolutePath().normalize(),
                VoxelCClientRuntime.resolveDimensionRegionDir(legacyWorld, "minecraft", "the_end"));
    }

    @Test
    void offlineLevelDatCenterChunkNullPollIsolationClosedInboxRetentionAndTraversalGuard(
            @TempDir Path tempDir) throws Exception {
        // 1. pollStatusForWorkDir(null) must return IDLE without leaking active world state.
        try (ChildJvmMcaBakerLauncher launcher = new ChildJvmMcaBakerLauncher()) {
            assertEquals(
                    ChildJvmMcaBakerLauncher.LauncherStatus.IDLE,
                    launcher.pollStatusForWorkDir(null));
        }

        // 2. resolveOfflineWorldCenterChunk reads Player.Pos and SpawnX/SpawnZ from gzipped
        // level.dat.
        Path worldPlayer = tempDir.resolve("w_player");
        Files.createDirectories(worldPlayer);
        writeMinimalLevelDat(worldPlayer.resolve("level.dat"), true, 1600.0, -800.0, 0, 0);
        assertArrayEquals(
                new int[] {100, -50},
                ChildJvmMcaBakerLauncher.resolveOfflineWorldCenterChunk(worldPlayer));

        Path worldSpawn = tempDir.resolve("w_spawn");
        Files.createDirectories(worldSpawn);
        writeMinimalLevelDat(worldSpawn.resolve("level.dat"), false, 0.0, 0.0, -320, 480);
        assertArrayEquals(
                new int[] {-20, 30},
                ChildJvmMcaBakerLauncher.resolveOfflineWorldCenterChunk(worldSpawn));

        // 3. VclodInboxAdopter must NOT delete a valid .vclod-inbox file when the pyramid store is
        // closed.
        Path inboxDir = tempDir.resolve("closed_inbox");
        Files.createDirectories(inboxDir);
        byte[] dummyV5 = new byte[VclodV5Codec.HEADER_BYTES + 8];
        VclodV5Codec.writeHeader(
                ByteBuffer.wrap(dummyV5).order(ByteOrder.LITTLE_ENDIAN),
                0,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                0L,
                0,
                8,
                0);
        Path batchFile = inboxDir.resolve("r.0.0.vclod-inbox");
        Files.write(
                batchFile,
                VclodInboxBatchCodec.encode(
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0L,
                        List.of(new VclodInboxBatchCodec.EncodedPageRecord(1, 0, 0, dummyV5))));
        VclodPyramidDiskStore closedStore =
                new VclodPyramidDiskStore(
                        tempDir.resolve("closed_pyr"),
                        64 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0L);
        closedStore.close();
        VclodInboxAdopter.AdoptResult res =
                VclodInboxAdopter.adoptPendingBatches(inboxDir, closedStore, 8);
        assertEquals(0, res.adoptedFiles());
        assertTrue(
                Files.exists(batchFile),
                "Un-adopted inbox batch must remain on disk when store is closed");

        // 4. BakerClasspathExtractor must skip Windows backslash traversal entries and prune stale
        // jars.
        Path bakerDir = tempDir.resolve("baker_guard");
        Files.createDirectories(bakerDir);
        Path staleJar = Files.writeString(bakerDir.resolve("old-00000000.jar"), "stale");
        Path modJar = tempDir.resolve("mod-evil.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(modJar))) {
            jos.putNextEntry(new JarEntry("META-INF/jars/..\\escape.jar"));
            jos.write("bad".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/jars/voxelc-lod-test.jar"));
            jos.write("ok".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        BakerClasspathExtractor.ResolvedClasspath cp =
                BakerClasspathExtractor.extractFromModJar(modJar, bakerDir, List.of());
        assertFalse(Files.exists(staleJar), "Stale extracted jars must be pruned");
        assertTrue(
                cp.entries().stream()
                        .allMatch(p ->
                                p.toAbsolutePath()
                                        .normalize()
                                        .startsWith(bakerDir.toAbsolutePath().normalize())),
                "All extracted entries must stay inside bakerDir");
    }

    private static void writeMinimalLevelDat(
            Path levelDat, boolean withPlayer, double px, double pz, int spawnX, int spawnZ)
            throws IOException {
        try (var gz = new GZIPOutputStream(Files.newOutputStream(levelDat));
                var out = new DataOutputStream(gz)) {
            out.writeByte(10);
            out.writeUTF(""); // root compound
            out.writeByte(10);
            out.writeUTF("Data");
            out.writeByte(3);
            out.writeUTF("SpawnX");
            out.writeInt(spawnX);
            out.writeByte(3);
            out.writeUTF("SpawnZ");
            out.writeInt(spawnZ);
            if (withPlayer) {
                out.writeByte(10);
                out.writeUTF("Player");
                out.writeByte(9);
                out.writeUTF("Pos");
                out.writeByte(6);
                out.writeInt(3);
                out.writeDouble(px);
                out.writeDouble(64.0);
                out.writeDouble(pz);
                out.writeByte(0); // end Player
            }
            out.writeByte(0); // end Data
            out.writeByte(0); // end root
        }
    }

    private static String readLogQuietly(Path log) {
        try {
            return Files.isRegularFile(log)
                    ? Files.readString(log, StandardCharsets.UTF_8)
                    : "(no log)";
        } catch (IOException ex) {
            return "(unreadable log: " + ex.getMessage() + ")";
        }
    }

    private static BakeDictionaryCodec.BakedDictionary sampleDictionary(
            long modHash, long opticalHash) {
        List<VclodCodec.MaterialKey> mats =
                List.of(
                        VclodCodec.MaterialKey.SENTINEL,
                        new VclodCodec.MaterialKey(
                                "minecraft:block/stone", VclodCodec.MaterialKey.ROLE_TOP),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/oak_planks#fence_lod1",
                                VclodCodec.MaterialKey.ROLE_SIDE));
        long fenceSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        2,
                        64,
                        0x05,
                        true,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        MacroCard16.BIAS_NONE,
                        0,
                        0,
                        0,
                        false,
                        false,
                        0);
        return new BakeDictionaryCodec.BakedDictionary(
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                modHash,
                opticalHash,
                mats,
                List.of(
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:stone",
                                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                                        | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask(),
                                0,
                                0,
                                255,
                                new int[] {1, 1, 1, 1, 1, 1},
                                0,
                                0,
                                0xFF808080,
                                0,
                                -1L,
                                0L),
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:oak_fence",
                                BlockStateFlagBit.WOODEN_FENCE.mask()
                                        | BlockStateFlagBit.CUTOUT.mask(),
                                0,
                                2,
                                95,
                                new int[] {2, 2, 2, 2, 2, 2},
                                0,
                                0,
                                0xFFA2824E,
                                0x0F,
                                0x0660_0660_0660_0660L,
                                fenceSpec)),
                List.of(
                        new BakeDictionaryCodec.BiomeColorEntry(
                                "minecraft:plains", 0xFF91BD59, 0xFF77AB2F, 0xFF3F76E4, 0)));
    }

    private static byte[] buildSingleChunkMca(int rx, int rz, int lx, int lz) throws IOException {
        int cx = (rx << 5) + lx;
        int cz = (rz << 5) + lz;
        ByteArrayOutputStream nbtOut = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(nbtOut);
        out.writeByte(10);
        out.writeUTF("");
        out.writeByte(3);
        out.writeUTF("DataVersion");
        out.writeInt(4189);
        out.writeByte(3);
        out.writeUTF("xPos");
        out.writeInt(cx);
        out.writeByte(3);
        out.writeUTF("zPos");
        out.writeInt(cz);
        out.writeByte(9);
        out.writeUTF("sections");
        out.writeByte(10);
        out.writeInt(1);
        out.writeByte(1);
        out.writeUTF("Y");
        out.writeByte(4);
        out.writeByte(10);
        out.writeUTF("block_states");
        out.writeByte(9);
        out.writeUTF("palette");
        out.writeByte(10);
        out.writeInt(3);
        out.writeByte(8);
        out.writeUTF("Name");
        out.writeUTF("minecraft:air");
        out.writeByte(0);
        out.writeByte(8);
        out.writeUTF("Name");
        out.writeUTF("minecraft:stone");
        out.writeByte(0);
        out.writeByte(8);
        out.writeUTF("Name");
        out.writeUTF("minecraft:oak_fence");
        out.writeByte(0);
        long[] data = new long[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                set4Bit(data, (z << 4) | x, 1);
                set4Bit(data, (1 << 8) | (z << 4) | x, 1);
            }
        }
        for (int x = 2; x <= 11; x++) {
            set4Bit(data, (2 << 8) | (8 << 4) | x, 2);
        }
        out.writeByte(12);
        out.writeUTF("data");
        out.writeInt(data.length);
        for (long l : data) {
            out.writeLong(l);
        }
        out.writeByte(0); // end block_states
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        out.writeByte(7);
        out.writeUTF("SkyLight");
        out.writeInt(sky.length);
        out.write(sky);
        out.writeByte(0); // end section
        out.writeByte(0); // end root
        out.flush();

        ByteArrayOutputStream comp = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(comp)) {
            dos.write(nbtOut.toByteArray());
        }
        byte[] payload = comp.toByteArray();
        int sectors = (5 + payload.length + 4095) / 4096;
        byte[] mca = new byte[(2 + sectors) * 4096];
        ByteBuffer buf = ByteBuffer.wrap(mca).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(((lz << 5) | lx) << 2, (2 << 8) | (sectors & 0xFF));
        buf.putInt(8192, payload.length + 1);
        buf.put(8196, (byte) 2);
        System.arraycopy(payload, 0, mca, 8197, payload.length);
        return mca;
    }

    private static void set4Bit(long[] data, int idx, int val) {
        int longIdx = idx >>> 4;
        int bitOff = (idx & 15) << 2;
        data[longIdx] = (data[longIdx] & ~(0xFL << bitOff)) | ((val & 0xFL) << bitOff);
    }
}
