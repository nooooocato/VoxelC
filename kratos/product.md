# VoxelC Product Reality & Taste Anchor

## 1. 当前现实（`[Live]`）
<!-- 按当前能力快照覆写维护，不按 Track 流水账追加 -->
- **解决的核心问题**：面向 **Minecraft 26.3** 原生 **Renderpearl** Vulkan 1.2+ 后端（Java 25 + Fabric）的计算软光栅体素渲染引擎模组（`dev.voxelc`，MIT 许可），以统一 64-bit `VisBuffer64` 双路径计算光栅器、`.vclod5` 多级视距金字塔、5 级硬件硅片路由与单套可组合 Slang 光影包架构，兼顾桌面 IMR 与移动 TBDR GPU。
- **目标用户与运行环境**：Minecraft 26.3 Fabric 玩家、单套 Slang 光影包作者与图形开发者；要求支持 `shaderInt64` 与 `shaderBufferInt64Atomics` 的 Vulkan 1.2+ GPU 与 JDK 25。
- **已上线核心能力**：
  - `[Live]` **双路径计算软光栅与 4 层 K-Buffer 半透明**：`8×4` 交错 `VisBuffer64`（无限 `revZ24 + 40-bit VisPayload`）、微面片 `InterlockedMax` 快路径 + `32×32` 0-atomic 共享内存分块光栅与动态热点拆分、`MacroBlockMask` 零采样 Cutout、`BC7/BC4` KTX2 双层纹理、延迟着色 4 层 K-Buffer 半透明（近中距 LOD 0 原版通透海洋水体平滑收敛至 LOD 1+ 实心宏水并自然午夜压暗）与统一 `HandTileRoi` 第一人称手渲染。
  - `[Live]` **三流几何与 `LOD 0..4`（`512c`）闭合体素金字塔**：`Stream 0`（8 B 贪心实心体素 + 无泄漏平滑光照 + `SizeClassSlabAllocator` Arena V3 + 1-Slice 嵌套单调 `LOD 0..4` + 望远镜两级变焦 + 异步可见性反馈 + FFM mmap `.vclod5` + `fine1m` 原地折叠降级 `2m` + `512c` 高空静默 + 纯 JDK 子 JVM `.mca` 离线预烘）、`Stream 1`（80 B 静态非满格/流体/Cutout + Micro-LOD + `MacroCard16` 代理）、`Stream 2`（三缓冲动态实体/手/粒子 + Set 2 Bindless）。
  - `[Live]` **声明式 `RenderGraph`、Slang 光影 SDK 与热重载**：统一 `RenderGraph` + `RenderGraphExecutor` + `VulkanSync2`（含 `custom_colortex0..7` 预留槽）、冻结 `api/voxelc_api.slang` 与 `F9` 异步热重载（编译错自动回退默认管线）、F7–F10 热键（含实时原版对比视图）与平滑原版回退。
  - `[Live]` **10 模块解耦与全栈 Agentic 诊断/验真底座**：生产 8 模块（`voxelc-api` / `voxelc-schema` / `voxelc-lod` / `voxelc-texture` / `voxelc-shader-compiler` / `voxelc-core` / `voxelc-adapter` / 独立零入侵 `-javaagent` `voxelc-agent` + `:26300` Web Inspector & `/api/shader-isa`）+ 2 个 dev-only 闭环调试模块（`voxelc-debug-core` / `voxelc-debug-fabric`，发布包 `0 B`）+ `tools/VoxelCDebugCli.java`（JBR DCEVM `hot-reload`、`hot-eval`、JSON 场景回归、`diagnose`/`compare`/`xray`/`frame-audit`、`.voxelc-repro`、`L1.5 replayTrace` 与分域自动升级/防偷跑验签的四轨 `e2a-plan`/`e2a-run`/`e2a-live`/`verify-verdict`）。

## 2. 品味基线（说人话，无法量化但要守住的审美与体感）
<!-- 保持 5-10 条锐利人话；仅限人类编辑或拍板增删；由 scripts/check-ledger.mjs 校验 SHA-256 防篡改 -->
- **真机与驱动 ISA 说话，禁闭卷玄学**：优化与验真严格遵循 `Live ms > PMU > Driver ISA > ptxas > SPIR-V`；生产配置下死守 `0 B LocalMem` 与 `0` Spill，绝不靠关特性或降画质掩盖寄存器溢出。
- **单一画布与单套光影**：地形、实体、第一人称手与流体走同一套 `VisBuffer64` / `CanvasSurface` 窄腰，绝不分裂双渲染管线或逼光影作者写两套体系。
- **热路径零分配，跨边界零暗语**：每帧/每象限热循环保持 DOD 平铺零堆分配；跨模块接口用强类型值对象与穷举表，让非法状态无法编译。
- **诚实门禁与物理隔离**：拒绝 GC 扣除与 45 FPS 糊弄放行；`VVL`/`SyncVal` 正确性通道永远与无扰动性能采样通道物理隔离，未实测字段诚实报 `null`/`n/a`。
- **零附加开销与优雅退路**：`voxelc-agent` 未挂载时零分配零线程；发布 JAR 严守 `0 B` 调试代码；缺特性、编译错或帧异常清晰落日志并无缝退回原版不崩客户端。
- **克制抽象与 Zero Bonsai**：不为 `[Horizon]` 预埋无调用空壳，新抽象当轨接通并清掉旧路径；触及 `>= 1,000L` 有状态核心前先拆纯求解器（`>= 1,500L` 核心控制器守净 LOC `<= 0`）。
- **机械拦截吃掉文档口号**：能写进 `ArchitectureBoundaryGuardTest`、SPIR-V ABI 契约、PMD 阻断与 `check-ledger` 的红线，直接交机器拦，不靠文档反复复读。
