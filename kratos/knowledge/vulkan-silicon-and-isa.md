# Vulkan Silicon Specialization, Cache Paths & Slang ISA Guardrails
<!-- Verified: 2026-12-27 | anchors: voxelc-core/src/main/resources/assets/voxelc/shaders/, voxelc-core/src/test/java/dev/voxelc/core/shader/ShaderStaticMetricsReportTest.java -->

## 1. 证据优先级（严禁倒置）
`Live Fixed-View GPU Pass ms` > `Nsight / RGP Hardware PMU` > `Live Vulkan Driver ISA (/api/shader-isa & gpuSmoke)` > `Offline ptxas / rga Trends` > `Static SPIR-V Counts`。
- 绝不拿离线 CUDA `ptxas` 占用率估算覆盖真实 Vulkan 驱动 ISA。

## 2. 5 级硬件硅片路由
- 级联顺序：`default -> tier (IMR_DESKTOP / TBDR_MOBILE / COMPUTE_HEADLESS) -> vendor -> arch -> chip`（`GpuProfileRegistry`），显式区分同代核心差异（如 `GP104 sm_61` 含硬件 `DP4A` + `96 KB` SM 共享内存/`48 KB` WG 上限 vs `GP100 sm_60`；`TU116` 无 Tensor 核心 vs `TU106`）。
- 静态预设始终与活体 Vulkan 特性位求交（`CapabilityEvaluator` / `clampProfile`）。

## 3. 物理电路与缓存通路铁律
- **常量广播（`LDC`）**：帧不变小 Uniform（`Set 0 [0..2]` 及未来 `[20]`）用 `ConstantBuffer<T>`（`VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER` + `VK_ACCESS_2_UNIFORM_READ_BIT`），走 1 周期 `LDC` 广播而非 `StructuredBuffer` `LDG`。
- **只读缓存（`LDG.E.CI` & `TLD.LZ`）**：只读 SSBO 标 `NonWritable` 走 `LDG.E.CI`；Set 1 只读图绑定为 `COMBINED_IMAGE_SAMPLER` + `Sampler2D.Load`（`TLD.LZ`，命中 `GP104` `24 KB` TEX/RO L1），禁用 `readonly RWTexture2D`（`SULD.P` 只走 L2）或裸 `Texture2D`。
- **专用 ALU vs 慢模拟**：
  - `raster_larrabee` 保持 0-atomic 32-bit SoA 共享内存，禁回退 `ATOMS.CAST.SPIN.64`。
  - `pack_u8`/`dot4add_i8packed` 经 `IPackedMath` 走 `4x8BitPacked` `DP4A`（`GP104+`，热循环禁 `DP2A` 或标量回退）。
  - 逐像素/逐面片热循环禁 64-bit 整乘（`~10–15` `XMAD`）与 32-bit `%`/`/`（`~15–20` 指令）；丢弃返回值时用 2 参 `InterlockedAdd`/`Max`（`RED.E`）。
  - pre-Volta `sm_61` 禁无 waterfall 保护的发散 `WaveActive*` 或 pre-Turing `WaveMatch`。

## 4. 活体驱动 ISA、LocalMem 与 Slang 编写纪律
- **预算红线**：热计算 Pass 目标 `<= 64` 活体 VGPR（`GP104` 50% Occupancy；Ampere+/RDNA2+ `<= 96`），AMD `SGPR <= 106`（软 `<= 96`）；全仓死守 **`0/0` Register Spills** 与 **`Local Memory == 0 B`**（NVIDIA `Local Memory Size` 低 32 位解码：`val & 0xFFFFFFFFL`）。离线 `ptxas` 门禁在 `ShaderStaticMetricsReportTest.STRICT_BUDGETS`。
- **快慢分离（禁 Uber-Kernel）**：Stream 0 纯 ALU 轴对齐体素与 Stream 1 Bindless/Cutout/LOD 保持拆 PSO，避免最重分支拉高全核 VGPR。
- **禁资源参数双内联**：对 `uBlockAtlas` 与 `g_Textures[NonUniformResourceIndex(...)]` 仅在最小采样辅助函数内分支，严禁在调用点用不同纹理参数多次调用大型着色函数（SPIR-V 翻倍炸 I-Cache）。
- **编译期特化**：热循环开关优先用 Slang `interface`/泛型与 `[[vk::constant_id]]`，不堆运行期分支或 `#if` 宏爆炸。
