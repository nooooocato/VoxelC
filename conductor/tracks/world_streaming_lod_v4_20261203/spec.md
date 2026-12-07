# Specification: Priority 3 — Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD (`0..5`), Toroidal `Sampler3D` Clipmap Volume & Async DMA Streaming (`v4`)

**Track ID:** `world_streaming_lod_v4_20261203`  
**Track Type:** Core Canvas Feature + Architectural Refactor  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-03]`, `[DEC-20261207-05]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** `track0_anti_bloat_sanitization_20261207`, `stage1_tile_dispatch_and_blit_opt_20261206` (`40-bit VisBuffer64 = revZ24 + 22b/16b`, runtime `maxResidentSections` decoupling, `LOD`-scaled 3-FMA `BLIT_VOXEL` solver), and `dual_tier_texture_contract_p0_20261204` Phase 3/4 (in-place `Set 0 [9, 14]` macro-masks, `BC7/BC4` KTX2).  
**Priority:** **Priority 3** — Executes **ahead of** `Stage 2` and `Stage 3` to weld shut the 128–256 chunk zero-drop "Photoshop 1.0" voxel canvas within an 8 GB VRAM envelope.

## 1. Overview
This track closes VoxelC's foundational world canvas—eliminating missing-section upload loss, heap retention spikes, and `TreeMap` flight fragmentation while unlocking 64–256+ chunk Clipmap horizons, dedicating dual-sampler (`LINEAR` + `MAX`) `Sampler3D` TMU silicon to a dynamic-sun-relightable toroidal `ClipmapVolume3D` (`Set 0 bindings 18..19`), and offloading PCIe uploads onto Mojang Renderpearl's idle `VulkanDevice.transferQueue()`:

1. **Strict 1:1 `22b/16b` Slot Invariance & Monotonic `worldFrame16` Modify Stamps (`[DEC-20261207-02]`)**: Consume Stage 1's `22-bit ownerSlot` + `16-bit localIndex` (`0` multi-slot splitting) and seed monotonic `VmaVulkanRuntime.worldFrame16` into `SectionMeta.+28 packedModifyStamps` (`geoModifyFrame16 | (lightModifyFrame16 << 16)`) so `#4 Stage 2` consumes it with zero Arena V3 edits.
2. **Unified `BlockStateDescriptorTable` & Micro-LOD V3 Continuity**: Consolidate block properties (`ModelPrototype`, `lodProfileId`, `opaqueRatio` from `P4` `MacroBlockMaskBaker`, `lightEmission`, fluid/tint flags, and `lodProxyMaterialId`) in `voxelc-core`.
3. **8GB-Safe `SizeClassSlabAllocator` Arena V3 (`<= 1.8 GiB` Ceiling) & Zero-Leak `LOD 0` `uLightGridWords`**: Replace `TreeMap` with $O(1)$ `2^n` slabs (`0` external fragmentation), decouple `80B` Stream-1 capacity from `8B` Stream-0, enforce an **8 GB GPU total Arena V3 + 3D Volume cap (`<= 1.8 GiB`)**, and **retain zero-leak `Set 0 binding 10 uLightGridWords` (`NonWritable -> LDG.E.CI`) for near-field `LOD 0` smooth light** (avoiding 1-block cave-ceiling 3D trilinear sunlight leaks and saving `32–191 MiB` VRAM, paired with Stage 1 far-field 1-tap & `#4 Stage 2` `4B/px uLightHistory`).
4. **Toroidal Dual-Sampler `uClipmapVolume3D` (`Set 0 bindings 18..19`, `24 MiB`) & Host `transferQueue()` Async DMA (`[DEC-20261207-01]`)**:
   - Append **`Set 0 binding 18 = uClipmapVolume3D`** (`R8G8B8A8_UNORM` `VK_FILTER_LINEAR`, `6` cascades × `128×64×128` = `24 MiB`, Far-Lands-safe integer section wrap `camSection & (volSecDim - 1)` + `>= 1`-texel cleared guard band, refreshed by an amortized `1-cascade/frame` `~0.03 ms` GPU `PREPARE` relight from compact `(albedo, skyVis, emit)` data when `|ΔsunAngle| > 2°`) and **`Set 0 binding 19 = uClipmapVolume3DMax`** (`VK_SAMPLER_REDUCTION_MODE_MAX` sharing the exact same `VkImageView`, `0 B` extra VRAM, `SET0_BINDING_COUNT = 20`).
   - Drive Renderpearl's idle `public VulkanQueue VulkanDevice.transferQueue()` (`0` new Mixins) guarded by **single-queue handle-aliasing check (`transferQueue != graphicsQueue`)**, **`worldEpoch` + `timelineSemaphore` portal/dimension-switch fencing**, and `VulkanSync2` Release/Acquire QFOT barriers.
5. **Event-Driven COW World Streaming, `SectionCompilerMixin` `cir` Preservation, `F10` LOD Masking & `.vclod` LZ4 Cache**: Strip parasitic `region` extraction from `SectionCompilerMixin` **while retaining its `cir` Vanilla `SectionCompiler.compile()` suppression** (preventing Vanilla CPU/VBO double-meshing during `SHADED` play, releasing cleanly on `F8 -> OFF` & `F10`), clamp/mask `Clipmap LOD >= 1` rings during `F10` Vanilla Diff View (`diffCompare == true`), and flush `.vclod` `WriteBehindCacheFlusher` on world unload/quit.

## 2. Functional Requirements

