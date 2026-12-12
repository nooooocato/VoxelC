module frame_bindings;

import common.v2_types;
import common.sky_types;

// Persistent read-only global descriptor set (Set 0, fixed bindings 0..19).
// Matches EngineGraphResource.bySet0Binding(0..19) verbatim; bound once per frame.

// Triple-buffered per-frame rings (0..2 = Uniform Buffers for LDC constant-cache folding, 3 = SSBO)
[[vk::binding(0, 0)]]  public ConstantBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]]  public ConstantBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]]  public ConstantBuffer<SkyAndCloudUniforms> uSkyCloud;
[[vk::binding(3, 0)]]  public StructuredBuffer<uint> uSectionOrder;

// Global external dynamic stream buffer (4)
[[vk::binding(4, 0)]]  public StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;

// Persistent ArenaPoolId buffers & GPU visibility feedback (5..15; slot 7 = uSectionVisibleBits RWSSBO)
[[vk::binding(5, 0)]]  public StructuredBuffer<QuadData> uQuads;
[[vk::binding(6, 0)]]  public StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(7, 0)]]  public RWStructuredBuffer<uint> uSectionVisibleBits;
[[vk::binding(8, 0)]]  public StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(9, 0)]]  public StructuredBuffer<uint> uMacroMaskWords;
[[vk::binding(10, 0)]] public StructuredBuffer<uint> uLightGridWords;
[[vk::binding(11, 0)]] public StructuredBuffer<uint> uBiomePalettes;
[[vk::binding(12, 0)]] public StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(13, 0)]] public StructuredBuffer<MaterialVariant> uMaterialVariants;
[[vk::binding(14, 0)]] public StructuredBuffer<MacroMaskHeader> uMacroMaskHeaders;
[[vk::binding(15, 0)]] public StructuredBuffer<DynamicAnimFrame> uDynamicAnimFrames;

// Global external sampled textures (16..19: 18=LINEAR + 19=MAX sharing 24 MiB ClipmapVolume3D view)
[[vk::binding(16, 0)]] public Sampler2D<float4> uBlockAtlas;
[[vk::binding(17, 0)]] public Sampler2D<float4> uLightmap;
[[vk::binding(18, 0)]] public Sampler3D<float4> uClipmapVolume3D;
[[vk::binding(19, 0)]] public Sampler3D<float4> uClipmapVolume3DMax;
