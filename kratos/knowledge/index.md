# Knowledge Base Index

> **用法**：开工前扫下方标签，仅点开与当前任务相关的 1–2 张短卡（每卡严格 `<= 80` 行，由 `scripts/check-ledger.mjs` 机械拦截），直接继承已验证的领域与硬件事实。过期或被证伪的卡在归档时同步代谢。

| 标签 | 主题摘要 | 事实等级 | 卡片路径 |
| :--- | :--- | :--- | :--- |
| `vulkan`, `gpu`, `isa`, `gp104`, `slang` | 5 级硅片路由、GP104 `<= 64` VGPR / `0 B LocalMem`、`LDC`/`LDG.E.CI`/`TLD.LZ`/`DP4A` 与 Slang 快慢路径分离 | `[Verified]` | [vulkan-silicon-and-isa.md](./vulkan-silicon-and-isa.md) |
| `abi`, `set0`, `visbuffer`, `rendergraph`, `sync2` | 无空洞 `Set 0 [0..19]`（+ 预留 `[20]`）、`VisBuffer64`、`RenderGraph`/`VulkanSync2` 与合法保留槽位 | `[Verified]` | [set0-abi-and-rendergraph.md](./set0-abi-and-rendergraph.md) |
| `host`, `lod`, `vclod5`, `adapter`, `fsm`, `fuzz` | Adapter 3 层 ACL、`DynamicFrameCaptureSession` FSM、主线程配速/DOD、`.vclod5`/`fine1m` 与 `512c` 全高 Fuzz 红线 | `[Verified]` | [host-pacing-lod-and-adapter-fsm.md](./host-pacing-lod-and-adapter-fsm.md) |
