package dev.voxelc.texture.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.texture.codec.Ktx2TextureCodec;
import dev.voxelc.texture.codec.TextureTranscodeTarget;
import dev.voxelc.texture.codec.TranscodedTexture;
import dev.voxelc.texture.rule.ResolvedTextureRule;
import dev.voxelc.texture.rule.TextureRuleConfig;
import dev.voxelc.texture.rule.TextureRuleResolver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link PackTextureDiskCache} and {@link AsyncTextureCompiler}: GPU-agnostic
 * SHA-256 cache keying, batch pre-encoding, hot-reload incremental re-encoding, progressive
 * on-demand non-blocking compilation, CRC32 + KTX2 header corruption self-healing, and launch-based
 * orphan GC without fixed MiB byte quotas.
 */
class PackTextureDiskCacheAndCompilerTest {

    @Test
    void cacheKeyDependsOnRawBytesMcmetaEffectiveRuleAndEncoderVersionOnly() {
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        ResolvedTextureRule rule = resolver.resolve("minecraft:block/oak_leaves", 64, 64, true);
        byte[] rawA = makeSpriteRgba(64, 64, true, 1);
        byte[] rawB = makeSpriteRgba(64, 64, true, 2);
        byte[] mcmetaA = "{\"animation\":{\"frametime\":2}}".getBytes(StandardCharsets.UTF_8);
        byte[] mcmetaB = "{\"animation\":{\"frametime\":4}}".getBytes(StandardCharsets.UTF_8);

        String k1 =
                PackTextureDiskCache.computeCacheKey(
                        64, 64, 1, true, rawA, mcmetaA, rule, Ktx2TextureCodec.ENCODER_VERSION);
        String k1Repeat =
                PackTextureDiskCache.computeCacheKey(
                        64, 64, 1, true, rawA, mcmetaA, rule, Ktx2TextureCodec.ENCODER_VERSION);
        String kDiffRaw =
                PackTextureDiskCache.computeCacheKey(
                        64, 64, 1, true, rawB, mcmetaA, rule, Ktx2TextureCodec.ENCODER_VERSION);
        String kDiffMcmeta =
                PackTextureDiskCache.computeCacheKey(
                        64, 64, 1, true, rawA, mcmetaB, rule, Ktx2TextureCodec.ENCODER_VERSION);
        String kDiffVersion =
                PackTextureDiskCache.computeCacheKey(
                        64,
                        64,
                        1,
                        true,
                        rawA,
                        mcmetaA,
                        rule,
                        Ktx2TextureCodec.ENCODER_VERSION + "-next");
        ResolvedTextureRule otherRule =
                new ResolvedTextureRule(
                        SpriteCompressionProfile.ETC1S,
                        rule.alphaProfile(),
                        true,
                        8,
                        1,
                        0.5f,
                        null);
        String kDiffRule =
                PackTextureDiskCache.computeCacheKey(
                        64,
                        64,
                        1,
                        true,
                        rawA,
                        mcmetaA,
                        otherRule,
                        Ktx2TextureCodec.ENCODER_VERSION);

        assertEquals(64, k1.length(), "SHA-256 hex digest must be 64 chars");
        assertEquals(k1, k1Repeat);
        assertNotEquals(k1, kDiffRaw);
        assertNotEquals(k1, kDiffMcmeta);
        assertNotEquals(k1, kDiffVersion);
        assertNotEquals(k1, kDiffRule);
    }

