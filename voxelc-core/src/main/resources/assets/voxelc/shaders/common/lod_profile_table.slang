// Default disk fallback when no VirtualShaderOverlay override is injected.
// Overridden at compile time via LodSlangTableGenerator + VirtualShaderOverlay.
module lod_profile_table;

__exported import common.v2_types;

public struct LodGlobalTuningGpu
{
    public float elevGainMin;
    public float elevGainMax;
    public float elevSlope;
    public float octaveRatio;
    public float solidifyFogWeight;
    public float solidifyAlphaBoost;
    public float foliageHoleBlurNearDistSq;
    public float foliageHoleBlurFarDistSq;
};

public static const LodGlobalTuningGpu kLodGlobalTuning = {
    0.900000f, 1.300000f, 1.600000f, 1.380000f,
    0.450000f, 1.400000f, 1600.000000f, 22500.000000f
};

public static const float kLodBucketHardMaxDistSq[4] = {
    45534.339844f, 41958.414063f, 3271.840088f, 973.440002f
};

public static const LodProfileGpu kLodProfiles[16] = {
    { uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000031u, 0x00000000u, 0xD904106Cu, 0x00000000u), uint4(0x00000000u, 0x00000001u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000033u, 0x00000070u, 0xD9041028u, 0x00000000u), uint4(0x00000000u, 0x00000001u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000003u, 0x0000002Cu, 0xD9040000u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000003u, 0x00000018u, 0xD9040000u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000045u, 0x77000034u, 0xD9040000u, 0x00000000u), uint4(0x00000001u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000049u, 0x00000000u, 0xD9040000u, 0x00CA5A2Fu), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000081u, 0x00000000u, 0xD9040100u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000045u, 0x5800341Cu, 0xD9040000u, 0x00000000u), uint4(0x00000002u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000003u, 0x00000030u, 0xD9040000u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000101u, 0x00000000u, 0xD904048Cu, 0x00000000u), uint4(0x00000000u, 0x00000001u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000003u, 0x00000030u, 0xD9040000u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x0000004Du, 0x9E000034u, 0xD9040000u, 0x009E5A2Fu), uint4(0x00000001u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000101u, 0x00000000u, 0xD90402A0u, 0x00000000u), uint4(0x00000000u, 0x00000001u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000005u, 0x00004424u, 0xD9040000u, 0x00000000u), uint4(0x00000003u, 0x00000000u, 0x00000000u, 0x00000000u) },
    { uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u), uint4(0x00000000u, 0x00000000u, 0x00000000u, 0x00000000u) }
};
