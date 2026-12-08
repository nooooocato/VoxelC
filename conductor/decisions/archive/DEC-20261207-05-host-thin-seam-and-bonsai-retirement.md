# Archived Decision: `[DEC-20261207-05]`

- **Archived At**: `2026-12-08`
- **Retirement Status**: `GRADUATED_TO_CONSTITUTION_AND_CI`
- **Enforced By**: [conductor/architecture-paradigms.md](../../architecture-paradigms.md) (`§1.1`, `§2`, `§5` Completed Retirements in `Track 0`), `ArchitectureBoundaryGuardTest` (enforcing `0` MC/Fabric/Adapter imports in `voxelc-core` and banning zero-caller fake ports), `ChunkSectionsToRenderMixin` (`renderOit` interception), and `./gradlew gpuSmoke` headless execution.

---

## Original Active Record

### [DEC-20261207-05] 宿主纯数据薄缝守卫与零调用盆景清退（保留独立体素引擎种子）
- **定案结论 (Decision)**: 确立零 MC 依赖的 `voxelc-core`（Push-DTO + 原生 Vulkan 句柄 + `HeadlessVulkanContext`）为未来孵化独立体素渲染/游戏引擎的唯一真种子；清退 `voxelc-adapter` 内 0 生产调用的 `MinecraftHostWorldPort`/`MinecraftHostModelPort` 空壳与碰撞的旧版 `voxelc_api.slang` Set-0 声明，并补齐 `ChunkSectionsToRenderMixin` 对原版 `renderOit` 的拦截。
- **核心取舍 (Why & Rejected Alternatives)**: 终结 `architecture-paradigms.md §5` 特赦令掩护下的死代码盆景与上下文幻觉，用真实运行的 Headless Vulkan 内核替代空 Lambda 假多宿主接口，降低跨模块散弹修改税。
- **成立前提 (Assumptions)**: `voxelc-core` 当前对 `HostWorldPort`/`HostModelPort`/`HostClientPort` 保持 `0` import，且 `./gradlew gpuSmoke` 与 `.voxelc-repro` 可脱离 MC 独立验证全管线。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当正式立项接入第二个非-Minecraft 宿主（需跨宿主共享世界拉取/模型转换 SPI）时，基于已实战验证的 `voxelc-core` DTO 边界重新提炼最小多宿主接口。
