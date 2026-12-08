module backend_interfaces;

// Zero-overhead Slang interface contracts for compile-time hardware specialization.
// Concrete implementations are bound via typealias in common/backend_config.slang.

// ---------------------------------------------------------------------------
// 1. VisBufferSsbo: 8x4-swizzled 64-bit SSBO Visibility Buffer helpers
// ---------------------------------------------------------------------------
public uint visPixelTileSubblockIndex(uint2 coord, uint width)
{
    let numTilesX = (width + 31u) >> 5u;
    let tx = coord.x >> 5u;
    let ty = coord.y >> 5u;
    let lx = coord.x & 31u;
    let ly = coord.y & 31u;
    let sb = (ly & 0x1Cu) | (lx >> 3u);
    let lane = ((ly & 3u) << 3u) | (lx & 7u);
    return ((ty * numTilesX + tx) << 10u) | (sb << 5u) | lane;
}

public struct VisBufferSsbo
{
    public static uint64_t readRO(StructuredBuffer<uint64_t> buf, uint2 coord, uint width)
    {
        return buf[visPixelTileSubblockIndex(coord, width)];
    }

    [ForceInline]
    public static uint64_t readSubblockLaneRO(StructuredBuffer<uint64_t> buf, uint tileId, uint sb, uint lane)
    {
        return buf[(tileId << 10u) | (sb << 5u) | lane];
    }

    public static uint64_t readRW(RWStructuredBuffer<uint64_t> buf, uint2 coord, uint width)
    {
        return buf[visPixelTileSubblockIndex(coord, width)];
    }

    public static void writeRW(RWStructuredBuffer<uint64_t> buf, uint2 coord, uint width, uint64_t packed)
    {
        buf[visPixelTileSubblockIndex(coord, width)] = packed;
    }

    public static void writeMaxNoReturn(RWStructuredBuffer<uint64_t> buf, uint2 coord, uint width, uint64_t packed)
    {
        uint pixelIdx = visPixelTileSubblockIndex(coord, width);
        if (packed <= buf[pixelIdx])
        {
            return;
        }
        InterlockedMax(buf[pixelIdx], packed);
    }

    public static void clearEntry(RWStructuredBuffer<uint64_t> buf, uint idx, uint width, uint height, uint totalTiles)
    {
        if (idx < (totalTiles << 10u))
        {
            buf[idx] = 0ULL;
        }
    }

    [ForceInline]
    public static void clearTileEntry(RWStructuredBuffer<uint64_t> buf, uint tileId, uint localIdx)
    {
        buf[(tileId << 10u) | localIdx] = 0ULL;
    }
}

// ---------------------------------------------------------------------------
// 2. IHiZQuery: Hierarchical-Z occlusion query abstraction
// ---------------------------------------------------------------------------
public interface IHiZQuery
{
    static bool isOccluded(
        Sampler2D<float> hiZSampler,
        uint4 hiZParams,
        float2 minPx,
        float2 maxPx,
        float maxRevZ,
        int maxMipStep,
        uint maxSpan);
}

func computeHiZRectMipAndBounds(
    uint4 hiZParams,
    float2 minPx,
    float2 maxPx,
    int mipBias,
    uint maxSpan,
    out uint mipW,
    out uint mipH,
    out uint tx0,
    out uint tx1,
    out uint ty0,
    out uint ty1) -> uint
{
    let mipCount = max(1u, hiZParams.y);
    let widthU = max(hiZParams.z, 1u);
    let heightU = max(hiZParams.w, 1u);
    let width = float(widthU);
    let height = float(heightU);

    let clampedMin = clamp(minPx, float2(0.0, 0.0), float2(width - 1.0, height - 1.0));
    let clampedMax = clamp(maxPx, float2(0.0, 0.0), float2(width - 1.0, height - 1.0));
    let minI = uint2(floor(clampedMin));
    let maxI = uint2(floor(clampedMax));
    let extent = max(float2(maxI - minI + uint2(1u, 1u)), float2(1.0, 1.0));
    let maxDim = max(extent.x, extent.y);

    var mip = uint(clamp(int(ceil(log2(maxDim))) - mipBias, 0, int(mipCount - 1u)));
    mipW = max(1u, widthU >> mip);
    mipH = max(1u, heightU >> mip);
    tx0 = min(minI.x >> mip, mipW - 1u);
    tx1 = min(maxI.x >> mip, mipW - 1u);
    ty0 = min(minI.y >> mip, mipH - 1u);
    ty1 = min(maxI.y >> mip, mipH - 1u);

    if ((tx1 - tx0) > maxSpan || (ty1 - ty0) > maxSpan)
    {
        mip = min(mip + 1u, mipCount - 1u);
        mipW = max(1u, widthU >> mip);
        mipH = max(1u, heightU >> mip);
        tx0 = min(minI.x >> mip, mipW - 1u);
        tx1 = min(maxI.x >> mip, mipW - 1u);
        ty0 = min(minI.y >> mip, mipH - 1u);
        ty1 = min(maxI.y >> mip, mipH - 1u);
    }
    return mip;
}

