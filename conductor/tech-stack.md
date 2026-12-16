# Technology Stack — VoxelC

## Build System & Runtime
- **Build Tool**: Gradle `9.8.2` (Wrapper, `org.gradle.parallel=true`, `org.gradle.configuration-cache=true`, `org.gradle.jvmargs=-Xmx2G`)
- **Multi-Module Layout (10 Modules)**:
  - `voxelc-api`: Public SPI, live host ports (`HostGraphicsPort`, `HostClientPort`), immutable value contracts & zero-alloc no-op defaults (sole module on `-Xbootclasspath/a`)
  - `voxelc-schema`: Zero-dependency pure-JDK 25 shared binary layouts, world flags, meshing, section-view, and visibility primitives (never on `-Xbootclasspath/a`)
  - `voxelc-lod`: Pure-JDK 25 LOD downsampling, `.vclod5` codecs/storage (behind 2-method `BlockCompressor` SPI), and isolated child-JVM `HeadlessMcaBakerMain`
  - `voxelc-texture`: Pure Vulkan-free & Minecraft-free KTX2 + Basis Universal (`UASTC`/`ETC1S`) texture encoding, coverage-preserving mipmap & macro-block baking, and persistent pack-scoped disk cache
  - `voxelc-shader-compiler`: Pure Vulkan-free Slang compilation, virtual overlay, disk cache & offline SPIR-V inspection
  - `voxelc-core`: Pure Vulkan compute rendering engine (+ `java-test-fixtures`)
  - `voxelc-adapter`: Fabric mod entrypoint, Mixins, Minecraft/Renderpearl integration (injects JiJ `at.yawk.lz4:lz4-java` `BlockCompressor` into `voxelc-lod` and bundles target-OS `lwjgl-ktx` + `slang-java-natives` for `windows` x64, `linux` x64, or `macos` arm64)
  - `voxelc-agent`: Standalone `-javaagent` diagnostics & Web Inspector JAR
  - `voxelc-debug-core` & `voxelc-debug-fabric`: Dev-only (`0 B` in release JAR) closed-loop rendering debug harness, N+3 pass capture, pixel X-ray & `.voxelc-repro` replay
- **Dependency Management**: Centralized Gradle Version Catalog (`gradle/libs.versions.toml`)
- **Language & JDK**: Java `25` (`org.gradle.toolchains.foojay-resolver-convention` `1.0.0`, `options.release = 25`, `--enable-native-access=ALL-UNNAMED`)

## Minecraft & Modding Platform (`voxelc-adapter`)
- **Minecraft**: `26.3`
- **Mod Loader**: Fabric Loader `0.20.1`
- **Build Plugin**: Fabric Loom `1.19-SNAPSHOT` (`splitEnvironmentSourceSets()`)
- **Fabric API**: `0.166.2+26.3`
- **Vulkan Integration**: Renderpearl backend (unwrapped via consolidated `ClientFrameLifecycleBridge` Mixins and `HostGraphicsPort` / `VulkanHostGraphicsPort` in `dev.voxelc.adapter.backend.vulkan`)

## Texture Pipeline (`voxelc-texture`)
- **Compression & Container**: KTX2 + Basis Universal via `org.lwjgl:lwjgl-ktx:3.4.3` (wrapping Khronos `libktx` for `UASTC`/`ETC1S` encode and multi-platform BC7/BC4/ASTC/EAC/RGBA8 transcode) + `org.lwjgl:lwjgl:3.4.3`
- **Rule Parsing & Logging**: `com.google.code.gson:gson:2.14.0` (shared with Minecraft runtime classpath) + SLF4J (zero Vulkan, VMA, JOML, Minecraft, or Fabric dependencies)

## Shader Compiler (`voxelc-shader-compiler`)
- **Shader Language & Compiler**: Slang runtime compilation via `io.github.refux:slang-java:0.0.12` (natives per platform, including `windows-x86_64`, strictly confined to `dev.voxelc.compiler.backend.refux`) targeting SPIR-V `1.5` (compute passes) and GLSL `460` (fullscreen hardware resolve)
- **Logging**: SLF4J (zero Vulkan, LWJGL, JOML, Minecraft, or Fabric dependencies)

