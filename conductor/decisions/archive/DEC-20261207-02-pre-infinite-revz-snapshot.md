RETIREMENT_REASON: REFRESHED_IN_PLACE_BY DEC-20261207-02 (updated for infinite Reversed-Z to 46.3 km+, 4-bit depthBiasTier, Stream 3 26-bit VisBuffer64 payload, and U1 FACE_INSET enforcement)

### [DEC-20261207-02] `VisBuffer64` `2-bit depthBiasTier`、`revZ24` 容差与 Post-Core `ATOMS.CAS.64` 边界
- **定案结论 (Decision)**: `VisBuffer64` `revZ24 + 40-bit Payload` ABI、0-atomic 32-bit SoA 与 `>65,535` 面 CPU `ownerSlot` 续接既成基线；前瞻约束锁定为：`2-bit` Stream-1 `depthBiasTier` + `FACE_INSET >= 0.005m` 抑制 128–256 区块高空共面 Z-fighting，且硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池经 Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 零额外显存、零 Shader/ABI 改动下守住超远视距几何精度，同时防止非 Post-Core 路径重新引入 `GP104` 64-bit LDS 自旋锁与 Bank 冲突。
- **成立前提 (Assumptions)**: Reversed-Z 24-bit 深度（相对精度 `7.6e-6`）配合 `2-bit depthBiasTier` + `FACE_INSET >= 0.005m` 在 128–256 区块高空/远景下具备充足共面裕度，且续接切片后并发 `ownerSlot` 需求可控。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 128–256 区块远景掠射角或 `Y=400` 俯视实测出现 `revZ24` 肉眼可见 Z-fighting，或计入续接切片后并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。