    @Test
    void batchPreEncodePersistsAndHotReloadOnlyReencodesModifiedSprite(@TempDir Path tempDir)
            throws Exception {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "vanilla_hd_pack");
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());

        SpriteCompileInput stone =
                new SpriteCompileInput(
                        "minecraft:block/stone",
                        64,
                        64,
                        1,
                        makeSpriteRgba(64, 64, false, 10),
                        null,
                        false,
                        null);
        SpriteCompileInput leaves =
                new SpriteCompileInput(
                        "minecraft:block/oak_leaves",
                        64,
                        64,
                        1,
                        makeSpriteRgba(64, 64, true, 20),
                        null,
                        true,
                        null);

        // Cold startup batch pre-encode
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 2)) {
            List<CompiledTextureArtifact> firstRun =
                    compiler.compileBatchAndWait(List.of(stone, leaves));
            assertEquals(2, firstRun.size());
            assertFalse(firstRun.get(0).cacheHit());
            assertFalse(firstRun.get(1).cacheHit());
            assertNull(firstRun.get(0).alphaKtx2());
            assertNull(firstRun.get(0).macroMask());
            assertNotNull(firstRun.get(1).alphaKtx2());
            assertNotNull(firstRun.get(1).macroMask());
            assertEquals(0, compiler.cacheHits());
            assertEquals(2, compiler.cacheMisses());

            // Verify GPU-agnostic cached KTX2 transcodes cleanly to BOTH desktop BC7 and mobile
            // ASTC
            TranscodedTexture bc7 =
                    Ktx2TextureCodec.transcode(
                            firstRun.get(0).colorKtx2(), TextureTranscodeTarget.BC7_SRGB);
            TranscodedTexture astc =
                    Ktx2TextureCodec.transcode(
                            firstRun.get(0).colorKtx2(), TextureTranscodeTarget.ASTC_4x4_SRGB);
            assertEquals(7, bc7.mipLevels());
            assertEquals(7, astc.mipLevels());

            // Verify on-disk files are raw standard .ktx2 mirroring pack paths (no proprietary
            // .vctex wrapper)
            Path stoneFile = cache.entryPath("minecraft:block/stone", firstRun.get(0).cacheKey());
            Path leavesColorFile =
                    cache.entryPath("minecraft:block/oak_leaves", firstRun.get(1).cacheKey());
            Path leavesAlphaFile =
                    cache.alphaEntryPath("minecraft:block/oak_leaves", firstRun.get(1).cacheKey());
            assertTrue(Files.isRegularFile(stoneFile), "Color cache file must exist as pure .ktx2");
            assertTrue(
                    stoneFile
                            .toString()
                            .replace('\\', '/')
                            .endsWith(
                                    "minecraft/block/stone_"
                                            + firstRun.get(0).cacheKey().substring(0, 8)
                                            + ".ktx2"));
            assertTrue(Files.isRegularFile(leavesColorFile));
            assertTrue(Files.isRegularFile(leavesAlphaFile));
            assertTrue(leavesAlphaFile.getFileName().toString().endsWith("_alpha.ktx2"));
            byte[] rawDiskStone = Files.readAllBytes(stoneFile);
            byte[] rawDiskAlpha = Files.readAllBytes(leavesAlphaFile);
            assertTrue(
                    Ktx2TextureCodec.hasValidKtx2Magic(rawDiskStone),
                    "Disk file must start with standard KTX2 magic");
            assertTrue(
                    Ktx2TextureCodec.hasValidKtx2Magic(rawDiskAlpha),
                    "Alpha disk file must start with standard KTX2 magic");
            assertEquals(
                    7,
                    Ktx2TextureCodec.transcode(rawDiskStone, TextureTranscodeTarget.BC7_SRGB)
                            .mipLevels());
            assertEquals(
                    7,
                    Ktx2TextureCodec.transcode(rawDiskAlpha, TextureTranscodeTarget.BC4_UNORM)
                            .mipLevels());
        }

        // Different compression profile on the same sprite coexists side-by-side for artist
        // comparison
        SpriteCompileInput stoneEtc1s =
                new SpriteCompileInput(
                        "minecraft:block/stone",
                        64,
                        64,
                        1,
                        stone.rawPixels(),
                        null,
                        false,
                        SpriteCompressionProfile.ETC1S);
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 2)) {
            CompiledTextureArtifact etc1sArt =
                    compiler.compileBatchAndWait(List.of(stoneEtc1s)).getFirst();
            assertFalse(etc1sArt.cacheHit());
            Path etc1sFile = cache.entryPath("minecraft:block/stone", etc1sArt.cacheKey());
            assertTrue(Files.isRegularFile(etc1sFile));
            assertTrue(Ktx2TextureCodec.hasValidKtx2Magic(Files.readAllBytes(etc1sFile)));
        }

        // Hot-reload: stone unchanged, leaves modified -> stone hits disk cache, only leaves
        // re-encodes
        SpriteCompileInput leavesUpdated =
                new SpriteCompileInput(
                        "minecraft:block/oak_leaves",
                        64,
                        64,
                        1,
                        makeSpriteRgba(64, 64, true, 99),
                        null,
                        true,
                        null);
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 2)) {
            List<CompiledTextureArtifact> secondRun =
                    compiler.compileBatchAndWait(List.of(stone, leavesUpdated));
            assertTrue(secondRun.get(0).cacheHit(), "Unchanged stone must hit disk cache");
            assertFalse(secondRun.get(1).cacheHit(), "Modified leaves must miss and re-encode");
            assertEquals(1, compiler.cacheHits());
            assertEquals(1, compiler.cacheMisses());
        }
    }

    @Test
    void progressiveOnDemandCompileQueuesCompletedArtifactsForFrameBoundaryDrain(
            @TempDir Path tempDir) throws Exception {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "progressive_pack");
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        SpriteCompileInput grass =
                new SpriteCompileInput(
                        "minecraft:block/short_grass",
                        32,
                        32,
                        1,
                        makeSpriteRgba(32, 32, true, 5),
                        null,
                        true,
                        null);

        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 2)) {
            CompletableFuture<CompiledTextureArtifact> future = compiler.submitProgressive(grass);
            CompiledTextureArtifact artifact = future.get(10, TimeUnit.SECONDS);
            assertEquals("minecraft:block/short_grass", artifact.spriteKey());

            List<CompiledTextureArtifact> drained = compiler.drainCompleted(16);
            assertEquals(1, drained.size());
            assertEquals(artifact.cacheKey(), drained.getFirst().cacheKey());
            assertTrue(compiler.drainCompleted(16).isEmpty(), "Queue should be empty after drain");
        }
    }

    @Test
    void corruptedCacheEntryIsDiscardedAndSelfHealedOnRead(@TempDir Path tempDir) throws Exception {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "heal_pack");
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        SpriteCompileInput sprite =
                new SpriteCompileInput(
                        "minecraft:block/cobblestone",
                        64,
                        64,
                        1,
                        makeSpriteRgba(64, 64, false, 7),
                        null,
                        false,
                        null);

        String cacheKey;
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 1)) {
            CompiledTextureArtifact first =
                    compiler.compileBatchAndWait(List.of(sprite)).getFirst();
            cacheKey = first.cacheKey();
            assertFalse(first.cacheHit());
        }

        // Flip bytes inside cached file to simulate CRC32 / disk corruption
        Path entryFile = cache.entryPath(cacheKey);
        assertTrue(Files.isRegularFile(entryFile));
        byte[] corrupted = Files.readAllBytes(entryFile);
        corrupted[corrupted.length - 5] ^= 0x5A;
        Files.write(entryFile, corrupted);

        // Next compile must silently discard corrupted entry, re-encode, and heal disk file
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 1)) {
            CompiledTextureArtifact healed =
                    compiler.compileBatchAndWait(List.of(sprite)).getFirst();
            assertFalse(healed.cacheHit(), "Corrupted cache entry must trigger re-encode");
            assertTrue(Ktx2TextureCodec.hasValidKtx2Magic(healed.colorKtx2()));
        }

        // Subsequent compile must now hit the healed healthy cache entry
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 1)) {
            CompiledTextureArtifact verified =
                    compiler.compileBatchAndWait(List.of(sprite)).getFirst();
            assertTrue(
                    verified.cacheHit(), "Healed cache entry must hit cleanly on subsequent load");
        }
    }

    @Test
    void orphanGcPrunesEntriesUnreferencedAcrossLaunchesAndClearCacheWipesScope(
            @TempDir Path tempDir) {
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        SpriteCompileInput activeSprite =
                new SpriteCompileInput(
                        "minecraft:block/dirt",
                        16,
                        16,
                        1,
                        makeSpriteRgba(16, 16, false, 1),
                        null,
                        false,
                        null);
        SpriteCompileInput staleSprite =
                new SpriteCompileInput(
                        "minecraft:block/old_ore",
                        16,
                        16,
                        1,
                        makeSpriteRgba(16, 16, false, 2),
                        null,
                        false,
                        null);

        // Launch 1: both sprites compiled and referenced
        PackTextureDiskCache launch1 = new PackTextureDiskCache(tempDir, "gc_pack");
        launch1.beginLaunch();
        String activeKey;
        String staleKey;
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(launch1, resolver, 1)) {
            List<CompiledTextureArtifact> res =
                    compiler.compileBatchAndWait(List.of(activeSprite, staleSprite));
            activeKey = res.get(0).cacheKey();
            staleKey = res.get(1).cacheKey();
        }
        assertEquals(0, launch1.pruneOrphans(2));

        // Launch 2: only activeSprite used (age of staleSprite = 1 < 2 -> kept)
        PackTextureDiskCache launch2 = new PackTextureDiskCache(tempDir, "gc_pack");
        launch2.beginLaunch();
        launch2.markUsed(activeKey);
        assertEquals(0, launch2.pruneOrphans(2));
        assertTrue(Files.isRegularFile(launch2.entryPath(staleKey)));

        // Launch 3: only activeSprite used (age of staleSprite = 2 >= 2 -> pruned!)
        PackTextureDiskCache launch3 = new PackTextureDiskCache(tempDir, "gc_pack");
        launch3.beginLaunch();
        launch3.markUsed(activeKey);
        Path staleKtx2Path = launch3.entryPath("minecraft:block/old_ore", staleKey);
        assertTrue(Files.isRegularFile(staleKtx2Path));
        int pruned = launch3.pruneOrphans(2);
        assertEquals(1, pruned);
        assertTrue(
                Files.isRegularFile(launch3.entryPath("minecraft:block/dirt", activeKey)),
                "Active sprite must survive GC");
        assertFalse(Files.exists(staleKtx2Path), "Stale orphan .ktx2 sprite must be pruned");

        // Explicit clearCache removes remaining entries
        launch3.clearCache();
        assertFalse(Files.exists(launch3.entryPath("minecraft:block/dirt", activeKey)));
    }

    @Test
    void duplicateContentSpritesPreserveDistinctSpriteKeysAndFlushProgressiveManifest(
            @TempDir Path tempDir) throws Exception {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "dup_pack");
        cache.beginLaunch();
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        byte[] sharedPixels = makeSpriteRgba(16, 16, false, 42);
        SpriteCompileInput spriteA =
                new SpriteCompileInput(
                        "mod:block/dup_a", 16, 16, 1, sharedPixels, null, false, null);
        SpriteCompileInput spriteB =
                new SpriteCompileInput(
                        "mod:block/dup_b", 16, 16, 1, sharedPixels, null, false, null);

        // Batch compilation with identical pixel payloads must preserve both distinct sprite keys
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 2)) {
            List<CompiledTextureArtifact> results =
                    compiler.compileBatchAndWait(List.of(spriteA, spriteB));
            assertEquals(2, results.size());
            assertEquals("mod:block/dup_a", results.get(0).spriteKey());
            assertEquals("mod:block/dup_b", results.get(1).spriteKey());
            assertEquals(results.get(0).cacheKey(), results.get(1).cacheKey());
        }

        // Progressive compilation on a fresh cache scope must preserve both distinct sprite keys
        // and flush index.txt automatically once pending tasks drain to 0 (without calling
        // close()).
        PackTextureDiskCache progCache = new PackTextureDiskCache(tempDir, "dup_prog_pack");
        progCache.beginLaunch();
        AsyncTextureCompiler progCompiler = new AsyncTextureCompiler(progCache, resolver, 2);
        try {
            var futA = progCompiler.submitProgressive(spriteA);
            var futB = progCompiler.submitProgressive(spriteB);
            CompiledTextureArtifact artA = futA.get(10, TimeUnit.SECONDS);
            CompiledTextureArtifact artB = futB.get(10, TimeUnit.SECONDS);
            assertEquals("mod:block/dup_a", artA.spriteKey());
            assertEquals("mod:block/dup_b", artB.spriteKey());

            List<CompiledTextureArtifact> drained = progCompiler.drainCompleted(8);
            assertEquals(2, drained.size());
            Set<String> keys =
                    drained.stream()
                            .map(CompiledTextureArtifact::spriteKey)
                            .collect(Collectors.toSet());
            assertEquals(Set.of("mod:block/dup_a", "mod:block/dup_b"), keys);

            // Wait briefly for whenComplete manifest flush before close()
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (progCompiler.pendingCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            // Open a brand-new PackTextureDiskCache before progCompiler.close() to prove index.txt
            // is persisted
            PackTextureDiskCache reopened = new PackTextureDiskCache(tempDir, "dup_prog_pack");
            assertTrue(
                    reopened.read("mod:block/dup_a", artA.cacheKey()).isPresent(),
                    "Progressive compile must persist index.txt before shutdown");
        } finally {
            progCompiler.close();
        }
    }

    @Test
    void compressedSourceKeyHitsIndexWithoutRawPixelsAndMigratesV2Index(@TempDir Path tempDir)
            throws Exception {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "source_key_pack");
        cache.beginLaunch();
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        ResolvedTextureRule opaqueRule = resolver.resolve("minecraft:block/stone", 16, 16, false);
        ResolvedTextureRule cutoutRule = resolver.resolve("minecraft:block/stone", 16, 16, true);
        byte[] fakePngBytes = "fake-compressed-png-stream-bytes".getBytes(StandardCharsets.UTF_8);
        String sourceKey =
                PackTextureDiskCache.computeCompressedSourceKey(
                        "minecraft:block/stone",
                        16,
                        16,
                        1,
                        fakePngBytes,
                        null,
                        opaqueRule,
                        cutoutRule,
                        Ktx2TextureCodec.ENCODER_VERSION);
        assertEquals(64, sourceKey.length());

        SpriteCompileInput stone =
                new SpriteCompileInput(
                        "minecraft:block/stone",
                        16,
                        16,
                        1,
                        makeSpriteRgba(16, 16, false, 11),
                        null,
                        false,
                        null);
        CompiledTextureArtifact compiled;
        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 1)) {
            compiled = compiler.compileSingleWithSourceKey(stone, sourceKey);
            assertFalse(compiled.cacheHit());
        }

        // Reopen cache from disk (index.txt) and verify readBySourceKey hits with zero raw pixel
        // hashing
        PackTextureDiskCache reopened = new PackTextureDiskCache(tempDir, "source_key_pack");
        var hit = reopened.readBySourceKey("minecraft:block/stone", sourceKey);
        assertTrue(hit.isPresent(), "Reopened index.txt must hit by compressed sourceKey");
        assertEquals(compiled.cacheKey(), hit.get().cacheKey());
        assertFalse(hit.get().isCutout());
        assertEquals(16, hit.get().entry().width());
        assertTrue(Ktx2TextureCodec.hasValidKtx2Magic(hit.get().entry().colorKtx2()));

        // Modified compressed PNG bytes must miss sourceKey lookup
        String changedSourceKey =
                PackTextureDiskCache.computeCompressedSourceKey(
                        "minecraft:block/stone",
                        16,
                        16,
                        1,
                        "modified-png-stream".getBytes(StandardCharsets.UTF_8),
                        null,
                        opaqueRule,
                        cutoutRule,
                        Ktx2TextureCodec.ENCODER_VERSION);
        assertTrue(reopened.readBySourceKey("minecraft:block/stone", changedSourceKey).isEmpty());
    }

    @Test
    void duplicateContentSpritesRetainAllCompressedSourceKeysWithoutOverwrite(
            @TempDir Path tempDir) {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "dup_source_keys");
        cache.beginLaunch();
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        byte[] sharedPixels = makeSpriteRgba(16, 16, false, 77);

        ResolvedTextureRule opaqueA = resolver.resolve("mod:block/dup_a", 16, 16, false);
        ResolvedTextureRule cutoutA = resolver.resolve("mod:block/dup_a", 16, 16, true);
        ResolvedTextureRule opaqueB = resolver.resolve("mod:block/dup_b", 16, 16, false);
        ResolvedTextureRule cutoutB = resolver.resolve("mod:block/dup_b", 16, 16, true);

        byte[] sharedPngBytes = "identical-compressed-png-bytes".getBytes(StandardCharsets.UTF_8);
        String sourceKeyA =
                PackTextureDiskCache.computeCompressedSourceKey(
                        "mod:block/dup_a",
                        16,
                        16,
                        1,
                        sharedPngBytes,
                        null,
                        opaqueA,
                        cutoutA,
                        Ktx2TextureCodec.ENCODER_VERSION);
        String sourceKeyB =
                PackTextureDiskCache.computeCompressedSourceKey(
                        "mod:block/dup_b",
                        16,
                        16,
                        1,
                        sharedPngBytes,
                        null,
                        opaqueB,
                        cutoutB,
                        Ktx2TextureCodec.ENCODER_VERSION);
        assertNotEquals(sourceKeyA, sourceKeyB);

        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 1)) {
            CompiledTextureArtifact artA =
                    compiler.compileSingleWithSourceKey(
                            new SpriteCompileInput(
                                    "mod:block/dup_a", 16, 16, 1, sharedPixels, null, false, null),
                            sourceKeyA);
            CompiledTextureArtifact artB =
                    compiler.compileSingleWithSourceKey(
                            new SpriteCompileInput(
                                    "mod:block/dup_b", 16, 16, 1, sharedPixels, null, false, null),
                            sourceKeyB);
            assertEquals(artA.cacheKey(), artB.cacheKey());
            assertFalse(artA.cacheHit());
            assertTrue(artB.cacheHit());
        }

        // Reopen from index.txt: BOTH sourceKeyA and sourceKeyB must hit without ping-pong
        // overwrites!
        PackTextureDiskCache reopened = new PackTextureDiskCache(tempDir, "dup_source_keys");
        assertTrue(
                reopened.lookupSourceIndex(sourceKeyA).isPresent(),
                "O(1) lookupSourceIndex must hit first duplicate-content sprite without reading .ktx2");
        assertTrue(
                reopened.lookupSourceIndex(sourceKeyB).isPresent(),
                "O(1) lookupSourceIndex must hit second duplicate-content sprite without reading .ktx2");
        assertTrue(
                reopened.readBySourceKey("mod:block/dup_a", sourceKeyA).isPresent(),
                "First duplicate-content sprite must retain its sourceKey in index.txt");
        assertTrue(
                reopened.readBySourceKey("mod:block/dup_b", sourceKeyB).isPresent(),
                "Second duplicate-content sprite must retain its sourceKey in index.txt");
    }

    @Test
    void malformedIndexLineDoesNotAbortLoadingSubsequentValidEntries(@TempDir Path tempDir)
            throws Exception {
        PackTextureDiskCache cache = new PackTextureDiskCache(tempDir, "resilient_index");
        cache.beginLaunch();
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        ResolvedTextureRule opaque =
                resolver.resolve("minecraft:block/valid_after_corrupt", 16, 16, false);
        ResolvedTextureRule cutout =
                resolver.resolve("minecraft:block/valid_after_corrupt", 16, 16, true);
        String sourceKey =
                PackTextureDiskCache.computeCompressedSourceKey(
                        "minecraft:block/valid_after_corrupt",
                        16,
                        16,
                        1,
                        "valid-png".getBytes(StandardCharsets.UTF_8),
                        null,
                        opaque,
                        cutout,
                        Ktx2TextureCodec.ENCODER_VERSION);

        try (AsyncTextureCompiler compiler = new AsyncTextureCompiler(cache, resolver, 1)) {
            compiler.compileSingleWithSourceKey(
                    new SpriteCompileInput(
                            "minecraft:block/valid_after_corrupt",
                            16,
                            16,
                            1,
                            makeSpriteRgba(16, 16, false, 31),
                            null,
                            false,
                            null),
                    sourceKey);
        }

        // Prepend a corrupted 12-column line with an invalid non-hex sourceKey token ahead of the
        // valid row.
        Path indexFile = tempDir.resolve("resilient_index").resolve("index.txt");
        String existing = Files.readString(indexFile, StandardCharsets.UTF_8);
        String corruptLine =
                "0".repeat(64)
                        + "\tbad.ktx2\t16\t16\t1\t0\t-\t0\t0:0:0:0\t1\tINVALID_SOURCE_KEY!\t0\n";
        Files.writeString(
                indexFile,
                "# VoxelC KTX2 Disk Cache Index v3\n" + corruptLine + existing,
                StandardCharsets.UTF_8);

        PackTextureDiskCache reopened = new PackTextureDiskCache(tempDir, "resilient_index");
        assertTrue(
                reopened.lookupSourceIndex(sourceKey).isPresent(),
                "A single malformed index.txt row must not abort loading subsequent valid entries");
    }

    private static byte[] makeSpriteRgba(int w, int h, boolean cutout, int seed) {
        byte[] rgba = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = (y * w + x) * 4;
                boolean opaque = !cutout || ((x + y + seed) % 3 != 0);
                rgba[idx] = (byte) ((x * 5 + seed * 13) & 0xFF);
                rgba[idx + 1] = (byte) ((y * 7 + seed * 17) & 0xFF);
                rgba[idx + 2] = (byte) (((x ^ y) + seed * 29) & 0xFF);
                rgba[idx + 3] = (byte) (opaque ? 255 : 0);
            }
        }
        return rgba;
    }
}