### FR-1: 64B `SectionMeta` V4, 1:1 `22b/16b` Slot Mapping, `worldFrame16` Stamps & Dual-PSO LOD Scaling
- Seed monotonic `uint16` `worldFrame16` in `VmaVulkanRuntime` and stamp `SectionMeta.+28 packedModifyStamps` on every geometry upload, slot recycle, Clipmap LOD swap, and `updateSectionLighting` call (`1:1` `ownerSlot` mapping up to `65,536` quads/slot).
- Scale section basis vectors `stepX/Y/Z` in `quad_setup.slang` and AABBs in `quad_setup_general.slang` by `float(1u << unpackSectionLod(meta))`; add blue-noise dither cross-fade and `biomePaletteSlot == 0xFFFFFFu` fallback in `blit_voxel.slang`.

### FR-2: Unified `BlockStateDescriptorTable` & Micro-LOD V3 Continuity (`voxelc-core` + `voxelc-adapter`)
- Bake dense palette-indexed `BlockStateDescriptorTable` on resource reload (fusing `BlockMaterialRegistry`, `VanillaModelPrototypeScanner`, `MicroLodGsonLoader`, and `P4` `MacroBlockMaskBaker` `opaqueRatio`), guaranteeing seamless `LOD 0 <-> LOD 1..5` foliage/water/glass transitions.

### FR-3: 8GB-Bounded `SizeClassSlabAllocator`, `Set 0 [18..19]` `ClipmapVolume3D` & `worldEpoch`-Fenced Async DMA
- **`SizeClassSlabAllocator` & `<= 1.8 GiB` 8GB VRAM Cap**: $O(1)$ `2^n` slabs (`64..65,536` quads, `0` external fragmentation), decoupled Stream-0 / Stream-1 / `LightGrid` / `BiomePalette` capacities (`AdaptiveParameterSolver` enforcing `<= 1.8 GiB` total Arena V3 + 3D Volume footprint on 8 GB GPUs), and LOD-weighted high-water guards protecting near `LOD 0` sections.
- **`Set 0 [18..19]` Toroidal `ClipmapVolume3D` (`SET0_BINDING_COUNT = 20`)**: Bind `18 = uClipmapVolume3D` (`LINEAR`) and `19 = uClipmapVolume3DMax` (`MAX` reduction sharing the same `24 MiB` `R8G8B8A8_UNORM` `VkImageView`, `< 48 KB/frame` dirty toroidal slice updates using integer `camSection & (volSecDim - 1)` wrap + cleared 1-texel guard band + amortized `~0.03 ms` sun-change relight).
- **Host `VulkanDevice.transferQueue()` Async DMA + Portal Safety**: Verify `transferQueue.vkQueue().address() != graphicsQueue.vkQueue().address()` (falling back to main-thread `RingStagingBelt` when aliased); tag DMA batches with `worldEpoch`, drop stale jobs, and fence `timelineSemaphore` before `resetWorld()` slab reuse so cross-dimension portal transitions never corrupt spawn chunks; emit `VulkanSync2` Release/Acquire QFOT barriers.

### FR-4: Authoritative Event-Driven COW Streaming, `SectionCompilerMixin` `cir` Guard & Stateless `CameraView`
- Drive `ChunkResidencyTable` and `WorldStreamingScheduler` via `long` dirty coordinates + main-thread COW `PalettedContainer.copy()` `VoxelSectionSnapshot` DTO pushes (`0` retained `RenderSectionRegion` heap objects, `VelocityPredictor`, Coarse-Before-Fine).
- Remove parasitic `region` extraction & `MissingSectionVisitor`, **retaining `SectionCompilerMixin` `cir` Vanilla compile cancellation** when VoxelC is active (`OFF`/`F10` restores Vanilla rebuilds); mask `LOD >= 1` Clipmap rendering when `F10` `diffCompare == true`; parameterize `SectionVisibilityTraverser` over stateless `CameraView`.

### FR-5: Multi-Scale Clipmap Voxel LOD (`LOD 0..5`) & `.vclod` LZ4 SSD-Safe Disk Cache
- Deliver `LOD 0..5` (`1m..32m`) `>= 2`-chunk hysteresis rings + surface-preserving `MacroVoxelDownsampler`, and LZ4 `.vclod` region cache with 4-layer SSD wear protection + deterministic flush on `onWorldUnload` / client shutdown.

## 3. Acceptance Criteria
1. 64B `SectionMeta` (`+28 packedModifyStamps` via `worldFrame16`), 1:1 `22b/16b` slot addressing, `Set 0 [18..19]` dual-sampler `uClipmapVolume3D` (Far-Lands `±30,000,000` toroidal wrap jitter `< 1e-5`, amortized sun relight), and `0/0` spill + `Local Memory == 0 B` gates pass cleanly.
2. `SizeClassSlabAllocator` sustains 100,000+ flight cycles with `0` external fragmentation while total Arena V3 + 3D Volume VRAM stays `<= 1.8 GiB` on 8 GB GTX 1070; rapid Nether/Overworld portal switches under active `transferQueue()` DMA pass VVL with `0` hazards and `0` chunk corruption; Vanilla `SectionCompiler` performs `0` redundant background compiles in `SHADED` mode, and `F10` Diff View masks `LOD >= 1` cleanly.
3. **128-Chunk Playable Canvas Go/No-Go Gate (`[DEC-20261207-03]`)**: Live GTX 1070 test (`runClientVvl` / `runClientWithAgent` + `liveGpuCheck`) at **128-chunk render distance during 10 minutes of continuous elytra flight** achieves **`0` missing sections, `0` slab stalls, `0` VVL errors, `0` VMA leaks, and 1440p `1% Low >= 60 FPS`**.
