module visibility;

__exported import common.backend_config;

// Unified 64-bit Visibility Buffer codec and Read-Before-Atomic Early-Z helper ([DEC-20261207-02]).
// Layout:
//   [63:40] = revZ24 = asuint(clamp(revZ, 0.0, 1.0)) >> 6u (17 mantissa bits, ~7.6e-6 rel precision)
//   [39:32] = payloadHi8 ([39:38] streamType, [37:32] ownerSlot[21:16])
//   [31:0]  = payloadLo32 ([31:16] ownerSlot[15:0], [15:0] localIndex; or dynamicIndex)
// Empty sentinel = 0ULL (revZ24 == 0u).
// Backed directly by 8x4-swizzled VisBufferSsbo ([DEC-20261207-01]).

public typealias VisBufferRW = RWStructuredBuffer<uint64_t>;
public typealias VisBufferRO = StructuredBuffer<uint64_t>;

public static const uint64_t EMPTY_VIS_ENTRY = 0ULL;

public uint quantizeRevZ24(float revZ)
{
    return asuint(clamp(revZ, 0.0, 1.0)) >> 6u;
}

public uint64_t packVis64FromZ24(uint revZ24, uint payloadLo32, uint payloadHi8)
{
    let hi32 = (revZ24 << 8u) | (payloadHi8 & 0xFFu);
    return (uint64_t(hi32) << 32ULL) | uint64_t(payloadLo32);
}

public uint64_t packVis64(float revZ, uint payloadLo32, uint payloadHi8)
{
    let revZ24 = quantizeRevZ24(revZ);
    if (revZ24 == 0u)
    {
        return EMPTY_VIS_ENTRY;
    }
    return packVis64FromZ24(revZ24, payloadLo32, payloadHi8);
}

public uint64_t packVis64(float revZ, uint2 payload40)
{
    return packVis64(revZ, payload40.x, payload40.y);
}

public uint unpackVisRevZ24(uint64_t packed)
{
    return uint(packed >> 40ULL);
}

public float unpackVisRevZ(uint64_t packed)
{
    return asfloat(uint(packed >> 40ULL) << 6u);
}

public uint unpackVisPayloadLo32(uint64_t packed)
{
    return uint(packed & 0xFFFFFFFFULL);
}

public uint unpackVisPayloadHi8(uint64_t packed)
{
    return uint((packed >> 32ULL) & 0xFFULL);
}

public uint2 unpackVisPayload40(uint64_t packed)
{
    return uint2(unpackVisPayloadLo32(packed), unpackVisPayloadHi8(packed));
}

public bool isSkyVis(uint64_t packed)
{
    return (packed >> 40ULL) == 0ULL;
}

public uint64_t readVisPixel(VisBufferRO visBuffer, uint2 coord, uint width)
{
    return VisBufferSsbo.readRO(visBuffer, coord, width);
}

[ForceInline]
public uint64_t readVisSubblockLane(VisBufferRO visBuffer, uint tileId, uint sb, uint lane)
{
    return VisBufferSsbo.readSubblockLaneRO(visBuffer, tileId, sb, lane);
}

public uint64_t readVisPixelRW(VisBufferRW visBuffer, uint2 coord, uint width)
{
    return VisBufferSsbo.readRW(visBuffer, coord, width);
}

public void writeVisPixel(VisBufferRW visBuffer, uint2 coord, uint width, uint64_t packed)
{
    VisBufferSsbo.writeRW(visBuffer, coord, width, packed);
}

public void clearVisEntry(VisBufferRW visBuffer, uint idx, uint width, uint height, uint totalTiles)
{
    VisBufferSsbo.clearEntry(visBuffer, idx, width, height, totalTiles);
}

[ForceInline]
public void clearVisTileEntry(VisBufferRW visBuffer, uint tileId, uint localIdx)
{
    VisBufferSsbo.clearTileEntry(visBuffer, tileId, localIdx);
}

// Fire-and-forget Read-Before-Atomic Early-Z 64-bit InterlockedMax (RED.E.MAX.64).
// Omits the previous-value return register when the caller only updates visBuffer.
public void writeVisMaxPrecheckedNoReturn(
    VisBufferRW visBuffer,
    uint2 coord,
    uint width,
    uint64_t packed)
{
    VisBufferSsbo.writeMaxNoReturn(visBuffer, coord, width, packed);
}
