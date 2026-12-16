# Track L-2 Implementation Plan: Unified `SectionVisualIR`, `D0..D7` Decoration Bakery & Clean `CanvasSurface.baseAlbedo`

- **Track ID**: `lod_decoration_ir_and_clean_canvas_surface_l2_20261216`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, 2–3 tight Phases, `<= 6` milestones, fast outside judges, clean-context E2A, sequential 4-Lane Real-GPU discipline)*
- **Parallel Execution Note**: Prerequisite `L-0`. Executes safely in parallel with `T-1`, `L-1a`, and `L-1b` Wave 1-C via strictly disjoint file ownership (`:voxelc-schema` flags/dict, `:voxelc-lod/{ir,deco}`, `BlockStateDescriptorBaker`/`BakeDictionaryExporter`, `v2_types.slang`/`blit_voxel.slang`).

---

## Phase 1: Unified `SectionVisualIR`, `BakeDictionary` v3 (`DecoArchetype` + `connMask` Parity) & `D0..D7` Decoration Bakery

- [x] Task: Unify online (`CowSectionSnapshot`) and offline (`McaPureJdkDecoder`) section ingestion onto canonical `SectionVisualIR` (`:voxelc-lod/ir`) and atomically retire `HorizonColumnSample` allocations.
  - Write failing L0 parity tests in `:voxelc-lod:fastTest` asserting bit-identical extracted geometry and optical state between online (`CowSectionSnapshot`-backed) and offline (`McaPureJdkDecoder`-backed) `SectionVisualIR` inputs.
  - Implement pure-JDK `SectionVisualIR` in `:voxelc-lod/ir`, wire `CowSectionSnapshot` and `McaPureJdkDecoder` through it into `CanonicalColumnSectionCarrier`, and delete `HorizonColumnSample` + all dead `HorizonColumnSample.Consumer` plumbing in the same atomic commit.
  - Verify `:voxelc-lod:fastTest` (`< 1 s`), `:voxelc-adapter:fastTest`, and `ArchitectureBoundaryGuardTest` (`:voxelc-lod` zero Vulkan/MC/LZ4 imports).

- [x] Task: Upgrade `BakeDictionary.bin` v2 -> v3 (`DecoArchetype` in `flags64[63:36]`, `0 B/state` bloat) and fix `connMask` online/offline parity (`BakeDictionaryExporter` -> `MacroStream1ProxyExtractor`).
  - Write failing L0 tests covering `BakeDictionaryCodec` v3 round-trip (`0 B/state` size parity vs. v2, `opticalPolicyHash` bump), `DecoArchetype` packing in `BlockStateFlagBit` `[63:36]`, wall `"low"`/`"tall"` & redstone `"side"`/`"up"` `extractHorizontalConnMask`, and `MacroStream1ProxyExtractor` preserving fence/wall/redstone connectivity across unloaded MP RD-edge air halos.
  - Extract pure stateless `DecoArchetypeClassifier` alongside `BlockStateDescriptorBaker` (`>= 1,000L` extraction discipline), upgrade `BakeDictionaryCodec` to v3, fix `BakeDictionaryExporter.extractHorizontalConnMask`, and wire `BakeDictionaryCodec.specConnectionMask` into `MacroStream1ProxyExtractor`.
  - Verify `:voxelc-schema:fastTest`, `:voxelc-lod:fastTest`, and `:voxelc-adapter:fastTest`.

- [x] Task: Implement `D0..D7` budget-safe decoration bakery routing (`:voxelc-lod/deco`) preserving `STATIC_GENERAL_QUAD = 640 MiB` and `LOD12_GENERAL_QUAD_CAP` (`1.50M`).
  - Write failing L0 tests verifying: `D0` live 80B BSK (`Stream1BskRules`) + 4-shell leaves unchanged; `crops`/`carpets`/`snow`/`moss` routed strictly to Stream-0 (`0 B` in `STATIC_GENERAL_QUAD`); open-sky 1D chain-merged (`maxSpan=16`) `rails` & `redstone dust` emitted as `P1` `MacroCard16` strictly on `G1` (`<= 24` cards/chunk, `0` on `G2..G5`); and `D3..D7` absorbed into surface optical/emissive attributes + sparse Stream-2 beacons (`0` extra Stream-1 geometry).
  - Implement `D0..D7` routing across `:voxelc-lod/deco`, `MacroStream1ProxyExtractor`, `MacroCellAggregator`, and `MacroSectionMesher` while keeping `STATIC_GENERAL_QUAD = 640 MiB` untouched.
  - Verify `:voxelc-lod:fastTest`, `.\gradlew build`, and `npx jscpd < 3%`.

- [x] Task: Phase 1 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build`, `repoAtlas`, `coverageReport`, `npx jscpd < 3%`, execute clean-context E2A on Phase 1 pure-Java/IR/bakery diff, and record checkpoint `git note`).

---

## Phase 2: Clean Stage-3 `CanvasSurface.baseAlbedo`, Post-TMU `macroOpticalAux` & Visual Seam Sign-Off

- [x] Task: Separate unbaked `CanvasSurface.baseAlbedo` (`tex * biomeTint`), route `porosityAo2 -> ao` & `blk4 -> blockLight`, and pack post-TMU branchless ARGB8 `macroOpticalAux` in `v2_types.slang` & `blit_voxel.slang`.
  - Update shader contract tests (`Band1OpticalConvergenceContractTest`, `ShaderStructLayoutParityTest`) first to enforce: `0%` `FLAG_FLORA_SPLAT` / seabed Beer-Lambert / `porosityAo2` baked into `CanvasSurface.baseAlbedo`, HDR `emissive` strictly from `MaterialEntry.lightEmission` + Stream-2 beacons, and `macroOpticalAux` bit-alignment with `U3.5 uHorizonReliefShadow`.
  - Refactor `v2_types.slang` and `blit_voxel.slang` to emit 100% unbaked `baseAlbedo = tex * biomeTint`, route `porosityAo2 -> CanvasSurface.ao` and `blk4 -> CanvasSurface.blockLight`, and pack `macroOpticalAux` (`uint32`) strictly **post-TMU** via branchless ARGB8-in-place alignment + `unpackUnorm4x8ToFloat` (applying Pack-0 shading strictly downstream of `baseAlbedo`).
  - Verify `.\gradlew contractTest` (`ShaderStaticMetricsReportTest`: `BLIT_VOXEL <= 3,500` insts [`~3,498`], `<= 162` br [`162`], `<= 68` PTX regs [`+0`], `0/0` spills) and `.\gradlew gpuSmoke` (`BLIT_VOXEL <= 48` live GP104 VGPR, `0 B` LocalMem under `kEnableTierATextures=1`).

- [x] Task: Phase 2 Verification, Checkpoint & Final Phase Human E2E Sign-Off (Refer to `conductor/workflow.md` — verified `.\gradlew build`, `repoAtlas`, `coverageReport`, `npx jscpd < 3%`, sequential Real-GPU Lane 1 `gpuSmoke` [`48` live GP104 VGPR / `0 B` LocalMem / `0/0` spills], Lane 2 `T-1` clean-`baseAlbedo` & `L0 <-> L1..4` visual seam E2A probe [`waterDeltaE = 0.47`, `landDeltaE = 6.56`, `waterSeam maxDeltaY = 0.0000`], and Lane 4 `e2a-live`; checkpoint `git note` recorded).
