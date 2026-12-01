# Track 1 Specification: M1 Contracts, Binary Layouts & Slang Common Library

## Goal

Establish the clean-room foundational contracts for VoxelC across `voxelc-api` and `voxelc-core` with zero Minecraft, Fabric, LWJGL (in `voxelc-api`), or `voxelc-agent` coupling, verified by GPU-free JUnit 5 tests and SPIR-V `ArrayStride` binary assertions.

## Scope

### Phase 1 — `voxelc-api` SPI & Routing Contracts
- **Strict Dependency Rule**: JDK 25 stdlib only.
- **`DebugViewMode`**: 10 modes in exact cycle order (`OFF`, `SHADED`, `NORMAL_MATERIAL`, `REVERSED_Z_DEPTH`, `TILE_HEATMAP`, `SECTION_BOUNDARY`, `UV_AO`, `HIZ_PYRAMID`, `WIREFRAME`, `WHITE_AO`) with canonical `shaderModeId`, blit branch, depth-write, auto vanilla suppression, translucent dispatch flags, `"32x32"` heatmap label, and forward/backward cycle helpers.
- **`DiagnosticsSpi` Registry**: Supports both `ServiceLoader` discovery and explicit `premain` registration, defaulting to zero-allocation no-op singletons (`TelemetrySink`, `DetailedHudProvider`, `ControlHostBridge`, `GpuDiagnosticsReader` using `java.lang.foreign.MemorySegment`).
- **API Data Contracts**: `FrameTelemetryRecord`, `HardwareSnapshot`, `RenderStageId` (9 ordered stages), and `ShaderPackHookDescriptor`.

### Phase 2 — `voxelc-core` CPU/GPU Binary Layouts & Codecs
- Authoritative `std430` little-endian layouts matching `shaders/common/v2_types.slang`:
  - `PrimId` (32-bit, hard 14-bit `ownerSlot` ceiling `MAX_RESIDENT_SECTIONS = 16,384`) and 64-bit `VisBuffer` codec (`EMPTY_VIS_ENTRY = 0ULL`, monotonic Reversed-Z `InterlockedMax` ordering).
  - `QuadData` (8B), `EdgeEq` (16B), `TileWorkItem` (16B), `MaterialVariant` (24B), `MaterialEntry` (32B with `cutoutMaskId`), `DynamicAnimFrame` (32B), `SectionMeta` (48B), `CutoutAlphaMask` (64B), `GeneralQuad` (80B), `ShadingUniforms` (80B), `RasterQuad` (144B), `FrameUniforms` (256B with unified `MAX_RASTER_QUADS = 4,194,304`).
  - Auxiliary pool indexing (`LightGrid` 18x18x18 = 5,832B, `OccupancyBitmap` 512B, `BiomePalette` 1,024B).

### Phase 3 — Slang Common Library, Compiler & SPIR-V `ArrayStride` Verification
- 9 layered `shaders/common/*.slang` modules (`config`, `v2_types`, `visibility`, `packing`, `light_sampling`, `shading_common`, `quad_setup_common`, `quad_math`, `material_eval`) plus `shaders/api/voxelc_api.slang`.
- Legacy shader bug fixes baked in from day one: `decodeOct16Normal` dividing by `255.0`, `evalAoShade` `0.40 + 0.20 * aoVal`, CCW `unpackCornerAo`, unified `lightCoordsToLightmapUv`.
- `SlangShaderCompiler` targeting SPIR-V 1.5 (`spvGroupNonUniformBallot`, `spvGroupNonUniformQuad`, `spvInt64Atomics`) and `SpirvTestAssertions` in `testFixtures` verifying exact `ArrayStride` decorations (`8`, `16`, `24`, `32`, `48`, `64`, `80`, `144`) under both `USE_SHARED_INT64_ATOMICS=1` and `USE_SHARED_INT64_ATOMICS=0`.

## Quality Gates
- All GPU-free JUnit 5 tests pass via `./gradlew test`.
- `npx jscpd` duplication stays strictly below 3%.
- Zero `net.minecraft.*`, `com.mojang.*`, Fabric, or `voxelc-agent` imports in `voxelc-api` and `voxelc-core`.
- No machine-local paths or secrets committed.
