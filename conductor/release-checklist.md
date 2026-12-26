# Hotfix & Release Workflow

> Load this guide only when handling an urgent regression hotfix on `main`, configuring automated release CI, or cutting a release build. Daily development follows [conductor/workflow.md](workflow.md).

## Critical Bug / Regression Hotfix

1. Branch a clean hotfix from `main`.
2. Add a failing unit/contract test (or `.voxelc-repro` / `.vctrace` regression case) reproducing the defect.
3. Apply the minimal fix while preserving module and `VulkanSync2` boundaries.
4. Verify with change-scoped `fastTest` / `contractTest` / `gpuSmoke` and relevant live GPU lanes (Lanes 2–4).
5. Record the fix in `plan.md` (or the active track) and merge back cleanly.

## Pre-Release Checklist

- [ ] `.\gradlew build` passes (`L0 fastTest`, `L1 contractTest`, `L2 integrationTest`, `pmdBlocking`).
- [ ] Tier-1 pure-logic coverage (`.\gradlew coverageReport` -> `build/reports/atlas/coverage.md`) reviewed (`>80%` target radar; critical changed branches tested).
- [ ] 10-module + `tools/` decoupled `npx jscpd <= 1.5%` (prod+`tools/` blocking; tests observational) and `.\gradlew repoAtlas` reviewed.
- [ ] Native off-heap & VMA zero-leak checks (`DebugAllocator` / `gpuSmoke`) pass.
- [ ] Binary GPU struct ABI parity (`ShaderStructLayoutParityTest`) green.
- [ ] Release `voxelc.jar` verified across all 3 OS targets (`windows` x64, `linux` x64, `macos` arm64 via `-Pvoxelc.targetOs=...`) to contain **`0 B`** of dev-only `voxelc-debug-*` classes, bundled `net.jpountz.lz4.LZ4Factory`, matching target-OS `lwjgl-ktx` + `slang-java` natives (`ReleaseJarPurityTest` + zero-Loom `System.load` smoke), `SHA256SUMS.txt`, and zero machine-local paths or proprietary assets.
- [ ] Live GPU verification (`runClientVvl` / `runClientSyncVal` / `runClientWithAgent`) green on the target Minecraft + Fabric version.

## Release Steps

1. Merge the verified branch into `main`.
2. Tag the release version (e.g., `vX.Y.Z`).
3. Build the clean release artifact (`.\gradlew build`) and verify `0 B` debug-module leakage.
4. Publish release notes citing supported Minecraft/Fabric versions, GPU requirements, and known limitations.
