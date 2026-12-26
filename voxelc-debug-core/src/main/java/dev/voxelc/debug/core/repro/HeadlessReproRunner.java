package dev.voxelc.debug.core.repro;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.vulkan.VK10;

/**
 * Deterministic sub-2-second headless Vulkan 1.2 + VVL replay runner for {@code .voxelc-repro}
 * bundles. Uploads compacted Arena pools, {@code SECTION_ORDER}, dynamic quads, and scrubbed/exact
 * atlas texture, executes either {@link ReproBundle.HiZInitMode#SINGLE_FRAME_HIZ0} or {@link
 * ReproBundle.HiZInitMode#TWO_FRAME_WARMUP}, reads back {@code VIS_BUFFER}, and reports VVL errors,
 * VMA leaks, and rasterized non-sky pixel counts.
 */
public final class HeadlessReproRunner {

    private HeadlessReproRunner() {}

    /** Structured outcome of one headless {@code .voxelc-repro} GPU replay. */
    public record ReplayResult(
            boolean ok,
            String error,
            long durationMs,
            int viewportWidth,
            int viewportHeight,
            int nonSkyPixelCount,
            List<String> vvlErrors,
            int vmaLeakedAllocations) {}

    /** Replays a {@code .voxelc-repro} archive using the shared on-disk Slang cache. */
    public static ReplayResult replay(Path archivePath) {
        return replay(archivePath, SharedReproCompilerHolder.backend());
    }

    /** Replays a {@code .voxelc-repro} archive using an explicit {@link ShaderCompilerBackend}. */
    public static ReplayResult replay(Path archivePath, ShaderCompilerBackend compiler) {
        Objects.requireNonNull(archivePath, "archivePath");
        Objects.requireNonNull(compiler, "compiler");
        try {
            ReproBundle.ReproBundleData bundle = ReproBundleCodec.readArchive(archivePath);
            return replay(bundle, compiler);
        } catch (IOException ex) {
            return new ReplayResult(
                    false, "Failed to read archive: " + ex.getMessage(), 0L, 0, 0, 0, List.of(), 0);
        }
    }