## Graphics & Compute Pipeline (`voxelc-core`)
- **Graphics API**: Vulkan `1.2+`
  - Mandatory features: `shaderInt64`, `shaderBufferInt64Atomics`
  - Optional / probed features: `VK_EXT_descriptor_indexing` (bindless `set=2`, paired with Set 1 push descriptors), `VK_EXT_subgroup_size_control` (or VK 1.3), `VK_KHR_synchronization2` (or VK 1.3), `VK_EXT_memory_budget`, `VK_KHR_shader_integer_dot_product` (`DP4A` 4x8-bit packed acceleration), `VK_KHR_shader_float16_int8`, `VK_NV_shader_sm_builtins` / `VK_AMD_shader_core_properties` / `VK_ARM_shader_core_builtins`, `EXT_sampler_filter_minmax`, `shaderSharedInt64Atomics` *(probed via `VoxelCFeatureSets` for Post-Core research; unwired shader toggle retired in `Track 0`)*
- **RenderGraph**: Declarative multi-stage compute + fullscreen resolve pipeline (`RenderGraphExecutor` + `VulkanSync2`)
- **Native Bindings & Math**: LWJGL `3.4.3` (Vulkan, VMA; zero OpenCL dependency — `org.lwjgl:lwjgl-opencl` removed & banned in CI in `Track 0`), JOML
- **Logging**: SLF4J

## Diagnostics Agent (`voxelc-agent`)
- **Instrumentation**: JDK 25 `java.instrument` + Class-File API (`java.lang.classfile`)
- **Context Propagation**: JDK 25 `ScopedValue`
- **Native GPU Readback**: JDK 25 Foreign Function & Memory API (`java.lang.foreign`)
- **Embedded Web Inspector**: JDK `jdk.httpserver` (`127.0.0.1:26300`, static HTML/CSS/JS served from classpath)
- **Sampling**: Custom lock-free ring sampler (**no JFR dependency**)

## Testing, Quality Gates & Profiling
- **Unit Testing**: JUnit Jupiter `5.12.2` + `org.junit.platform:junit-platform-launcher`
- **Test Doubles**: Gradle `java-test-fixtures` (`dev.voxelc.testutil.*`)
- **Complexity Gate (PMD 7.19.0)**: Blocking method-level `CyclomaticComplexity` gate (`config/pmd/ci-blocking-ruleset.xml`: `methodReportLevel=80`, `classReportLevel=999999`) wired into `./gradlew check` across all 10 modules (`pmdBlockingMain` / `pmdBlockingClient`) plus `tools/*.java` (`pmdBlockingTools`), paired with observational complexity & ArchUnit cycle radar in `./gradlew repoAtlas` (`config/pmd/complexity-ruleset.xml`)
- **Duplication Gate**: `npx jscpd` derived from `settings.gradle` across all 10 modules — blocking `--threshold 1.5` strictly on production sources (`src/main` + `src/client`) + `tools/`, with `src/test` + `src/testFixtures` reported observationally
- **CI, Release & Static Metrics Gate**: GitHub Actions `.github/workflows/ci.yml` (GPU-free headless Gradle build, JUnit 5 test suite, blocking PMD gate, `[GATE-EDIT]` diff-guard for `tools/E2aGateThresholds.java`, Slang SPIR-V/PTX `ShaderStaticMetricsReportTest`, decoupled `jscpd <= 1.5%` gate) and `.github/workflows/release.yml` (3-OS `windows`/`linux`/`macos` arm64 release JARs + `voxelc-agent` + `SHA256SUMS.txt` + zero-Loom 3-OS native `System.load` smoke check)
- **Local GPU Debugging & 4-Lane Verification**: Real-GPU Minecraft 26.3 client runs (Lane-1 `gpuSmoke` headless SyncVal+VVL+ISA, Lane-2 `runClientVvl` with `720p` single-slab `TemporalBurstRecorder` + pure-Java `TemporalOscilloscope` on persisted 3D `voxelc_autotest_terrain`, Lane-3 `runClientSyncVal` submit-time `SyncVal` with `VoxelC::*` `VK_EXT_debug_utils` scoping, and Lane-4 `runClientWithAgent` VVL-free `e2a-live` performance verification), JDK 25 JEP 458 CLI (`tools/VoxelCDebugCli.java` + `tools/ProbeCommand.java` + `tools/E2aLiveCommand.java`: `probe`, `e2a-plan`, `e2a-run`, `e2a-live`, `verify-verdict`, `E2aWatchdog` + `ProcessHandle` anti-zombie teardown), `VK_KHR_pipeline_executable_properties` ISA inspection, and optional vendor GPU profilers (NVIDIA Nsight Graphics / AMD RGP)
