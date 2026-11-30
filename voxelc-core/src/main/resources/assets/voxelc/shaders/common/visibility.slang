module visibility;

// Unified 64-bit Visibility Buffer codec and Read-Before-Atomic Early-Z helper (Spec 2.1, 6.1).
// Layout: [63:32] = asuint(clamp(revZ, 0.0, 1.0)), [31:0] = PrimId.
// Empty sentinel = 0ULL (revZBits == 0u).
// Supports compile-time backend switch:
//   USE_VIS_R64_IMAGE == 0 (default): 1D SSBO (RWStructuredBuffer<uint64_t>)
//   USE_VIS_R64_IMAGE == 1: R64_UINT Storage Image (VK_EXT_shader_image_atomic_int64, non-TBDR)

#ifndef USE_VIS_R64_IMAGE
#define USE_VIS_R64_IMAGE 0
#endif

#if USE_VIS_R64_IMAGE
public typealias VisBufferRW = RWTexture2D<uint64_t>;
public typealias VisBufferRO = RWTexture2D<uint64_t>;
#else
public typealias VisBufferRW = RWStructuredBuffer<uint64_t>;
public typealias VisBufferRO = StructuredBuffer<uint64_t>;
#endif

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
#if USE_VIS_R64_IMAGE
    return visBuffer[coord];
#else
    return visBuffer[coord.y * width + coord.x];
#endif
}

#if !USE_VIS_R64_IMAGE
public uint64_t readVisPixel(VisBufferRW visBuffer, uint2 coord, uint width)
{
    return visBuffer[coord.y * width + coord.x];
}
#endif

public void writeVisPixel(VisBufferRW visBuffer, uint2 coord, uint width, uint64_t packed)
{
#if USE_VIS_R64_IMAGE
    visBuffer[coord] = packed;
#else
    visBuffer[coord.y * width + coord.x] = packed;
#endif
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
#if USE_VIS_R64_IMAGE
    if (packed <= visBuffer[coord])
    {
        return;
    }
    InterlockedMax(visBuffer[coord], packed);
#else
    writeVisMaxPrecheckedNoReturn(visBuffer, coord.y * width + coord.x, packed);
#endif
}
