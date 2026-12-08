module frame_bindings;

import common.v2_types;
import common.sky_types;

// Persistent read-only global descriptor set (Set 0, fixed bindings 0..17).
// Matches EngineGraphResource.bySet0Binding(0..17) verbatim; bound once per frame.

// Triple-buffered per-frame rings (0..2 = Uniform Buffers for LDC constant-cache folding, 3 = SSBO)
[[vk::binding(0, 0)]]  public ConstantBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]]  public ConstantBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]]  public ConstantBuffer<SkyAndCloudUniforms> uSkyCloud;
[[vk::binding(3, 0)]]  public StructuredBuffer<uint> uSectionOrder;

// Global external dynamic stream buffer (4)
[[vk::binding(4, 0)]]  public StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;

// Persistent ArenaPoolId buffers (5..15, matching 5 + ArenaPoolId.ordinal())
[[vk::binding(5, 0)]]  public StructuredBuffer<QuadData> uQuads;
[[vk::binding(6, 0)]]  public StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(7, 0)]]  public StructuredBuffer<StaticGeneralLodSidecar> uStaticGeneralLodSidecars;
[[vk::binding(8, 0)]]  public StructuredBuffer<SectionMeta> uSectionMetas;
// Slot 9: 64B placeholder until P4 Phase 4 replaces in-place with uMacroMaskWords
[[vk::binding(9, 0)]]  public StructuredBuffer<uint> uReservedSlot9;
[[vk::binding(10, 0)]] public StructuredBuffer<uint> uLightGridWords;
[[vk::binding(11, 0)]] public StructuredBuffer<uint> uBiomePalettes;
[[vk::binding(12, 0)]] public StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(13, 0)]] public StructuredBuffer<MaterialVariant> uMaterialVariants;
[[vk::binding(14, 0)]] public StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(15, 0)]] public StructuredBuffer<DynamicAnimFrame> uDynamicAnimFrames;

// Global external sampled textures (16..17)
[[vk::binding(16, 0)]] public Sampler2D<float4> uBlockAtlas;
[[vk::binding(17, 0)]] public Sampler2D<float4> uLightmap;
