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
    public float foliageHoleBlurNearDist;
    public float foliageHoleBlurFarDist;
};

public static const LodGlobalTuningGpu kLodGlobalTuning = {
    0.900000f, 1.300000f, 1.600000f, 1.380000f,
    0.450000f, 1.400000f, 40.000000f, 150.000000f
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

public LodProfileGpu getLodProfile(uint pid)
{
    switch (pid & 15u)
    {
        case 0u: return kLodProfiles[0];
        case 1u: return kLodProfiles[1];
        case 2u: return kLodProfiles[2];
        case 3u: return kLodProfiles[3];
        case 4u: return kLodProfiles[4];
        case 5u: return kLodProfiles[5];
        case 6u: return kLodProfiles[6];
        case 7u: return kLodProfiles[7];
        case 8u: return kLodProfiles[8];
        case 9u: return kLodProfiles[9];
        case 10u: return kLodProfiles[10];
        case 11u: return kLodProfiles[11];
        case 12u: return kLodProfiles[12];
        case 13u: return kLodProfiles[13];
        case 14u: return kLodProfiles[14];
        default: return kLodProfiles[15];
    }
}
