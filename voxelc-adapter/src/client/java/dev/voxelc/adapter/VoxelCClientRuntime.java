package dev.voxelc.adapter;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.baker.BakeDictionaryExporter;
import dev.voxelc.adapter.baker.ChildJvmMcaBakerLauncher;
import dev.voxelc.adapter.config.GsonConfigStore;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.control.VoxelCKeybinds;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.debug.VoxelCDebugExtension;
import dev.voxelc.adapter.debug.VoxelCDebugRuntimeContext;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.hud.F3LinePadder;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.render.GpuRenderSession;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.VoxelCApi;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.VulkanCapabilityClamp;
import dev.voxelc.lod.CompiledLodPolicyTable;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 — Pure Composition Root and cold lifecycle coordinator for all {@code voxelc-adapter}
 * runtime state. Constructs leaf components cleanly without circular reference hacks, shares a
 * single {@link RenderpearlResolveBridge}, owns the isolated {@link ResourcePackAssetContext},
 * wires the synchronous {@link ClientLifecycleBus}, and delegates hot-path frame hooks directly to
 * {@link ClientFramePipeline}.
 */
public final class VoxelCClientRuntime implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private static final HostGraphicsPort UNAVAILABLE_BACKEND_PORT =
            new HostGraphicsPort() {
                @Override
                public boolean isVulkanBackendActive() {
                    return false;
                }

                @Override
                public long physicalDeviceHandle() {
                    return 0L;
                }

                @Override
                public long deviceHandle() {
                    return 0L;
                }

                @Override
                public long currentCommandBufferHandle() {
                    return 0L;
                }

                @Override
                public Set<String> enabledFeatures() {
                    return Set.of();
                }

                @Override
                public boolean isBufferInt64AtomicsEnabled() {
                    return false;
                }

                @Override
                public boolean isSharedInt64AtomicsEnabled() {
                    return false;
                }

                @Override
                public boolean isBindlessTexturesEnabled() {
                    return false;
                }

                @Override
                public boolean isSubgroupSizeControlEnabled() {
                    return false;
                }
            };

    private final ConfigTable config;
    private final ResourcePackAssetContext resourcePackAssets;
    private final CrosshairRenderInspector crosshairInspector;
    private final RenderpearlResolveBridge resolveBridge;
    private final HostGraphicsPort graphicsPort;
    private final MinecraftHostClientPort hostClientPort;
    private final TerrainCoordinator terrainCoordinator;
    private final RenderpearlCameraExtractor cameraExtractor;
    private final SkyAndCloudExtractor skyAndCloudExtractor;
    private final SectionCompileHooks sectionCompileHooks;
    private final DynamicFrameCaptureSession dynamicCaptureSession;
    private final ShaderPipelineManager shaderManager;
    private final GpuRenderSession gpuSession;
    private final TierATextureCoordinator tierATextureCoordinator;
    private final VoxelCControlController controller;
    private final ClientFramePipeline framePipeline;
    private final ChildJvmMcaBakerLauncher mcaBakerLauncher = new ChildJvmMcaBakerLauncher();
    private final ClientLifecycleBus lifecycleBus;
    private final VoxelCDebugExtension debugExtension;
    private final VoxelCKeybinds keybinds;
    private final AtomicBoolean nonVulkanDisabledLogged = new AtomicBoolean(false);
    private volatile CompiledLodPolicyTable activePolicyTable;
    private int lastSyncedRenderDistance = -1;
    private volatile boolean closed;

    private VoxelCClientRuntime(
            ConfigTable config,
            ConfigTable[] initialLayers,
            HostGraphicsPort graphicsPort,
            RenderpearlResolveBridge sharedResolveBridge,
            ResourcePackAssetContext resourcePackAssets,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            Path gameDir,
            boolean registerLiveKeybinds) {
        this.graphicsPort = Objects.requireNonNull(graphicsPort, "graphicsPort");
        this.resourcePackAssets = Objects.requireNonNull(resourcePackAssets, "resourcePackAssets");
        this.crosshairInspector = new CrosshairRenderInspector(this.resourcePackAssets);
        this.resolveBridge = Objects.requireNonNull(sharedResolveBridge, "sharedResolveBridge");
        this.cameraExtractor = new RenderpearlCameraExtractor();
        this.skyAndCloudExtractor = new SkyAndCloudExtractor();
        this.sectionCompileHooks = new SectionCompileHooks();
        this.dynamicCaptureSession = new DynamicFrameCaptureSession();

        ConfigTable[] bootLayers =
                initialLayers != null ? initialLayers : new ConfigTable[ConfigKey.LAYER_COUNT];
        if (gameDir != null) {
            GsonConfigStore.loadBootLayers(gameDir, bootLayers);
        }
        VulkanCapabilityClamp.HardwareLimits limits =
                VulkanCapabilityClamp.HardwareLimits.forHostCpu(
                        Runtime.getRuntime().availableProcessors());
        this.controller =
                new VoxelCControlController(config, bootLayers, limits, createRuntimeHooks());
        this.config = this.controller.config();
        this.activePolicyTable =
                gameDir != null
                        ? GsonConfigStore.loadLodPolicy(
                                        gameDir.resolve(GsonConfigStore.POLICY_RELATIVE_PATH),
                                        12,
                                        false)
                                .table()
                        : CompiledLodPolicyTable.u1Default();
        this.resourcePackAssets.setActivePolicyTable(this.activePolicyTable);

        this.terrainCoordinator = new TerrainCoordinator(this.config);

        this.shaderManager =
                compilerFactory != null
                        ? new ShaderPipelineManager(compilerFactory, nanoTimeSupplier, null)
                        : ClientFramePipeline.createDiskBackedShaderManager(
                                gameDir, nanoTimeSupplier, this.resourcePackAssets);

        this.gpuSession =
                new GpuRenderSession(
                        this.sectionCompileHooks,
                        this.skyAndCloudExtractor,
                        this.resourcePackAssets,
                        this.resolveBridge);
        Path textureCacheDir =
                gameDir != null ? gameDir.resolve(".voxelc-cache").resolve("textures") : null;
        this.tierATextureCoordinator =
                new TierATextureCoordinator(
                        textureCacheDir, this.config.getInt(ConfigKey.TEXTURE_ENCODE_THREADS));
        this.tierATextureCoordinator.setStreamingCompilationEnabled(
                this.config.getBool(ConfigKey.ENABLE_STREAMING_TEXTURE_COMPILE));
        this.gpuSession.setTierATextureCoordinator(this.tierATextureCoordinator);
        this.resourcePackAssets
                .blockMaterials()
                .setSpriteIngestionListener((sprite, matId, varIndices, isCutout) -> {
                    if (!this.graphicsPort.isVulkanBackendActive()) {
                        return;
                    }
                    this.tierATextureCoordinator.ingestAtlasSprite(
                            sprite,
                            matId,
                            varIndices,
                            isCutout,
                            this.resourcePackAssets.blockMaterials());
                });
        this.resourcePackAssets
                .blockMaterials()
                .setSyntheticSpriteIngestionListener(
                        (spriteKey, srcSprite, fallbackArgb, w, h, rgba, matId, varIndices) -> {
                            if (!this.graphicsPort.isVulkanBackendActive()) {
                                return;
                            }
                            this.tierATextureCoordinator.ingestSyntheticCutoutSprite(
                                    spriteKey,
                                    srcSprite,
                                    fallbackArgb,
                                    w,
                                    h,
                                    rgba,
                                    matId,
                                    varIndices,
                                    this.resourcePackAssets.blockMaterials());
                        });

        this.gpuSession.onConfigChanged(this.config);

        this.framePipeline =
                new ClientFramePipeline(
                        this.controller,
                        this.graphicsPort,
                        this.terrainCoordinator,
                        this.cameraExtractor,
                        this.skyAndCloudExtractor,
                        this.sectionCompileHooks,
                        this.dynamicCaptureSession,
                        this.resourcePackAssets,
                        this.shaderManager,
                        this.gpuSession,
                        nanoTimeSupplier,
                        RenderpearlHandleUnwrapper::unwrapBlockAtlas);
        this.framePipeline.setTierATextureCoordinator(this.tierATextureCoordinator);

        this.lifecycleBus = buildLifecycleBus(gameDir);
        this.framePipeline.setFallbackReloadHandler(this.lifecycleBus::onFallbackAtlasChanged);

        this.hostClientPort =
                registerLiveKeybinds
                        ? MinecraftHostClientPort.createLive(_ -> {}, this::buildRawHudLines)
                        : new MinecraftHostClientPort(
                                () -> false,
                                () -> 1280,
                                () -> 720,
                                () -> Optional.ofNullable(gameDir),
                                _ -> {},
                                this::buildRawHudLines);

        this.debugExtension =
                registerLiveKeybinds
                        ? VoxelCDebugExtension.discoverOrNoOp()
                        : VoxelCDebugExtension.NO_OP;
        if (this.debugExtension != VoxelCDebugExtension.NO_OP) {
            this.debugExtension.attach(
                    new VoxelCDebugRuntimeContext(
                            gameDir,
                            this.controller,
                            this.terrainCoordinator,
                            this.shaderManager,
                            this.framePipeline,
                            this.hostClientPort,
                            this.resourcePackAssets,
                            this.crosshairInspector));
        }

        this.keybinds = registerLiveKeybinds ? VoxelCKeybinds.register() : null;
        if (registerLiveKeybinds) {
            VoxelCApi.registerTextureRegistry(this.tierATextureCoordinator);
            DiagnosticsSpi.registerControlHost(this.controller);
            DiagnosticsSpi.discoverFromServiceLoader();
        }
    }

    private VoxelCControlController.ClientRuntimeHooks createRuntimeHooks() {
        return new VoxelCControlController.ClientRuntimeHooks() {
            @Override
            public boolean rebuildSections() {
                Minecraft mc = safeMinecraft();
                if (mc == null || mc.level == null || mc.levelRenderer == null) {
                    return false;
                }
                if (gpuSession.residentSections() > 0 || hasPendingSections()) {
                    return true;
                }
                return forceRebuildSections();
            }

            @Override
            public boolean forceRebuildSections() {
                if (framePipeline != null) {
                    framePipeline.streamDriver().requestFullReseed();
                }
                Minecraft mc = safeMinecraft();
                if (mc == null || mc.level == null || mc.levelExtractor == null) {
                    return false;
                }
                mc.execute(() -> {
                    if (mc.levelExtractor != null && mc.level != null) {
                        LOGGER.info(
                                "VoxelC forcing full section rebuild via stream re-seed + LevelExtractor.allChanged().");
                        mc.levelExtractor.allChanged();
                    }
                });
                return true;
            }

            @Override
            public boolean queueShaderReloadNextFrame() {
                return !closed && shaderManager.queueShaderReload();
            }

            @Override
            public String inspectCrosshair() {
                return crosshairInspector.inspectAndPublish();
            }

            @Override
            public void onConfigChanged(ConfigTable updated) {
                notifyConfigChanged(updated);
            }
        };
    }

    private boolean hasPendingSections() {
        return terrainCoordinator.queuedCount() > 0
                || terrainCoordinator.pendingUploadCount() > 0
                || terrainCoordinator.currentEpochInFlightCount() > 0;
    }

    private void notifyConfigChanged(ConfigTable updated) {
        ClientLifecycleBus bus = this.lifecycleBus;
        if (bus != null && !closed) {
            bus.onConfigChanged(updated);
        }
    }

    private ClientLifecycleBus buildLifecycleBus(Path gameDir) {
        Path userTextureRules =
                gameDir != null
                        ? gameDir.resolve(TierATextureCoordinator.USER_RULES_RELATIVE_PATH)
                        : null;
        return new ClientLifecycleBus(
                framePipeline::frameIndex,
                RenderpearlHandleUnwrapper::unwrapBlockAtlas,
                List.of(
                        // Participant #1: Advance TerrainCoordinator.worldEpoch FIRST before
                        // clearing any caches/registries.
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                terrainCoordinator.onWorldSwitch();
                            }

                            @Override
                            public void onWorldUnload() {
                                terrainCoordinator.onWorldSwitch();
                            }

                            @Override
                            public void onChunkUnload(int chunkX, int chunkZ) {
                                terrainCoordinator.onChunkUnload(chunkX, chunkZ);
                            }
                        },
                        // Participant #2: Abort active Stream 2 capture, reset DynamicQuadRing, and
                        // invalidate RenderType cache.
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                dynamicCaptureSession.endFrameOrAbort();
                                dynamicCaptureSession.invalidateCache();
                                gpuSession.registrySync().resetDynamicQuadRing();
                            }

                            @Override
                            public void onWorldUnload() {
                                dynamicCaptureSession.endFrameOrAbort();
                                dynamicCaptureSession.invalidateCache();
                                gpuSession.registrySync().resetDynamicQuadRing();
                            }
                        },
                        // Participant #3: Clear GPU cutout-mask, animation, Tier A pool, and
                        // bindless registries FIRST (3-frame deferred reclaim)
                        // so subsequent descriptor baking ingests fresh sprite bindings without
                        // getting wiped.
                        // Strict split: resource reload prepares Tier A off-main-thread then
                        // atomically swaps; world unload preserves pack caches.
                        new ClientLifecycleParticipant() {
                            @Override
                            public Object prepareResourceReload(ResourceManager resourceManager) {
                                if (!graphicsPort.isVulkanBackendActive()) {
                                    logNonVulkanDisabledOnceIfApplicable(resourceManager != null);
                                    return TierATextureCoordinator.PreparedReload.emptyNoOp();
                                }
                                return tierATextureCoordinator.prepareResourceReload(
                                        resourceManager, userTextureRules);
                            }

                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                if (!graphicsPort.isVulkanBackendActive()) {
                                    logNonVulkanDisabledOnceIfApplicable(
                                            ctx.resourceManager() != null);
                                    tierATextureCoordinator.resetGpuStateForRegistryClear(
                                            ctx.frameIndex());
                                    gpuSession
                                            .registrySync()
                                            .clearOnResourceReload(
                                                    ctx.frameIndex(),
                                                    ctx.atlasViewHandle(),
                                                    ctx.atlasSamplerHandle());
                                    return;
                                }
                                Object preparedObj = ctx.preparedData(this);
                                if (preparedObj
                                        instanceof
                                        TierATextureCoordinator.PreparedReload prepared) {
                                    if (!tierATextureCoordinator.applyPreparedResourceReload(
                                            ctx.frameIndex(), prepared)) {
                                        tierATextureCoordinator.resetGpuStateForRegistryClear(
                                                ctx.frameIndex());
                                    }
                                } else {
                                    tierATextureCoordinator.onResourceReload(
                                            ctx.frameIndex(),
                                            ctx.resourceManager(),
                                            userTextureRules);
                                }
                                gpuSession
                                        .registrySync()
                                        .clearOnResourceReload(
                                                ctx.frameIndex(),
                                                ctx.atlasViewHandle(),
                                                ctx.atlasSamplerHandle());
                            }

                            @Override
                            public void onWorldUnload() {
                                tierATextureCoordinator.onWorldUnload();
                                HostGraphicsPort.SamplerImageHandles atlas =
                                        RenderpearlHandleUnwrapper.unwrapBlockAtlas();
                                long atlasView = atlas != null ? atlas.imageViewHandle() : 0L;
                                long atlasSampler = atlas != null ? atlas.samplerHandle() : 0L;
                                gpuSession
                                        .registrySync()
                                        .clearOnWorldUnload(
                                                framePipeline.frameIndex(),
                                                atlasView,
                                                atlasSampler);
                            }
                        },
                        // Participant #4: Reload ResourcePackAssetContext & bake
                        // BlockStateDescriptorTable AFTER Tier-A clear
                        // ONLY on onResourceReload (NEVER onWorldUnload!).
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                controller.applyPackLodLayer(
                                        GsonConfigStore.loadPackLodLayer(ctx.resourceManager()));
                                if (gameDir != null) {
                                    int rd =
                                            lastSyncedRenderDistance > 0
                                                    ? lastSyncedRenderDistance
                                                    : 12;
                                    activePolicyTable =
                                            GsonConfigStore.loadLodPolicy(
                                                            gameDir.resolve(
                                                                    GsonConfigStore
                                                                            .POLICY_RELATIVE_PATH),
                                                            rd,
                                                            false)
                                                    .table();
                                    resourcePackAssets.setActivePolicyTable(activePolicyTable);
                                }
                                framePipeline.vclodDiskCache().flushDirtyPagesSync();
                                resourcePackAssets.reload(
                                        ctx.resourceManager(),
                                        gpuSession.registrySync().macroMaskRegistry());
                            }
                        },
                        // Participant #5: Queue async Slang recompile if Micro-LOD GPU table
                        // changed.
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                if (ctx.microLodRequiresRemesh()) {
                                    framePipeline.queueShaderReload();
                                }
                            }
                        },
                        // Participant #6: Invalidate cross-frame bindless sky/cloud texture slots.
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                skyAndCloudExtractor.invalidateTextureSlots();
                            }

                            @Override
                            public void onWorldUnload() {
                                skyAndCloudExtractor.invalidateTextureSlots();
                            }
                        },
                        // Participant #7: GPU arena, visibility, FrameContext, chunk column
                        // eviction, and config changes.
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                framePipeline.resetGpuAndVisibility(false);
                                LOGGER.info(
                                        "VoxelC resource reload complete (worldEpoch={}).",
                                        terrainCoordinator.worldEpoch());
                            }

                            @Override
                            public void onWorldUnload() {
                                framePipeline.resetGpuAndVisibility(true);
                                LOGGER.info(
                                        "VoxelC world unloaded; cleared GPU arena & advanced terrain worldEpoch to {}.",
                                        terrainCoordinator.worldEpoch());
                            }

                            @Override
                            public void onChunkUnload(int chunkX, int chunkZ) {
                                framePipeline.onChunkColumnEvicted(chunkX, chunkZ);
                            }

                            @Override
                            public void onConfigChanged(ConfigTable updated) {
                                gpuSession.onConfigChanged(updated);
                                framePipeline.onConfigChanged(updated);
                            }
                        }));
    }

    /** Creates and initializes the production {@link VoxelCClientRuntime}. */
    public static VoxelCClientRuntime createLive() {
        LOGGER.info(
                "VoxelC client initialization starting (mod id: {}, java: {}).",
                VoxelCCore.modId(),
                System.getProperty("java.version"));
        ResourcePackAssetContext assets = ResourcePackAssetContext.createWithServiceLoader();
        assets.loadInitialFromClient();
        RenderpearlResolveBridge sharedResolveBridge = new RenderpearlResolveBridge();
        HostGraphicsPort backendPort = discoverVulkanBackendPort(sharedResolveBridge);
        Path gameDir = resolveCacheRoot();
        VoxelCClientRuntime runtime =
                new VoxelCClientRuntime(
                        null,
                        null,
                        backendPort,
                        sharedResolveBridge,
                        assets,
                        null,
                        System::nanoTime,
                        gameDir,
                        true);
        LOGGER.info(
                "VoxelC client adapter initialized (mod id: {}, agent attached: {}, backendPort: {}).",
                VoxelCCore.modId(),
                DiagnosticsSpi.isAgentAttached(),
                backendPort.getClass().getSimpleName());
        return runtime;
    }

    /** Creates an isolated headless {@link VoxelCClientRuntime} for unit tests. */
    public static VoxelCClientRuntime createForTesting(
            ConfigTable config,
            HostGraphicsPort graphicsPort,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        return createForTesting(config, graphicsPort, compilerFactory, nanoTimeSupplier, null);
    }

    /**
     * Creates an isolated headless {@link VoxelCClientRuntime} backed by an explicit test {@code
     * gameDir}.
     */
    static VoxelCClientRuntime createForTesting(
            ConfigTable config,
            HostGraphicsPort graphicsPort,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            Path gameDir) {
        RenderpearlResolveBridge sharedBridge =
                graphicsPort instanceof RenderpearlVulkanBackendPort rp
                        ? rp.resolveBridge()
                        : new RenderpearlResolveBridge();
        return new VoxelCClientRuntime(
                config,
                null,
                graphicsPort,
                sharedBridge,
                ResourcePackAssetContext.createDefault(),
                compilerFactory,
                nanoTimeSupplier,
                gameDir,
                false);
    }

    private static HostGraphicsPort discoverVulkanBackendPort(
            RenderpearlResolveBridge sharedResolveBridge) {
        try {
            return new RenderpearlVulkanBackendPort(sharedResolveBridge);
        } catch (Throwable t) {
            LOGGER.error(
                    "Failed to instantiate RenderpearlVulkanBackendPort; falling back to unavailable port.",
                    t);
            return UNAVAILABLE_BACKEND_PORT;
        }
    }

    private static Path resolveCacheRoot() {
        Minecraft mc = safeMinecraft();
        return mc != null && mc.gameDirectory != null ? mc.gameDirectory.toPath() : null;
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }

    private void logNonVulkanDisabledOnceIfApplicable(boolean duringResourceReload) {
        if (graphicsPort.isVulkanBackendActive()) {
            return;
        }
        if (!duringResourceReload && !isRenderDeviceReady()) {
            return;
        }
        if (nonVulkanDisabledLogged.compareAndSet(false, true)) {
            LOGGER.warn(
                    "[VoxelC] Disabled: active graphics backend is not Vulkan "
                            + "(running in vanilla passthrough mode; switch Graphics Backend to Vulkan in Video Settings to enable VoxelC).");
        }
    }

    private static boolean isRenderDeviceReady() {
        try {
            return RenderSystem.tryGetDevice() != null;
        } catch (Throwable _) {
            return false;
        }
    }

    /** Returns the active resolved {@link ConfigTable}. */
    public ConfigTable config() {
        return config;
    }

    /**
     * Returns the active compiled {@link CompiledLodPolicyTable} loaded from {@code
     * lod_policy.json}.
     */
    public CompiledLodPolicyTable activePolicyTable() {
        return activePolicyTable;
    }

    /** Returns the resource-pack-scoped {@link ResourcePackAssetContext}. */
    public ResourcePackAssetContext resourcePackAssets() {
        return resourcePackAssets;
    }

    /** Returns the shared {@link RenderpearlResolveBridge}. */
    public RenderpearlResolveBridge resolveBridge() {
        return resolveBridge;
    }

    /** Returns the {@link VoxelCControlController} managing modes, config, and diagnostics. */
    public VoxelCControlController controller() {
        return controller;
    }

    /** Returns the {@link HostGraphicsPort} wrapping Renderpearl's Vulkan backend. */
    public HostGraphicsPort graphicsPort() {
        return graphicsPort;
    }

    /** Returns the {@link MinecraftHostClientPort} providing viewport and HUD hooks. */
    public MinecraftHostClientPort hostClientPort() {
        return hostClientPort;
    }

    /** Returns the two-lane {@link TerrainCoordinator}. */
    public TerrainCoordinator terrainCoordinator() {
        return terrainCoordinator;
    }

    /** Returns the stateless {@link RenderpearlCameraExtractor}. */
    public RenderpearlCameraExtractor cameraExtractor() {
        return cameraExtractor;
    }

    /** Returns the {@link SkyAndCloudExtractor}. */
    public SkyAndCloudExtractor skyAndCloudExtractor() {
        return skyAndCloudExtractor;
    }

    /** Returns the {@link SectionCompileHooks} tracking section compilation and visibility. */
    public SectionCompileHooks sectionCompileHooks() {
        return sectionCompileHooks;
    }

    /** Returns the Stream 2 {@link DynamicFrameCaptureSession} FSM. */
    public DynamicFrameCaptureSession dynamicCaptureSession() {
        return dynamicCaptureSession;
    }

    /** Returns the 4-stage {@link ClientFramePipeline}. */
    public ClientFramePipeline framePipeline() {
        return framePipeline;
    }

    /** Returns the live {@link GpuRenderSession}. */
    public GpuRenderSession gpuSession() {
        return gpuSession;
    }

    /**
     * Returns the runtime-owned {@link TierATextureCoordinator} and {@code TextureRegistryApi}
     * host.
     */
    public TierATextureCoordinator tierATextureCoordinator() {
        return tierATextureCoordinator;
    }

    /** Returns the synchronous {@link ClientLifecycleBus}. */
    public ClientLifecycleBus lifecycleBus() {
        return lifecycleBus;
    }

    /**
     * Pre-warms shaders, syncs Minecraft render distance changes via cold bus, and polls hotkeys.
     */
    public void onClientTick(Minecraft client) {
        if (closed) {
            return;
        }
        if (!graphicsPort.isVulkanBackendActive()) {
            logNonVulkanDisabledOnceIfApplicable(false);
        }
        framePipeline.prewarmShadersWhenBackendReady();
        if (client != null && client.options != null) {
            int renderDist = client.options.renderDistance().get();
            if (renderDist != lastSyncedRenderDistance) {
                lastSyncedRenderDistance = renderDist;
                controller.applyAutoRenderDistance(renderDist);
            }
        }
        BooleanSupplier shiftHeldSupplier = () -> client != null && client.hasShiftDown();
        if (keybinds != null && client != null) {
            keybinds.poll(controller, shiftHeldSupplier);
        }
        debugExtension.onClientTick(client, shiftHeldSupplier);
    }

    /**
     * Stage 0 &amp; Stage 1: Frame-boundary atlas check, ingest/prepare, single drain, and Stream 2
     * open.
     */
    public void onBeforeLevelRender(
            LevelRenderState levelRenderState,
            CameraRenderState cameraRenderState,
            Vector4f fogColor,
            boolean renderSky) {
        if (closed) {
            return;
        }
        if (!graphicsPort.isVulkanBackendActive()) {
            logNonVulkanDisabledOnceIfApplicable(false);
        }
        lifecycleBus.markWorldActive();
        framePipeline.onBeforeLevelRender(
                levelRenderState,
                cameraRenderState,
                fogColor,
                renderSky,
                hostClientPort.viewportWidth(),
                hostClientPort.viewportHeight(),
                hostClientPort.isWindowIconified(),
                isVanillaTerrainRenderSuppressed());
    }

    /**
     * Stage 2 (Normal): Flushes Stream 2 capture and dispatches VoxelC before Vanilla's main pass.
     */
    public void onBeforeMainPassExecute() {
        onBeforeMainPassExecute(null);
    }

    /**
     * Stage 2 (Normal): Flushes Stream 2 capture and dispatches VoxelC with optional Vanilla solid
     * prepass.
     */
    public void onBeforeMainPassExecute(FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        if (!closed && !isDiffCompareActive()) {
            if (debugExtension != VoxelCDebugExtension.NO_OP) {
                debugExtension.onBeforeFrameIntervalSample(framePipeline.frameIndex());
            }
            framePipeline.onLevelRenderFrame(
                    hostClientPort.viewportWidth(), hostClientPort.viewportHeight(), preparedFrame);
        }
    }

    /**
     * Returns and clears whether Vanilla {@code executeSolid} was already executed in VoxelC's
     * prepass.
     */
    public boolean consumeVanillaSolidPrepassed() {
        return !closed && framePipeline.consumeVanillaSolidPrepassed();
    }

    /**
     * Stage 2 (Diff View): Flushes Stream 2 capture and dispatches VoxelC after Vanilla's
     * framegraph.
     */
    public void onAfterFrameGraphExecute() {
        if (!closed && isDiffCompareActive()) {
            if (debugExtension != VoxelCDebugExtension.NO_OP) {
                debugExtension.onBeforeFrameIntervalSample(framePipeline.frameIndex());
            }
            framePipeline.onLevelRenderFrame(
                    hostClientPort.viewportWidth(), hostClientPort.viewportHeight());
        }
    }

    /**
     * Handles world render pass entry, recovering any unclosed dynamic capture state from prior
     * aborts.
     */
    public void onBeginWorldRender() {
        if (!closed) {
            debugExtension.onBeginWorldRender();
            framePipeline.onBeginWorldRender();
        }
    }

    /**
     * Stage 4: Publishes telemetry, aborts any unclosed Stream 2 capture, and resets FrameContext
     * flags.
     */
    public void onEndWorldRender() {
        boolean uploaded = framePipeline.frameContext().sectionsUploadedThisFrame();
        framePipeline.onEndWorldRender();
        if (debugExtension != VoxelCDebugExtension.NO_OP) {
            debugExtension.onWorldFrameCompleted(
                    safeMinecraft(),
                    graphicsPort.deviceHandle() != 0L
                            ? RenderpearlVulkanBackendPort.tryUnwrapVkDevice()
                            : null,
                    uploaded);
        }
    }

    /**
     * Records the latest level projection matrix into reusable {@link FrameContext} (zero alloc).
     */
    public void captureLevelProjectionMatrix(Matrix4f projection) {
        framePipeline.captureLevelProjectionMatrix(projection);
    }

    /** Records the latest 3D HUD projection into reusable {@link FrameContext} (zero alloc). */
    public void captureHudProjection(Projection projection) {
        framePipeline.captureHudProjection(projection);
    }

    /** Stage 3 (Begin): Opens Stream 2 capture for first-person hand rendering. */
    public void onBeginFirstPersonHand() {
        if (!closed) {
            framePipeline.beginFirstPersonHand(
                    isVanillaHandRenderSuppressed(), isDiffCompareActive());
        }
    }

    /**
     * Stage 3 (End): Finishes Stream 2 hand capture and executes the isolated hand compute
     * sub-frame.
     */
    public void onEndFirstPersonHand() {
        if (!closed) {
            framePipeline.endFirstPersonHand();
        }
    }

    /**
     * Marks a newly loaded client chunk column dirty in VoxelC's authoritative streaming scheduler.
     */
    public void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            lifecycleBus.markWorldActive();
            framePipeline.onChunkLoaded(level, chunkX, chunkZ);
        }
    }

    /** Marks the section (and boundary neighbors) of an edited block high-priority dirty. */
    public void onBlockDirty(BlockPos pos) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            lifecycleBus.markWorldActive();
            framePipeline.streamDriver().onBlockDirty(pos);
        }
    }

    /** Marks a section and its 26 neighbors high-priority dirty. */
    public void onSectionDirtyWithNeighbors(int sx, int sy, int sz) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            lifecycleBus.markWorldActive();
            framePipeline.streamDriver().onSectionDirtyWithNeighbors(sx, sy, sz);
        }
    }

    /** Marks an inclusive 3D range of sections dirty. */
    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            lifecycleBus.markWorldActive();
            framePipeline.streamDriver().onSectionRangeDirty(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    /** Marks a section light-dirty upon client light propagation. */
    public void onLightUpdate(int sx, int sy, int sz) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            lifecycleBus.markWorldActive();
            framePipeline.streamDriver().onLightUpdate(sx, sy, sz);
        }
    }

    /** Marks the 3×3 chunk neighborhood biome-dirty upon client biome replacement. */
    public void onBiomesReplaced(int chunkX, int chunkZ) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            lifecycleBus.markWorldActive();
            framePipeline.streamDriver().onBiomesReplaced(chunkX, chunkZ);
        }
    }

    /**
     * Evicts an unloaded chunk column across all lifecycle participants via {@link
     * ClientLifecycleBus}.
     */
    public void onChunkUnload(int chunkX, int chunkZ) {
        if (!closed) {
            lifecycleBus.onChunkUnload(chunkX, chunkZ);
        }
    }

    /**
     * Retains unloading chunks within VoxelC's 128-chunk {@code .vclod} horizon or hard-evicts
     * beyond it.
     */
    public void onChunkUnload(ClientLevel level, LevelChunk chunk) {
        if (!closed && chunk != null && graphicsPort.isVulkanBackendActive()) {
            framePipeline.onLiveChunkUnloading(level, chunk, lifecycleBus::onChunkUnload);
        }
    }

    /**
     * Read-only pre-teleport column-atomic {@code L1} archive hook (never evicts live {@code L0}
     * slots).
     */
    public void onChunkPreTeleportArchive(ClientLevel level, LevelChunk chunk) {
        if (!closed && chunk != null && graphicsPort.isVulkanBackendActive()) {
            framePipeline.onLiveChunkPreTeleportArchive(level, chunk);
        }
    }

    /** Tears down per-world GPU/sky/camera state idempotently via {@link ClientLifecycleBus}. */
    public void onWorldUnload() {
        if (!closed) {
            lifecycleBus.onWorldUnload();
        }
    }

    /**
     * Proactively pre-warms nearby {@code L4} skeleton pages as soon as the initial chunk center
     * packet lands.
     */
    public void onInitialViewCenter(int chunkX, int chunkZ) {
        if (!closed && graphicsPort.isVulkanBackendActive()) {
            framePipeline.prefetchHorizonSkeletonAt(chunkX, chunkZ);
        }
    }

    /** Synchronously resets GPU state when Minecraft switches or clears the client level. */
    public void onClientLevelChanged(ClientLevel level) {
        if (closed) {
            return;
        }
        lifecycleBus.onWorldUnload();
        if (level != null) {
            if (graphicsPort.isVulkanBackendActive()) {
                framePipeline.switchVclodWorldScope(resolveWorldScopeId(level));
            }
            lifecycleBus.markWorldActive();
        }
    }

    private static String resolveWorldScopeId(ClientLevel level) {
        String worldName = "default";
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                var sp = mc.getSingleplayerServer();
                if (sp != null) {
                    Path saveDir =
                            sp.getWorldPath(LevelResource.ROOT)
                                    .toAbsolutePath()
                                    .normalize()
                                    .getFileName();
                    String folderId =
                            (saveDir != null && !saveDir.toString().isBlank())
                                    ? saveDir.toString()
                                    : sp.getWorldData().getLevelName();
                    worldName = "sp_" + folderId;
                } else if (mc.getCurrentServer() != null && mc.getCurrentServer().ip != null) {
                    worldName = "mp_" + mc.getCurrentServer().ip;
                }
            }
        } catch (Throwable _) {
            // Headless unit test without live Minecraft client.
        }
        String dimId =
                (level.dimension() != null && level.dimension().identifier() != null)
                        ? level.dimension().identifier().toString()
                        : "overworld";
        return worldName + "__" + dimId;
    }

    /** Closes runtime resources when Vanilla's level renderer closes. */
    public void onRendererClose() {
        close();
    }

    /** Returns whether {@code F10} Diff View comparison mode is active. */
    public boolean isDiffCompareActive() {
        return VoxelCControlController.isDiffCompareActive(controller.viewMode(), config);
    }

    /** Returns whether Vanilla terrain rendering should currently be suppressed. */
    public boolean isVanillaTerrainRenderSuppressed() {
        if (closed || !framePipeline.isTerrainReadyForTakeover()) {
            return false;
        }
        if (isDiffCompareActive()) {
            return false;
        }
        return controller.isVanillaSuppressionEffective();
    }

    /** Returns whether Vanilla sky/cloud passes should be suppressed in shaded modes. */
    public boolean isGpuSkyCloudsSuppressed() {
        return controller.viewMode().isShaded() && isVanillaTerrainRenderSuppressed();
    }

    /** Returns whether Vanilla cloud rendering should be suppressed. */
    public boolean isVanillaCloudsSuppressed() {
        return isGpuSkyCloudsSuppressed()
                || (!closed
                        && controller.viewMode().isOverlay()
                        && framePipeline.isTerrainReadyForTakeover());
    }

    /** Returns whether Vanilla first-person hand drawing should be suppressed. */
    public boolean isVanillaHandRenderSuppressed() {
        return controller.viewMode().isEnabled() && isVanillaTerrainRenderSuppressed();
    }

    /** Formats and appends VoxelC compact F3 lines to the right-hand debug column. */
    public void appendRightF3Lines(List<String> rightColumnLines, ToIntFunction<String> fontWidth) {
        Objects.requireNonNull(rightColumnLines, "rightColumnLines");
        Objects.requireNonNull(fontWidth, "fontWidth");
        List<String> rawLines = buildRawHudLines();
        List<String> padded = F3LinePadder.padLines(rawLines, fontWidth);
        if (!rightColumnLines.isEmpty()) {
            rightColumnLines.add("");
        }
        rightColumnLines.addAll(padded);
    }

    private List<String> buildRawHudLines() {
        CompactF3HudFormatter.CompactHudSnapshot snapshot = framePipeline.buildCompactHudSnapshot();
        return CompactF3HudFormatter.buildHudLines(
                snapshot, config.getBool(ConfigKey.DETAILED_F3_MODE));
    }

    /**
     * Clears pending paced-redraw tracking when Vanilla compiles a section in {@code OFF}/{@code
     * F10}.
     */
    public void onVanillaSectionCompiled(SectionPos sectionPos) {
        if (!closed) {
            sectionCompileHooks.onVanillaSectionCompiled(sectionPos);
        }
    }

    /** Returns whether Vanilla section mesh compilation should return empty results. */
    public boolean isVanillaCompileShortCircuited() {
        return sectionCompileHooks.isVanillaCompileShortCircuited();
    }

    /**
     * Builds empty Vanilla section compile results while still tracking visibility for occlusion
     * recovery.
     */
    public SectionCompiler.Results compileLightweightResults(
            SectionPos sectionPos, RenderSectionRegion region) {
        return sectionCompileHooks.compileLightweightResults(sectionPos, region);
    }

    /** Captures quad particle submissions into Stream 2 if active. */
    public boolean captureParticles(List<QuadParticleFeatureRenderer.Submit> submits) {
        return dynamicCaptureSession.captureParticles(submits);
    }

    /**
     * Returns a Stream 2 suppressing consumer for {@code renderer}/{@code renderType}, or {@code
     * null}.
     */
    public VertexConsumer tryCaptureSuppressed(FeatureRenderer<?> renderer, RenderType renderType) {
        return dynamicCaptureSession.tryCaptureSuppressed(renderer, renderType);
    }

    /** Wraps {@code original} in a Stream 2 tee consumer when tee capture is active. */
    public VertexConsumer wrapTeeIfActive(
            FeatureRenderer<?> renderer, RenderType renderType, VertexConsumer original) {
        return dynamicCaptureSession.wrapTeeIfActive(renderer, renderType, original);
    }

    /** Flushes the active Stream 2 dynamic batch consumer. */
    public void flushDynamicBatch() {
        dynamicCaptureSession.flushCurrentBatch();
    }

    /**
     * Returns whether the attached dev debug extension currently engages deterministic Pose Lock.
     */
    public boolean isPoseLockActive() {
        return debugExtension.isPoseLockActive();
    }

    public ChildJvmMcaBakerLauncher mcaBakerLauncher() {
        return mcaBakerLauncher;
    }

    /**
     * Resolves the canonical {@code baker_state} directory for the active singleplayer world
     * ({@code selectedWorldFolderId == null}) or a selected save folder ID on {@code
     * SelectWorldScreen}, ensuring each world's pre-bake progress bar stays strictly isolated.
     */
    public Path resolveOfflinePreBakeWorkDir(String selectedWorldFolderId) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return null;
        }
        Path scopeCacheDir;
        if (mc.getSingleplayerServer() != null) {
            scopeCacheDir = framePipeline.vclodDiskCache().activeCacheDir();
        } else {
            if (selectedWorldFolderId == null || selectedWorldFolderId.isBlank()) {
                return null;
            }
            String overworldDim = Level.OVERWORLD.identifier().toString();
            String rawScope = "sp_" + selectedWorldFolderId + "__" + overworldDim;
            scopeCacheDir = framePipeline.vclodDiskCache().scopeCacheDir(rawScope);
        }
        return scopeCacheDir != null ? scopeCacheDir.resolve("baker_state") : null;
    }

    /**
     * Exports {@code BakeDictionary.bin} for the active or selected singleplayer world and starts
     * (or resumes) the isolated child-JVM {@code .mca} pre-baker (with automatic 1-thread
     * pause-only fallback).
     *
     * @param selectedWorldFolderId non-null save folder ID when invoked from {@code
     *     SelectWorldScreen}, or {@code null} when invoked from in-world {@code PauseScreen}
     */
    public String startOfflineMcaPreBake(String selectedWorldFolderId) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return "Minecraft client unavailable.";
        }
        Path gameDir = mc.gameDirectory != null ? mc.gameDirectory.toPath() : Path.of(".");
        Path regionDir;
        Path scopeCacheDir;
        Path worldRoot = null;
        if (mc.getSingleplayerServer() != null) {
            regionDir = resolveActiveSingleplayerRegionDir(mc);
            scopeCacheDir = framePipeline.vclodDiskCache().activeCacheDir();
        } else {
            if (selectedWorldFolderId == null || selectedWorldFolderId.isBlank()) {
                return "Select a singleplayer world in the list first.";
            }
            worldRoot = gameDir.resolve("saves").resolve(selectedWorldFolderId);
            regionDir = resolveDimensionRegionDir(worldRoot, "minecraft", "overworld");
            String overworldDim = Level.OVERWORLD.identifier().toString();
            String rawScope = "sp_" + selectedWorldFolderId + "__" + overworldDim;
            scopeCacheDir = framePipeline.vclodDiskCache().scopeCacheDir(rawScope);
        }
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return "Could not find .mca region directory for target world.";
        }
        Path inboxDir = scopeCacheDir.resolve("inbox");
        Path workDir = scopeCacheDir.resolve("baker_state");
        Path dictFile = workDir.resolve("BakeDictionary.bin");
        long packHash =
                resourcePackAssets.blockMaterials().computeResourcePackHash()
                        ^ VclodCodec.MACRO_GEOMETRY_ABI_SALT;
        // Must match VclodRegionDiskCache.ensurePyramidStore -> scope.resourcePackHash exactly
        // (VALID, not STALE).
        long opticalHash = packHash;
        try {
            BakeDictionaryExporter.exportToFile(
                    dictFile, mc.level, resourcePackAssets, packHash, opticalHash);
        } catch (IOException ex) {
            return "Failed to export BakeDictionary.bin: " + ex.getMessage();
        }
        int camCx;
        int camCz;
        if (mc.player != null) {
            camCx = mc.player.blockPosition().getX() >> 4;
            camCz = mc.player.blockPosition().getZ() >> 4;
        } else {
            int[] offlineCenter =
                    ChildJvmMcaBakerLauncher.resolveOfflineWorldCenterChunk(worldRoot);
            camCx = offlineCenter[0];
            camCz = offlineCenter[1];
        }
        int serverRd =
                mc.getSingleplayerServer() != null
                        ? mc.getSingleplayerServer().getPlayerList().getViewDistance()
                        : 0;
        boolean hasSky = mc.level == null || mc.level.dimensionType().hasSkyLight();
        ChildJvmMcaBakerLauncher.LaunchRequest req =
                new ChildJvmMcaBakerLauncher.LaunchRequest(
                        gameDir,
                        regionDir,
                        dictFile,
                        inboxDir,
                        workDir,
                        mcaBakerLauncher.configuredThreads(),
                        camCx,
                        camCz,
                        VclodV5Codec.MAX_PYRAMID_DISK_RADIUS_CHUNKS,
                        serverRd,
                        hasSky,
                        packHash,
                        false);
        ChildJvmMcaBakerLauncher.LauncherStatus st =
                mcaBakerLauncher.startOrResume(req, () -> mc.level == null || mc.isPaused());
        return "Pre-baker started (" + st.mode() + ", " + st.state() + ").";
    }

    private static Path resolveActiveSingleplayerRegionDir(Minecraft mc) {
        if (mc.getSingleplayerServer() == null) {
            return null;
        }
        Path worldRoot = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT);
        String dimNamespace = "minecraft";
        String dimPath = "overworld";
        if (mc.level != null
                && mc.level.dimension() != null
                && mc.level.dimension().identifier() != null) {
            dimNamespace = mc.level.dimension().identifier().getNamespace();
            dimPath = mc.level.dimension().identifier().getPath();
        }
        return resolveDimensionRegionDir(worldRoot, dimNamespace, dimPath);
    }

    /**
     * Resolves a dimension's {@code .mca} {@code region/} directory across both MC 26.3+ unified
     * dimension storage ({@code dimensions/<namespace>/<path>/region}) and legacy pre-26.x layouts
     * ({@code region}, {@code DIM-1/region}, {@code DIM1/region}).
     */
    public static Path resolveDimensionRegionDir(
            Path worldRoot, String dimNamespace, String dimPath) {
        if (worldRoot == null) {
            return null;
        }
        Path root = worldRoot.toAbsolutePath().normalize();
        String ns = (dimNamespace != null && !dimNamespace.isBlank()) ? dimNamespace : "minecraft";
        String path = (dimPath != null && !dimPath.isBlank()) ? dimPath : "overworld";
        Path modern = root.resolve("dimensions").resolve(ns).resolve(path).resolve("region");
        if (Files.isDirectory(modern)) {
            return modern;
        }
        if ("minecraft".equals(ns)) {
            if ("the_nether".equals(path)) {
                Path legacyNether = root.resolve("DIM-1").resolve("region");
                if (Files.isDirectory(legacyNether)) {
                    return legacyNether;
                }
            } else if ("the_end".equals(path)) {
                Path legacyEnd = root.resolve("DIM1").resolve("region");
                if (Files.isDirectory(legacyEnd)) {
                    return legacyEnd;
                }
            } else if ("overworld".equals(path)) {
                Path legacyOverworld = root.resolve("region");
                if (Files.isDirectory(legacyOverworld)) {
                    return legacyOverworld;
                }
            }
        }
        return modern;
    }

    @Override
    public void close() {
        mcaBakerLauncher.close();
        if (!closed) {
            closed = true;
            if (VoxelCApi.textureRegistry() == tierATextureCoordinator) {
                VoxelCApi.resetTextureRegistry();
            }
            debugExtension.close();
            // Halt async texture compilation threads before framePipeline destroys Tier-A Vulkan
            // pools & VMA.
            tierATextureCoordinator.close();
            framePipeline.close();
            graphicsPort.close();
        }
    }
}
