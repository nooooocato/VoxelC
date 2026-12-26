# VoxelC Hotfix & Release Checklist

> 处理 `main` 紧急回归热修、配置发布 CI 或打包 3-OS 发行 JAR 时加载；日常开发走 [PROTOCOL.md](../PROTOCOL.md)。

## 1. 紧急回归热修流程
1. 从 `main` 拉干净热修分支。
2. 先补实跑见红的失败复现单测/契约测试（或 `.voxelc-repro` / `.vctrace` / `tools/scenarios/*.json` 回归断言）。
3. 最小化修复根因，严守 10 模块隔离与 `VulkanSync2` 边界。
4. 跑变更面命中的 `L0`/`L1`/`gpuSmoke` 及对应 `L3` / `L3-perf` 真机通道，确认零回归后合回 `main`。

## 2. 发布前核验清单
- [ ] `npm run verify` 全绿（`check:ledger` + `lint:js` + `test:scripts` + `fastTest` + `contractTest` + `integrationTest` + `pmdBlocking*` + 生产源 `jscpd <= 1.5%`）。
- [ ] `node ./scripts/run-gradle.mjs coverageReport repoAtlas` 已审阅（Tier-1 纯逻辑覆盖率雷达 `> 80%`，新增关键分支已测，无未解释循环依赖）。
- [ ] 堆外内存与 VMA 零泄漏（`DebugAllocator` / `gpuSmoke`）通过，GPU 二进制 ABI（`ShaderStructLayoutParityTest`）全绿。
- [ ] 三平台发布包（`-Pvoxelc.targetOs=windows|linux|macos`）已验证：含 **`0 B`** `voxelc-debug-*` 字节、内嵌 `net.jpountz.lz4.LZ4Factory`、对应平台 `lwjgl-ktx` + `slang-java` 本地库（`ReleaseJarPurityTest` + 零 Loom `System.load` 冒烟）、`SHA256SUMS.txt`，零本机路径或专有资产。
- [ ] 目标 Minecraft 26.3 / Fabric 版本真机 4 轨（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `e2a-live` + `verify-verdict`）通过。

## 3. 发版步骤
1. 合入已验真分支至 `main` 并打版本标签（如 `vX.Y.Z`）。
2. 构建干净发布产物并复核 `0 B` 调试泄漏。
3. 发布说明标注支持的 Minecraft / Fabric 版本、Vulkan 1.2+ 硬需求（`shaderInt64` + `shaderBufferInt64Atomics`）及已知限制。
