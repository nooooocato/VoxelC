# Product Guidelines — VoxelC

## Language, Branding & Open-Source Conventions
- **Primary Language**: English for all source code comments, Javadoc, technical documentation, commit messages, and `README.md`.
- **Bilingual Documentation**: Maintain a companion Chinese `README_zh.md` alongside `README.md`.
- **Attribution & URLs**: Author attribution `nocato`; repository and documentation URLs `https://github.com/nooooocato/VoxelC`; license **MIT**.
- **Repository Hygiene**: Never commit machine-local paths (e.g., local `JAVA_HOME`), secrets, credentials, or Minecraft proprietary assets.

## Architecture & Code Quality Principles
- **Strict Module Isolation**:
  - `voxelc-api` depends on JDK 25 stdlib only; `voxelc-schema` has zero external or internal module dependencies and never sits on `-Xbootclasspath/a`; `voxelc-lod` depends strictly on `voxelc-api`, `voxelc-schema`, and `slf4j-api`.
  - `voxelc-core` must never import `net.minecraft.*`, `com.mojang.*`, Fabric API, `voxelc-lod`, or `voxelc-agent`.
  - `voxelc-adapter` must never depend on `voxelc-agent`.
- **Single Source of Truth for GPU Binary Contracts**:
  - All `std430` struct layouts, bitfields, and descriptor bindings must match `shaders/common/v2_types.slang` and be guarded by automated SPIR-V `ArrayStride` and Java serialization tests.
- **Modularity, Cohesive Sizing & DRY**:
  - Do not enforce artificial file line-count caps or split cohesive single-purpose classes/shaders just to shrink line count; files `>= 800` lines (`600–799` watchlist) are surfaced in `build/reports/atlas/large-files.md` for `conductor-review`, while multi-responsibility god-methods/classes are refactored along clean domain seams (enforced at the method level via `methodReportLevel=80` in `Track 0`).
  - Consolidate shared shader math, packing, lighting, and quad setup under `shaders/common/`, and shared Vulkan dispatch/test fixtures under core utilities and `java-test-fixtures`.
  - Enforce decoupled 10-module + `tools/` `npx jscpd --threshold 1.5` duplication gate across production Java and Slang sources (`src/main` + `src/client` + `tools/`, derived from `settings.gradle`), with `src/test` + `src/testFixtures` reported observationally.
- **Zero-Allocation Hot Paths**:
  - Per-frame command recording, uniform uploads, dynamic quad collection, and no-op SPI hooks must avoid per-frame heap allocations and respect Vulkan `MemoryStack` frame limits.

## Telemetry, Diagnostics & User Experience
- **Honest Metrics**: Unmeasured GPU pass timings, unavailable occupancy counters, unset `heaviestTileId`, and `OFF`-mode GPU fields must serialize as JSON `null` and display as `n/a`, never coerced to `0`.
- **Zero Detached Overhead**: When `voxelc-agent` is not attached, core must allocate zero probe buffers, zero rolling telemetry rings, and zero HTTP server threads.
- **Graceful Fallback**: Unsupported backends, missing mandatory `shaderBufferInt64Atomics`, shader compilation errors, or uncaught frame exceptions must log clearly and restore vanilla rendering without crashing the client.
- **Ergonomic Controls**: Preserve responsive F7 (F3 detail toggle), F8 / Shift+F8 (view mode cycle), F9 (async shader reload), and F10 (vanilla suppression toggle), with pixel-width-aligned F3 HUD formatting.
