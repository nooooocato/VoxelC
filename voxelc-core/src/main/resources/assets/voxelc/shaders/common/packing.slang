module packing;

// Unified color, octahedral normal, and AO packing/unpacking (Spec 5.1 & 6.1).
// Fixes all 3 legacy packing/AO bugs:
//   1. decodeOct16Normal divides BOTH ox and oy by 255.0 (not 2.0).
//   2. evalAoShade uses 0.40 + 0.20 * aoVal (ceiling 1.00, not 0.98).
//   3. unpackCornerAo preserves exact CCW corner order (0,0), (1,0), (1,1), (0,1).

public uint packRgba8(float4 c)
{
    let q = uint4(clamp(c, 0.0, 1.0) * 255.0 + 0.5);
    return (q.r & 0xFFu)
         | ((q.g & 0xFFu) << 8u)
         | ((q.b & 0xFFu) << 16u)
         | ((q.a & 0xFFu) << 24u);
}

public float4 unpackRgba8(uint packed)
{
    return float4(
        float(packed & 0xFFu),
        float((packed >> 8u) & 0xFFu),
        float((packed >> 16u) & 0xFFu),
        float((packed >> 24u) & 0xFFu)
    ) * (1.0 / 255.0);
}

public float4 unpackArgb8(uint packed)
{
    return float4(
        float((packed >> 16u) & 0xFFu),
        float((packed >> 8u) & 0xFFu),
        float(packed & 0xFFu),
        float((packed >> 24u) & 0xFFu)
    ) * (1.0 / 255.0);
}

public uint2 packRgba16f(float4 c)
{
    return uint2(
        f32tof16(c.r) | (f32tof16(c.g) << 16u),
        f32tof16(c.b) | (f32tof16(c.a) << 16u)
    );
}

public float4 unpackRgba16f(uint2 packed)
{
    return float4(
        f16tof32(packed.x & 0xFFFFu),
        f16tof32((packed.x >> 16u) & 0xFFFFu),
        f16tof32(packed.y & 0xFFFFu),
        f16tof32((packed.y >> 16u) & 0xFFFFu)
    );
}

float2 octWrap(float2 v)
{
    return (1.0 - abs(v.yx)) * float2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0);
}

public uint encodeOct16Normal(float3 n)
{
    let l1 = abs(n.x) + abs(n.y) + abs(n.z);
    var p = l1 > 1e-6 ? (n.xy / l1) : float2(0.0, 0.0);
    if (n.z < 0.0)
    {
        p = octWrap(p);
    }
    let u = clamp(p * 0.5 + 0.5, 0.0, 1.0);
    let ox = uint(u.x * 255.0 + 0.5) & 0xFFu;
    let oy = uint(u.y * 255.0 + 0.5) & 0xFFu;
    return ox | (oy << 8u);
}

// Fixed Spec 5.1 #1: both ox and oy divide by 255.0.
public float3 decodeOct16Normal(uint oct16)
{
    let ox = float(oct16 & 0xFFu) * (2.0 / 255.0) - 1.0;
    let oy = float((oct16 >> 8u) & 0xFFu) * (2.0 / 255.0) - 1.0;
    var n = float3(ox, oy, 1.0 - abs(ox) - abs(oy));
    if (n.z < 0.0)
    {
        n.xy = octWrap(n.xy);
    }
    let lenSq = dot(n, n);
    return lenSq > 1e-12 ? (n * rsqrt(lenSq)) : float3(0.0, 1.0, 0.0);
}

public float3 encodeOct10Normal(float3 n)
{
    let l1 = abs(n.x) + abs(n.y) + abs(n.z);
    var p = l1 > 1e-6 ? (n.xy / l1) : float2(0.0, 0.0);
    if (n.z < 0.0)
    {
        p = octWrap(p);
    }
    return float3(clamp(p * 0.5 + 0.5, 0.0, 1.0), 0.0);
}

public float3 decodeOct10Normal(float2 enc)
{
    let p = enc * 2.0 - 1.0;
    var n = float3(p.x, p.y, 1.0 - abs(p.x) - abs(p.y));
    if (n.z < 0.0)
    {
        n.xy = octWrap(n.xy);
    }
    let lenSq = dot(n, n);
    return lenSq > 1e-12 ? (n * rsqrt(lenSq)) : float3(0.0, 1.0, 0.0);
}

// Fixed Spec 5.1 #3: CCW corner order:
//   x = ao0 (0,0), y = ao1 (1,0), z = ao2 (1,1), w = ao3 (0,1).
public float4 unpackCornerAo(uint cornerAoBits)
{
    return float4(
        float(cornerAoBits & 0x3u),
        float((cornerAoBits >> 2u) & 0x3u),
        float((cornerAoBits >> 4u) & 0x3u),
        float((cornerAoBits >> 6u) & 0x3u)
    );
}

// Fixed Spec 5.1 #2: unified 0.40 floor -> aoVal in [0..3] maps to [0.40, 0.60, 0.80, 1.00].
public float evalAoShade(float aoVal)
{
    return clamp(0.40 + 0.20 * aoVal, 0.40, 1.00);
}

// Bilinearly interpolates CCW corner AO (ao0=(0,0), ao1=(1,0), ao2=(1,1), ao3=(0,1)).
public float evalBilinearCornerAo(uint cornerAoBits, float2 uv)
{
    let ao = unpackCornerAo(cornerAoBits);
    let t = clamp(uv, 0.0, 1.0);
    let bottom = lerp(ao.x, ao.y, t.x);
    let top = lerp(ao.w, ao.z, t.x);
    return evalAoShade(lerp(bottom, top, t.y));
}