public struct HiZManual4Tap : IHiZQuery
{
    public static bool isOccluded(
        Sampler2D<float> hiZSampler,
        uint4 hiZParams,
        float2 minPx,
        float2 maxPx,
        float maxRevZ,
        int maxMipStep,
        uint maxSpan)
    {
        uint mipW, mipH, tx0, tx1, ty0, ty1;
        let mip = computeHiZRectMipAndBounds(
            hiZParams, minPx, maxPx, maxMipStep, maxSpan,
            mipW, mipH, tx0, tx1, ty0, ty1);

        let invMipSize = float2(1.0 / float(mipW), 1.0 / float(mipH));
        let mipF = float(mip);
        var minHiZ = 1.0;

        for (uint ty = ty0; ty <= ty1; ++ty)
        {
            for (uint tx = tx0; tx <= tx1; ++tx)
            {
                let uv = (float2(float(tx), float(ty)) + float2(0.5, 0.5)) * invMipSize;
                minHiZ = min(minHiZ, hiZSampler.SampleLevel(uv, mipF));
            }
        }
        // Conservative Reversed-Z tolerance prevents 1-ULP self-occlusion oscillation on coplanar
        // surfaces viewed head-on (e.g. pitch = -90 deg looking straight down at a flat floor).
        return (maxRevZ * 1.0001 + 1e-6) < minHiZ;
    }
}

public struct HiZMinmaxSampler : IHiZQuery
{
    public static bool isOccluded(
        Sampler2D<float> hiZSampler,
        uint4 hiZParams,
        float2 minPx,
        float2 maxPx,
        float maxRevZ,
        int maxMipStep,
        uint maxSpan)
    {
        uint mipW, mipH, tx0, tx1, ty0, ty1;
        let mip = computeHiZRectMipAndBounds(
            hiZParams, minPx, maxPx, maxMipStep, maxSpan,
            mipW, mipH, tx0, tx1, ty0, ty1);

        let invMipSize = float2(1.0 / float(mipW), 1.0 / float(mipH));
        let mipF = float(mip);
        let biasedMaxRevZ = maxRevZ * 1.0001 + 1e-6;

        if ((tx1 - tx0) <= 1u && (ty1 - ty0) <= 1u)
        {
            let uv = (float2(float(tx0 + tx1), float(ty0 + ty1)) * 0.5 + float2(0.5, 0.5)) * invMipSize;
            let minHiZ = hiZSampler.SampleLevel(uv, mipF);
            return biasedMaxRevZ < minHiZ;
        }

        var minHiZ = 1.0;
        for (uint ty = ty0; ty <= ty1; ++ty)
        {
            for (uint tx = tx0; tx <= tx1; ++tx)
            {
                let uv = (float2(float(tx), float(ty)) + float2(0.5, 0.5)) * invMipSize;
                minHiZ = min(minHiZ, hiZSampler.SampleLevel(uv, mipF));
            }
        }
        return biasedMaxRevZ < minHiZ;
    }
}

// ---------------------------------------------------------------------------
// 3. ISubgroupMath & IPrecisionPolicy
// ---------------------------------------------------------------------------
public interface ISubgroupMath
{
    static const bool kIsWave32Guaranteed;
    static bool isWave32Preferred();
    static bool isWave32();
    static uint ballotCount(bool pred);
}

