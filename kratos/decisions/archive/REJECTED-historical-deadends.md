# Historical Falsified & Rejected Dead-Ends (Pre-Kratos Archive)

> 本文件供 `PROTOCOL.md §3`「否决回摆急刹」查验；未经新实测证伪旧前提，严禁重提以下路线（完整原始记录保存在 Git 提交 `6367bcf5:conductor/decisions/archive/`）。

- **OpenCL 运行时依赖（`org.lwjgl:lwjgl-opencl`）**：已彻底移除并在 CI 禁用；全部计算走原生 Vulkan 1.2+ Compute。
- **图形 MDI + 计算软光栅双管线**：破坏单套 `VisBuffer64` / `CanvasSurface` 窄腰与单光影包体验，维护面翻倍。
- **主光线 `4×4×4` 64-Tree 射线追踪替代 `VisBuffer64`**：`VisBuffer64` 永久保持唯一主可见性（64-Tree 仅限 `P6` 按需二次光线）。
- **有限远 Reversed-Z 与 `6-bit` 重心坐标量化**：前者引入远平面裁切与远景 Z-fighting，后者在 10× 望远镜变焦下产生 `2.87 px` 阶梯。
- **互斥 Cut-Set 与 4 象限超节点（Supernode）**：已被 `L-0..L-4` 1-Slice 嵌套单调金字塔与 `VclodFine1mDowngrader` 原地折叠降级替代。
- **Track `L-3` 各向异性列 Slab（`lod_anisotropic_column_slabs_and_rim_closure_l3_20261216`）**：Phase-0 实测 `NO-GO` 封存，不再重启。
- **GC 停顿扣除、45 FPS 告警放行或关闭 `kEnableTierATextures` 测寄存器**：掩盖真实掉帧与寄存器溢出；统一走 `E2aLiveEvaluator` 原始 `frames.csv` 诚实三态裁决。
- **`GP104` 64-bit LDS CAS 自旋锁与 `readonly RWTexture2D`（`SULD.P`）**：`SULD.P` 绕过 TEX/RO L1 走 L2，64-bit LDS CAS 造成严重 Bank 冲突；只读图用 `Sampler2D.Load`（`TLD.LZ`），光栅保持 0-atomic 32-bit SoA。
- **无调用盆景空壳（`HostWorldPort` / `HostModelPort` / 未接线的 `shaderSharedInt64Atomics` 宏开关）**：违反 Zero Bonsai，均已退役。
- **无界热路径 `Map<String, Object>`、手写 `voxelc-api` JSON 解析器与落盘代码生成（`build/generated` / APT）**：统一由闭域 `enum` 穷举原语表 + 开域冷重载 `Gson` 编译 + 内存 `VirtualShaderOverlay` 替代。
