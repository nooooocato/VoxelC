module visibility;

__exported import common.backend_config;

// Unified 64-bit Visibility Buffer codec and Read-Before-Atomic Early-Z helper (Spec 2.1, 6.1).
// Layout: [63:32] = asuint(clamp(revZ, 0.0, 1.0)), [31:0] = PrimId.
// Empty sentinel = 0ULL (revZBits == 0u).
// Storage representation is monomorphized at compile time via ActiveVisBuffer in backend_config.

public typealias VisBufferRW = ActiveVisBuffer.RWHandle;
public typealias VisBufferRO = ActiveVisBuffer.ROHandle;

public static const uint64_t EMPTY_VIS_ENTRY = 0ULL;

public uint64_t packVis64(float revZ, uint primId)
{
    let revZBits = asuint(clamp(revZ, 0.0, 1.0));
    return (uint64_t(revZBits) << 32ULL) | uint64_t(primId);
}

public float unpackVisRevZ(uint64_t packed)
{
    return asfloat(uint(packed >> 32ULL));
}

public uint unpackVisPrimId(uint64_t packed)
{
    return uint(packed & 0xFFFFFFFFULL);
}

public bool isSkyVis(uint64_t packed)
{
    return (packed >> 32ULL) == 0ULL;
}

public uint64_t readVisPixel(VisBufferRO visBuffer, uint2 coord, uint width)
{
    return ActiveVisBuffer.readRO(visBuffer, coord, width);
}

public uint64_t readVisPixelRW(VisBufferRW visBuffer, uint2 coord, uint width)
{
    return ActiveVisBuffer.readRW(visBuffer, coord, width);
}

public void writeVisPixel(VisBufferRW visBuffer, uint2 coord, uint width, uint64_t packed)
{
    ActiveVisBuffer.writeRW(visBuffer, coord, width, packed);
}

// Read-Before-Atomic Early-Z 64-bit InterlockedMax (Spec 5.3).
// Returns true if the atomic write actually won (or strictly beat the pre-read).
public bool writeVisMaxPrechecked(
    RWStructuredBuffer<uint64_t> visBuffer,
    uint pixelIdx,
    uint64_t packed)
{
    if (packed <= visBuffer[pixelIdx])
    {
        return false;
    }
    uint64_t prev = 0ULL;
    InterlockedMax(visBuffer[pixelIdx], packed, prev);
    return packed > prev;
}

// Fire-and-forget Read-Before-Atomic Early-Z 64-bit InterlockedMax (RED.E.MAX.64).
// Omits the previous-value return register when the caller only updates visBuffer.
public void writeVisMaxPrecheckedNoReturn(
    RWStructuredBuffer<uint64_t> visBuffer,
    uint pixelIdx,
    uint64_t packed)
{
    if (packed <= visBuffer[pixelIdx])
    {
        return;
    }
    InterlockedMax(visBuffer[pixelIdx], packed);
}

public void writeVisMaxPrecheckedNoReturn(
    VisBufferRW visBuffer,
    uint2 coord,
    uint width,
    uint64_t packed)
{
    ActiveVisBuffer.writeMaxNoReturn(visBuffer, coord, width, packed);
}