    /**
     * Replays an in-memory {@link ReproBundle.ReproBundleData} on a headless Vulkan 1.2 + VVL
     * device.
     */
    public static ReplayResult replay(
            ReproBundle.ReproBundleData bundle, ShaderCompilerBackend compiler) {
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(compiler, "compiler");
        long t0 = System.nanoTime();
        int width = Math.max(1, bundle.manifest().viewportWidth());
        int height = Math.max(1, bundle.manifest().viewportHeight());
        long totalQuads = bundle.dynamicQuads().size();
        for (ReproBundle.SectionSlice s : bundle.sections()) {
            totalQuads += s.voxelQuads().size() + s.generalQuads().size();
        }
        int maxSetupQuads =
                (int)
                        Math.clamp(
                                Math.max(4096L, totalQuads * 2L),
                                64L,
                                FrameUniformsLayout.MAX_RASTER_QUADS);
        int maxIndicesPerBin =
                (int) Math.clamp(Math.max(65_536L, totalQuads * 8L), 64L, 16_777_216L);

        try (HeadlessVulkanContext ctx =
                HeadlessVulkanContext.create(
                        "VoxelC-HeadlessRepro",
                        width,
                        height,
                        maxSetupQuads,
                        maxIndicesPerBin,
                        compiler)) {
            HeadlessVulkanContext.SampledTexture2D atlasTex = null;
            HeadlessVulkanContext.SampledTexture2D lightmapTex = null;
            VmaVulkanRuntime.GpuBuffer dynBuf = null;
            try {
                boolean hasStaticGeneral = uploadArenaPools(ctx, bundle);
                int dynCount = bundle.dynamicQuads().size();
                long dynHandle = ctx.dummyDynBuf().buffer();

                // Flush staged arena pool uploads + section order before measuring transient VMA
                // baseline
                ByteBuffer sectionOrderBuf = buildSectionOrderBuffer(bundle.sections().size());
                ctx.beginCommands();
                ctx.runtime().flushPendingUploads(ctx.commandBuffer(), 0L);
                ctx.runtime()
                        .writeBufferOrUpdate(
                                ctx.commandBuffer(),
                                ctx.runtime().activeSectionOrder(),
                                0L,
                                sectionOrderBuf);
                VK10.vkCmdFillBuffer(ctx.commandBuffer(), ctx.dummyDynBuf().buffer(), 0L, 256L, 0);
                ctx.emitTransferToComputeBarrier();
                ctx.submitAndWait();

                int allocsBeforeTransients = ctx.vmaAllocationCount();

                atlasTex =
                        ctx.uploadRgba8TextureGeneral(
                                bundle.atlasRgbaBytes(),
                                bundle.manifest().atlasWidth(),
                                bundle.manifest().atlasHeight());
                byte[] whiteLightmap = new byte[16 * 16 * 4];
                Arrays.fill(whiteLightmap, (byte) 0xFF);
                lightmapTex = ctx.uploadRgba8TextureGeneral(whiteLightmap, 16, 16);

                if (dynCount > 0) {
                    long dynBytes = (long) dynCount * GeneralQuadLayout.BYTE_SIZE;
                    dynBuf =
                            ctx.runtime()
                                    .createBarPreferredBuffer(
                                            dynBytes,
                                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                                    | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                                                    | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
                    dynHandle = dynBuf.buffer();
                    ByteBuffer dynUploadBuf = buildGeneralQuadsBuffer(bundle.dynamicQuads());
                    ctx.beginCommands();
                    ctx.runtime()
                            .writeBufferOrUpdate(ctx.commandBuffer(), dynBuf, 0L, dynUploadBuf);
                    ctx.emitTransferToComputeBarrier();
                    ctx.submitAndWait();
                }
                int expectedTransientAllocs = ctx.vmaAllocationCount() - allocsBeforeTransients;

                ViewportResourceSet vr = ctx.viewportResources();
                BackendStrategyBundle strategies =
                        BackendStrategyBundle.assemble(BackendProfile.IMR_SSBO_MINMAX);
                FrameDispatchRequest.ExternalTextures extTex =
                        new FrameDispatchRequest.ExternalTextures(
                                atlasTex.view(),
                                atlasTex.sampler(),
                                lightmapTex.view(),
                                lightmapTex.sampler(),
                                ctx.bindless().descriptorSet());
                ComputeOutputTarget outTarget =
                        vr.toComputeOutputTarget(
                                false, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

                ByteBuffer uShading =
                        toDirect(bundle.shadingUniforms(), ShadingUniformsLayout.BYTE_SIZE);
                ByteBuffer uSky =
                        toDirect(bundle.skyCloudUniforms(), SkyAndCloudUniformsLayout.BYTE_SIZE);
                int activeSlots = bundle.sections().size();

                // Frame 0: always hiZPhaseMode=0 for deterministic baseline/warmup
                ByteBuffer uFrame0 =
                        patchedFrameUniforms(
                                bundle.frameUniforms(),
                                0,
                                vr.sizing().hiZMipCount(),
                                width,
                                height,
                                activeSlots);
                dispatchSingleFrame(
                        ctx,
                        0L,
                        activeSlots,
                        uFrame0,
                        uShading,
                        uSky,
                        extTex,
                        dynHandle,
                        dynCount,
                        hasStaticGeneral,
                        outTarget,
                        strategies);

                // Frame 1 (optional TWO_FRAME_WARMUP): run Phase 1/2 Two-Phase Hi-Z with populated
                // Hi-Z pyramid
                if (bundle.manifest().hiZInitMode() == ReproBundle.HiZInitMode.TWO_FRAME_WARMUP) {
                    ComputeOutputTarget steadyTarget =
                            vr.toComputeOutputTarget(
                                    true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
                    ByteBuffer uFrame1 =
                            patchedFrameUniforms(
                                    bundle.frameUniforms(),
                                    1,
                                    vr.sizing().hiZMipCount(),
                                    width,
                                    height,
                                    activeSlots);
                    dispatchSingleFrame(
                            ctx,
                            1L,
                            activeSlots,
                            uFrame1,
                            uShading,
                            uSky,
                            extTex,
                            dynHandle,
                            dynCount,
                            hasStaticGeneral,
                            steadyTarget,
                            strategies);
                }

                // Read back VIS_BUFFER and count non-sky pixels using exact 32x32 + 8x4
                // tile-subblock swizzle
                int allocsBeforeReadback = ctx.vmaAllocationCount();
                int visByteSize = (int) vr.visBuffer().byteSize();
                byte[] visBytes = ctx.readBackBufferBytes(vr.visBuffer().buffer(), 0L, visByteSize);
                int readbackLeaks = Math.max(0, ctx.vmaAllocationCount() - allocsBeforeReadback);
                int nonSky = countNonSkyPixels(visBytes, width, height);

                // Release all transient resources created for this replay before leak check
                int allocsBeforeDestroy = ctx.vmaAllocationCount();
                if (dynBuf != null) {
                    Vma.vmaDestroyBuffer(
                            ctx.runtime().allocatorHandle(), dynBuf.buffer(), dynBuf.allocation());
                    dynBuf = null;
                }
                ctx.destroyTexture(atlasTex);
                atlasTex = null;
                ctx.destroyTexture(lightmapTex);
                lightmapTex = null;
                int destroyedTransientAllocs = allocsBeforeDestroy - ctx.vmaAllocationCount();

                long durationMs = (System.nanoTime() - t0) / 1_000_000L;
                List<String> vvlErrors = ctx.vvlErrors();
                int transientLeaks =
                        readbackLeaks
                                + Math.max(0, expectedTransientAllocs - destroyedTransientAllocs);
                boolean ok = vvlErrors.isEmpty() && transientLeaks == 0;
                String errMsg =
                        ok ? "" : ("vvlErrors=" + vvlErrors + ", transientLeaks=" + transientLeaks);
                return new ReplayResult(
                        ok, errMsg, durationMs, width, height, nonSky, vvlErrors, transientLeaks);
            } finally {
                if (dynBuf != null) {
                    Vma.vmaDestroyBuffer(
                            ctx.runtime().allocatorHandle(), dynBuf.buffer(), dynBuf.allocation());
                }
                ctx.destroyTexture(atlasTex);
                ctx.destroyTexture(lightmapTex);
            }
        } catch (RuntimeException ex) {
            long durationMs = (System.nanoTime() - t0) / 1_000_000L;
            return new ReplayResult(
                    false, ex.getMessage(), durationMs, width, height, 0, List.of(), 0);
        }
    }

    private static void dispatchSingleFrame(
            HeadlessVulkanContext ctx,
            long frameIdx,
            int activeSlots,
            ByteBuffer uFrame,
            ByteBuffer uShading,
            ByteBuffer uSky,
            FrameDispatchRequest.ExternalTextures extTex,
            long dynHandle,
            int dynCount,
            boolean hasStaticGeneral,
            ComputeOutputTarget outTarget,
            BackendStrategyBundle strategies) {
        ctx.beginCommands();
        ctx.runtime().beginFrameSlots(frameIdx);
        uFrame.rewind();
        uShading.rewind();
        uSky.rewind();
        VulkanFrameExecutor.recordFrame(
                FrameDispatchRequest.builder()
                        .cmd(ctx.commandBuffer())
                        .pipelines(ctx.pipelines())
                        .runtime(ctx.runtime())
                        .mode(DebugViewMode.SHADED)
                        .activeSectionSlots(activeSlots)
                        .uniforms(uFrame, uShading, uSky)
                        .externalTextures(extTex)
                        .dynamicStream(
                                new FrameDispatchRequest.DynamicStreamInput(
                                        dynHandle, 0, dynCount, hasStaticGeneral))
                        .outputTarget(outTarget)
                        .strategies(strategies)
                        .build());
        ctx.submitAndWait();
    }

    private static boolean uploadArenaPools(
            HeadlessVulkanContext ctx, ReproBundle.ReproBundleData bundle) {
        VmaVulkanRuntime rt = ctx.runtime();
        int usage =
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                        | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                        | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        int secCount = Math.max(1, bundle.sections().size());

        int totalVq = 0;
        int totalGq = 0;
        for (ReproBundle.SectionSlice s : bundle.sections()) {
            totalVq += s.voxelQuads().size();
            totalGq += s.generalQuads().size();
        }
        ByteBuffer secMetaBuf =
                ByteBuffer.allocate(secCount * SectionMetaLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer vqBuf =
                ByteBuffer.allocate(Math.max(1, totalVq) * QuadData.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer gqBuf =
                ByteBuffer.allocate(Math.max(1, totalGq) * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lgBuf =
                ByteBuffer.allocate(secCount * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer bpBuf =
                ByteBuffer.allocate(secCount * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);

        int vqCursor = 0;
        int gqCursor = 0;
        for (int slot = 0; slot < bundle.sections().size(); slot++) {
            ReproBundle.SectionSlice s = bundle.sections().get(slot);
            int vqOff = vqCursor;
            for (QuadData q : s.voxelQuads()) {
                q.writeTo(vqBuf, vqCursor * QuadData.BYTE_SIZE);
                vqCursor++;
            }
            int gqOff = gqCursor;
            for (int i = 0; i < s.generalQuads().size(); i++) {
                GeneralQuadLayout.writeTo(
                        s.generalQuads().get(i), gqBuf, gqCursor * GeneralQuadLayout.BYTE_SIZE);
                gqCursor++;
            }
            byte[] lg = s.lightGrid();
            if (lg.length == SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION) {
                lgBuf.put(slot * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION, lg);
            }
            int[] bp = s.biomePalette();
            int bpBase = slot * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION;
            for (int i = 0; i < Math.min(256, bp.length); i++) {
                bpBuf.putInt(bpBase + i * 4, bp[i]);
            }
            // Clear FLAG_HAS_STREAM1_BOUNDS unless explicit non-zero bounds exist; zero dirEnds ->
            // safe fallback scan
            int flags =
                    (s.lodAndFlags() | SectionMetaLayout.FLAG_ACTIVE)
                            & ~SectionMetaLayout.FLAG_UNIFORM_LIGHT;
            if (s.stream1BoundsLow() == 0 && s.stream1BoundsHigh() == 0) {
                flags &= ~SectionMetaLayout.FLAG_HAS_STREAM1_BOUNDS;
            }
            int uniformAndBiome =
                    SectionMetaLayout.packUniformLightAndBiomeSlot(
                            0, 0, bp.length > 0 ? slot : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
            SectionMetaLayout.SectionMeta meta =
                    new SectionMetaLayout.SectionMeta(
                            s.sectionX(),
                            s.sectionY(),
                            s.sectionZ(),
                            vqOff,
                            s.voxelQuads().size(),
                            gqOff,
                            s.generalQuads().size(),
                            0,
                            flags,
                            slot,
                            s.stream1BoundsLow(),
                            s.stream1BoundsHigh(),
                            0,
                            0,
                            0,
                            uniformAndBiome);
            SectionMetaLayout.writeTo(meta, secMetaBuf, slot * SectionMetaLayout.BYTE_SIZE);
        }

        int matCount = Math.max(1, bundle.materials().size());
        ByteBuffer matBuf =
                ByteBuffer.allocate(matCount * MaterialEntryLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < bundle.materials().size(); i++) {
            MaterialEntryLayout.writeTo(
                    bundle.materials().get(i), matBuf, i * MaterialEntryLayout.BYTE_SIZE);
        }
        int varCount = Math.max(1, bundle.variants().size());
        ByteBuffer varBuf =
                ByteBuffer.allocate(varCount * MaterialVariantLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < bundle.variants().size(); i++) {
            MaterialVariantLayout.writeTo(
                    bundle.variants().get(i), varBuf, i * MaterialVariantLayout.BYTE_SIZE);
        }
        int maskCount = Math.max(1, bundle.cutoutMasks().size());
        ByteBuffer maskHeaderBuf =
                ByteBuffer.allocate(maskCount * MacroMaskHeaderLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        int totalMaskWords = 0;
        for (MacroMaskHeaderLayout.MacroMaskEntry entry : bundle.cutoutMasks()) {
            totalMaskWords += entry.wordCount();
        }
        ByteBuffer maskWordBuf =
                ByteBuffer.allocate(Math.max(1, totalMaskWords) * 4).order(ByteOrder.LITTLE_ENDIAN);
        int wordCursor = 0;
        for (int i = 0; i < bundle.cutoutMasks().size(); i++) {
            MacroMaskHeaderLayout.MacroMaskEntry entry = bundle.cutoutMasks().get(i);
            MacroMaskHeaderLayout.MacroMaskHeader rebased =
                    new MacroMaskHeaderLayout.MacroMaskHeader(
                            wordCursor,
                            entry.header().gridW(),
                            entry.header().gridH(),
                            entry.header().maxMipThreshold());
            MacroMaskHeaderLayout.writeTo(
                    rebased, maskHeaderBuf, i * MacroMaskHeaderLayout.BYTE_SIZE);
            for (int w : entry.words()) {
                maskWordBuf.putInt(wordCursor * 4, w);
                wordCursor++;
            }
        }
        ByteBuffer animBuf =
                ByteBuffer.allocate(ArenaPoolId.DYNAMIC_ANIM_FRAME.elementByteSize())
                        .order(ByteOrder.LITTLE_ENDIAN);

        allocateAndStage(rt, ArenaPoolId.SECTION_META, secMetaBuf, usage);
        allocateAndStage(rt, ArenaPoolId.QUAD_DATA, vqBuf, usage);
        allocateAndStage(rt, ArenaPoolId.STATIC_GENERAL_QUAD, gqBuf, usage);
        allocateAndStage(rt, ArenaPoolId.LIGHT_GRID, lgBuf, usage);
        allocateAndStage(rt, ArenaPoolId.BIOME_PALETTE, bpBuf, usage);
        allocateAndStage(rt, ArenaPoolId.MATERIAL_TABLE, matBuf, usage);
        allocateAndStage(rt, ArenaPoolId.MATERIAL_VARIANTS, varBuf, usage);
        allocateAndStage(rt, ArenaPoolId.MACRO_MASK_WORD, maskWordBuf, usage);
        allocateAndStage(rt, ArenaPoolId.MACRO_MASK_HEADER, maskHeaderBuf, usage);
        allocateAndStage(rt, ArenaPoolId.DYNAMIC_ANIM_FRAME, animBuf, usage);
        return totalGq > 0;
    }

    private static void allocateAndStage(
            VmaVulkanRuntime rt, ArenaPoolId pool, ByteBuffer data, int usage) {
        data.position(0).limit(data.capacity());
        rt.allocatePool(pool, data.capacity(), usage);
        rt.writePool(pool, 0L, data);
    }

    private static ByteBuffer buildSectionOrderBuffer(int sectionCount) {
        int count = Math.max(1, sectionCount);
        ByteBuffer bb = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            bb.putInt(i * 4, i);
        }
        bb.position(0).limit(count * 4);
        return bb;
    }

    private static ByteBuffer buildGeneralQuadsBuffer(List<GeneralQuadLayout.GeneralQuad> quads) {
        ByteBuffer bb =
                ByteBuffer.allocateDirect(quads.size() * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.writeTo(quads.get(i), bb, i * GeneralQuadLayout.BYTE_SIZE);
        }
        bb.position(0).limit(bb.capacity());
        return bb;
    }

    private static ByteBuffer patchedFrameUniforms(
            byte[] src, int hiZMode, int hiZMipCount, int width, int height, int activeSlots) {
        ByteBuffer bb = toDirect(src, FrameUniformsLayout.BYTE_SIZE);
        bb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, activeSlots);
        bb.putInt(FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES, width);
        bb.putInt(FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES + 4, height);
        bb.putInt(
                FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES + 8,
                FrameUniformsLayout.tileCount(width));
        bb.putInt(
                FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES + 12,
                FrameUniformsLayout.tileCount(height));
        bb.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, hiZMode);
        bb.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS + 4, hiZMipCount);
        bb.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS + 8, width);
        bb.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS + 12, height);
        bb.position(0).limit(FrameUniformsLayout.BYTE_SIZE);
        return bb;
    }

    private static ByteBuffer toDirect(byte[] src, int size) {
        ByteBuffer bb = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        if (src != null && src.length > 0) {
            bb.put(0, src, 0, Math.min(src.length, size));
        }
        bb.position(0).limit(size);
        return bb;
    }

    private static int countNonSkyPixels(byte[] visBytes, int width, int height) {
        ByteBuffer bb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        int nonSky = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int idx = VisBuffer64.tileSubblockIndex(x, y, width);
                if ((long) (idx + 1) * 8L <= visBytes.length) {
                    long vis = bb.getLong(idx * 8);
                    if (!VisBuffer64.isSkyVis(vis)) {
                        nonSky++;
                    }
                }
            }
        }
        return nonSky;
    }

    private static final class SharedReproCompilerHolder {
        private static final ShaderCompilerBackend INSTANCE = createBackend();

        private static ShaderCompilerBackend backend() {
            return INSTANCE;
        }

        private static ShaderCompilerBackend createBackend() {
            try {
                Path cacheDir = resolveRepoCacheRoot();
                ShaderArtifactCache cache = new ShaderArtifactCache(cacheDir);
                RefuxSlangBackend delegate =
                        new RefuxSlangBackend(
                                HeadlessReproRunner.class.getClassLoader(),
                                "assets/voxelc/shaders/",
                                cache,
                                "test-shared");
                Runtime.getRuntime()
                        .addShutdownHook(
                                new Thread(delegate::close, "VoxelC-ReproCompiler-Shutdown"));
                return delegate;
            } catch (IOException _) {
                RefuxSlangBackend fallback = new RefuxSlangBackend();
                Runtime.getRuntime()
                        .addShutdownHook(
                                new Thread(fallback::close, "VoxelC-ReproCompiler-Shutdown"));
                return fallback;
            }
        }

        private static Path resolveRepoCacheRoot() {
            Path dir = Path.of("").toAbsolutePath().normalize();
            for (int i = 0; i < 8 && dir != null; i++, dir = dir.getParent()) {
                if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                    return dir.resolve(".gradle/voxelc-test-shader-cache");
                }
            }
            return Path.of(System.getProperty("java.io.tmpdir"), "voxelc-repro-shader-cache");
        }
    }
}
