# VoxelC Agent & Contributor Rules

## ENV
- $env:JAVA_HOME = "H:\Coding Tools\jbrsdk-25.0.5.1-windows-x64-b635.102"
- $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

## Project Context
Read [conductor/index.md](conductor/index.md) before making architectural or workflow decisions.

## Module Boundary Guardrails
1. **`voxelc-api`**: JDK 25 stdlib only. Never depend on Minecraft, Fabric, LWJGL, `voxelc-core`, or `voxelc-agent`.
2. **`voxelc-core`**: Never import `net.minecraft.*`, `com.mojang.*`, Fabric API, or `voxelc-agent`. All Minecraft data must cross the boundary as pure DTOs.
3. **`voxelc-adapter`**: Consolidate Mixins behind pure adapter ports. Never depend on `voxelc-agent`.
4. **`voxelc-agent`**: Standalone `-javaagent` JAR depending on `voxelc-api` and JDK 25 APIs only (Class-File API, `ScopedValue`, FFM, `jdk.httpserver`; no JFR).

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
  npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3
  ```
- Never commit machine-local paths (such as local `JAVA_HOME`), secrets, or Minecraft proprietary assets.
- Use `DebugViewMode` / real-GPU `./gradlew :voxelc-adapter:runClient` (and Nsight Graphics where available) for local rendering validation.