public struct SubgroupWave32 : ISubgroupMath
{
    public static const bool kIsWave32Guaranteed = true;
    [ForceInline]
    public static bool isWave32Preferred() { return true; }
    [ForceInline]
    public static bool isWave32() { return true; }
    [ForceInline]
    public static uint ballotCount(bool pred) { return countbits(WaveActiveBallot(pred).x); }
}

public struct SubgroupGeneric : ISubgroupMath
{
    public static const bool kIsWave32Guaranteed = false;
    [ForceInline]
    public static bool isWave32Preferred() { return false; }
    [ForceInline]
    public static bool isWave32() { return WaveGetLaneCount() == 32u; }
    [ForceInline]
    public static uint ballotCount(bool pred)
    {
        let b = WaveActiveBallot(pred);
        return countbits(b.x) + countbits(b.y) + countbits(b.z) + countbits(b.w);
    }
}

public interface IPrecisionPolicy
{
    associatedtype Scalar : __BuiltinFloatingPointType;
    associatedtype Vec2;
    associatedtype Vec3;
    associatedtype Vec4;
    static bool isFastHalf();
}

public struct PrecisionFloat : IPrecisionPolicy
{
    public typealias Scalar = float;
    public typealias Vec2 = float2;
    public typealias Vec3 = float3;
    public typealias Vec4 = float4;
    public static bool isFastHalf() { return false; }
}

public struct PrecisionFastHalf : IPrecisionPolicy
{
    public typealias Scalar = half;
    public typealias Vec2 = half2;
    public typealias Vec3 = half3;
    public typealias Vec4 = half4;
    public static bool isFastHalf() { return true; }
}

// ---------------------------------------------------------------------------
// 4. IPackedMath (Hardware 4x8-bit DP4A specialization seam)
// ---------------------------------------------------------------------------
public interface IPackedMath
{
    static int dot4(uint packedA, uint packedB);
    static int dot4I8Packed(uint packedA, uint packedB, int acc);
    static int dot4I8U8Packed(uint packedA, uint packedB, int acc);
}

public struct PackedMathScalar : IPackedMath
{
    [ForceInline]
    public static int dot4(uint packedA, uint packedB)
    {
        return dot4I8Packed(packedA, packedB, 0);
    }

    [ForceInline]
    public static int dot4I8Packed(uint packedA, uint packedB, int acc)
    {
        int sum = acc;
        [unroll]
        for (int i = 0; i < 4; ++i)
        {
            int a = int(int8_t((packedA >> (i * 8)) & 0xFFu));
            int b = int(int8_t((packedB >> (i * 8)) & 0xFFu));
            sum += a * b;
        }
        return sum;
    }

    [ForceInline]
    public static int dot4I8U8Packed(uint packedA, uint packedB, int acc)
    {
        int sum = acc;
        [unroll]
        for (int i = 0; i < 4; ++i)
        {
            int a = int(int8_t((packedA >> (i * 8)) & 0xFFu));
            int b = int((packedB >> (i * 8)) & 0xFFu);
            sum += a * b;
        }
        return sum;
    }
}

public struct PackedMathDp4a : IPackedMath
{
    [ForceInline]
    public static int dot4(uint packedA, uint packedB)
    {
        return dot4I8Packed(packedA, packedB, 0);
    }

    [ForceInline]
    public static int dot4I8Packed(uint packedA, uint packedB, int acc)
    {
        return dot4add_i8packed(packedA, packedB, acc);
    }

    [ForceInline]
    public static int dot4I8U8Packed(uint packedA, uint packedB, int acc)
    {
        __target_switch
        {
        case spirv:
            int prod = spirv_asm
            {
                OpExtension "SPV_KHR_integer_dot_product";
                OpCapability DotProductKHR;
                OpCapability DotProductInput4x8BitPackedKHR;
                result:$$int = OpSUDotKHR $packedA $packedB 0;
            };
            return prod + acc;
        default:
            return PackedMathScalar.dot4I8U8Packed(packedA, packedB, acc);
        }
    }
}
