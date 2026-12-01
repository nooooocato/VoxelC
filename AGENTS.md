# VoxelC Agent & Contributor Rules

## ENV
- $env:JAVA_HOME = "H:\Coding Tools\jbrsdk-25.0.5.1-windows-x64-b635.102"
- $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

## Project Context
Read [conductor/index.md](conductor/index.md) before making architectural or workflow decisions.

## Module Boundary Guardrails
1. **`voxelc-api`**: JDK 25 stdlib only. Never depend on Minecraft, Fabric, LWJGL, `voxelc-core`, `voxelc-shader-compiler`, or `voxelc-agent`.
2. **`voxelc-shader-compiler`**: Pure shader compiler module. Zero dependency on Vulkan, LWJGL, Minecraft, Fabric, `voxelc-api`, `voxelc-core`, `voxelc-adapter`, or `voxelc-agent`. `io.github.refux.slang` is strictly confined to `dev.voxelc.compiler.backend.refux`.
3. **`voxelc-core`**: Depends on `voxelc-api` and `voxelc-shader-compiler`. Never import `net.minecraft.*`, `com.mojang.*`, Fabric API, `voxelc-agent`, or `io.github.refux.slang.*`. All Minecraft data must cross the boundary as pure DTOs.
4. **`voxelc-adapter`**: Consolidate Mixins behind pure adapter ports. Never depend on `voxelc-agent` or `io.github.refux.slang.*`.
5. **`voxelc-agent`**: Standalone `-javaagent` JAR depending on `voxelc-api` and JDK 25 APIs only (Class-File API, `ScopedValue`, FFM, `jdk.httpserver`; no JFR).

## Binary Contract & Shared Layer Rules
- Do not modify frozen `std430` GPU struct layouts (`shaders/common/v2_types.slang` and Java counterparts) or `shaders/common/` utilities without updating matching SPIR-V `ArrayStride` and Java serialization tests.
- Avoid duplicating shader helpers, Vulkan compute dispatch boilerplate, or test doubles; place shared shader logic in `shaders/common/` and shared test doubles in `voxelc-core` `testFixtures` (`dev.voxelc.testutil.*`).
- Refactor source files that exceed ~600 lines with multiple classes/responsibilities into cohesive packages.

## Shader & Language Conventions
- Java code follows [conductor/code_styleguides/java.md](conductor/code_styleguides/java.md) (JDK 25).
- Slang shaders (`.slang`) follow the `slang-shader-engineer` skill conventions.
- Web Inspector assets follow [conductor/code_styleguides/javascript.md](conductor/code_styleguides/javascript.md).

## Verification & Quality Gates
- Run `./gradlew test` (or `./gradlew build`) before committing; all GPU-free tests must pass.
- Keep Java + Slang duplication below 3%:
  ```bash
  npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3
  ```
- Never commit machine-local paths (such as local `JAVA_HOME`), secrets, or Minecraft proprietary assets.
- Use `DebugViewMode` / real-GPU `./gradlew :voxelc-adapter:runClient` (and Nsight Graphics where available) for local rendering validation.

## 优化辩证协议
- 会不会影响未来的可移植性、可扩展性、兼容性、shader pack的开发自由度？
- 我们的优化trade off是什么？会不会在某些情况负优化？
- 这是一个提高下限，拓宽上限，提升均值的优化吗？
- 是否平衡算力、带宽、显存、cache、VGPR占用？
- 优化是否通用？是否过于硬件或者平台特化？可以在移动设备或更新的GPU上一样受益吗？