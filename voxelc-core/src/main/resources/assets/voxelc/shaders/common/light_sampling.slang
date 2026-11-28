module light_sampling;

// Unified 18x18x18 padded LightGrid sampling, baked vertex light unpacking,
// and exact 16x16 lightmap texel-center UV mapping (Spec 2.8, 5.1 #5, 6.1).

public static const uint LIGHT_GRID_DIM = 18u;
public static const uint LIGHT_GRID_BYTES_PER_SECTION = 5832u;
public static const uint LIGHT_GRID_WORDS_PER_SECTION = 1458u;

// Unified Spec 5.1 #5: exact 16x16 lightmap texel centers.
public float2 lightCoordsToLightmapUv(float2 blockSkyLight)
{
    return clamp(blockSkyLight * (1.0 / 16.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
}

uint lightGridByteIndex(int3 localCoord)
{
    let p = clamp(localCoord + int3(1, 1, 1), int3(0, 0, 0), int3(17, 17, 17));
    return uint((p.y * 18 + p.z) * 18 + p.x);
}

float2 unpackLightByte(uint byteVal)
{
    return float2(float(byteVal & 0xFu), float((byteVal >> 4u) & 0xFu));
}

public float2 sampleLightGrid(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    int3 localCoord)
{
    let byteIdx = lightGridByteIndex(localCoord);
    let wordIdx = lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION + (byteIdx >> 2u);
    let shift = (byteIdx & 0x3u) * 8u;
    let packedByte = (lightGridWords[wordIdx] >> shift) & 0xFFu;
    return unpackLightByte(packedByte);
}

// Coalesced 4-voxel X-row read returning (x0, x0+1, x0+2, x0+3) as float2[4].
public void sampleLightGridRowX(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    int x0,
    int y,
    int z,
    out float2 rowOut[4])
{
    let baseSectionWord = lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION;
    let py = clamp(y + 1, 0, 17);
    let pz = clamp(z + 1, 0, 17);
    let rowBase = uint((py * 18 + pz) * 18);

    [unroll]
    for (int i = 0; i < 4; ++i)
    {
        let px = uint(clamp(x0 + i + 1, 0, 17));
        let byteIdx = rowBase + px;
        let word = lightGridWords[baseSectionWord + (byteIdx >> 2u)];
        let shift = (byteIdx & 0x3u) * 8u;
        rowOut[i] = unpackLightByte((word >> shift) & 0xFFu);
    }
}

public float2 fixZeroLightNeighbor(float2 centerLight, float2 neighborLight)
{
    return (neighborLight.x <= 0.0 && neighborLight.y <= 0.0) ? centerLight : neighborLight;
}

public float2 smoothBlendCorner(float2 c00, float2 c10, float2 c01, float2 c11)
{
    let s10Blocked = (c10.x <= 0.0 && c10.y <= 0.0);
    let s01Blocked = (c01.x <= 0.0 && c01.y <= 0.0);
    let n10 = s10Blocked ? c00 : c10;
    let n01 = s01Blocked ? c00 : c01;
    // Match vanilla BlockModelLighter: when both side neighbors are solid/blocked,
    // skip the diagonal corner so outside skylight cannot leak through wall corners.
    let n11 = (s10Blocked && s01Blocked) ? c00 : fixZeroLightNeighbor(c00, c11);
    return (c00 + n10 + n01 + n11) * 0.25;
}

// Matches vanilla MC 26.3 FluidRenderer.getLightCoords:
// bottom face samples pos.below(); top and side faces take max(light(pos), light(pos.above())).
public float2 sampleGeneralQuadSmoothLight(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    float3 localPos,
    float3 normal)
{
    let samplePos = normal.y < -0.5
        ? (localPos + float3(0.0, -0.5, 0.0))
        : (localPos - normal * 0.05);
    let baseCoord = int3(floor(samplePos));
    let fracPos = saturate(samplePos - float3(baseCoord));

    let selfLight = sampleLightGrid(lightGridWords, lightGridSlot, baseCoord);
    let aboveLight = normal.y < -0.5
        ? selfLight
        : sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(0, 1, 0));
    let c00 = max(selfLight, aboveLight);

    let c10 = fixZeroLightNeighbor(c00, max(
        sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(1, 0, 0)),
        sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(1, 1, 0))));
    let c01 = fixZeroLightNeighbor(c00, max(
        sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(0, 0, 1)),
        sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(0, 1, 1))));
    let c11 = fixZeroLightNeighbor(c00, max(
        sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(1, 0, 1)),
        sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + int3(1, 1, 1))));

    let x0 = lerp(c00, c10, fracPos.x);
    let x1 = lerp(c01, c11, fracPos.x);
    return lerp(x0, x1, fracPos.z);
}

public float2 unpackBakedVertexLight(uint packedVertexLight, uint cornerIdx)
{
    let byteVal = (packedVertexLight >> ((cornerIdx & 0x3u) * 8u)) & 0xFFu;
    return unpackLightByte(byteVal);
}

public float unpackBakedVertexShade(uint packedVertexShade, uint cornerIdx)
{
    let byteVal = (packedVertexShade >> ((cornerIdx & 0x3u) * 8u)) & 0xFFu;
    return float(byteVal) * (1.0 / 255.0);
}

// Exact vanilla Minecraft quad-to-triangle (v0,v1,v2)+(v0,v2,v3) barycentric interpolation
// for corners c0=(0,0), c1=(1,0), c2=(1,1), c3=(0,1) split along diagonal c0 <-> c2.
public float evalQuadTriFloat(float c0, float c1, float c2, float c3, float2 t)
{
    if (t.x >= t.y)
    {
        return c0 * (1.0 - t.x) + c1 * (t.x - t.y) + c2 * t.y;
    }
    return c0 * (1.0 - t.y) + c2 * t.x + c3 * (t.y - t.x);
}

public float2 evalQuadTriFloat2(float2 c0, float2 c1, float2 c2, float2 c3, float2 t)
{
    if (t.x >= t.y)
    {
        return c0 * (1.0 - t.x) + c1 * (t.x - t.y) + c2 * t.y;
    }
    return c0 * (1.0 - t.y) + c2 * t.x + c3 * (t.y - t.x);
}

public float2 evalBakedVertexLight(uint packedVertexLight, float2 uv, bool isTriangle)
{
    let l0 = unpackBakedVertexLight(packedVertexLight, 0u);
    let l1 = unpackBakedVertexLight(packedVertexLight, 1u);
    let l2 = unpackBakedVertexLight(packedVertexLight, 2u);
    let t = clamp(uv, 0.0, 1.0);
    if (isTriangle)
    {
        let w0 = max(0.0, 1.0 - t.x - t.y);
        return l0 * w0 + l1 * t.x + l2 * t.y;
    }
    let l3 = unpackBakedVertexLight(packedVertexLight, 3u);
    return evalQuadTriFloat2(l0, l1, l2, l3, t);
}

public float evalBakedVertexShade(uint packedVertexShade, float2 uv, bool isTriangle)
{
    let s0 = unpackBakedVertexShade(packedVertexShade, 0u);
    let s1 = unpackBakedVertexShade(packedVertexShade, 1u);
    let s2 = unpackBakedVertexShade(packedVertexShade, 2u);
    let t = clamp(uv, 0.0, 1.0);
    if (isTriangle)
    {
        let w0 = max(0.0, 1.0 - t.x - t.y);
        return s0 * w0 + s1 * t.x + s2 * t.y;
    }
    let s3 = unpackBakedVertexShade(packedVertexShade, 3u);
    return evalQuadTriFloat(s0, s1, s2, s3, t);
}
