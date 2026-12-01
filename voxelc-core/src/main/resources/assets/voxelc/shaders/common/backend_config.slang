// Default disk fallback (BASELINE_SSBO) when no virtual overlay is injected.
// Overridden at runtime via BackendConfigGenerator + VirtualShaderOverlay.
module backend_config;

__exported import common.backend_interfaces;

public typealias ActiveVisBuffer = VisBufferSsbo;
public typealias ActiveHiZQuery = HiZManual4Tap;
public typealias ActiveSubgroupMath = SubgroupGeneric;
public typealias ActivePrecision = PrecisionFloat;
public typealias ActiveLightGrid = LightGridSsbo;
public typealias ActivePackedMath = PackedMathScalar;

public static const bool kProfileVisImage64 = false;
public static const bool kProfileSamplerMinmax = false;
public static const bool kProfileWave32 = false;
public static const bool kProfileFastHalf = false;
public static const bool kProfileSharedInt64Atomics = false;
