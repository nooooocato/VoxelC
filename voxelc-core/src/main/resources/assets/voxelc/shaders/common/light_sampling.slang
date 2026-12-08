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

public float2 sampleLightGridAtBase(
    StructuredBuffer<uint> lightGridWords,
    uint baseSectionWord,
    int3 localCoord)
{
    let byteIdx = lightGridByteIndex(localCoord);
    let wordIdx = baseSectionWord + (byteIdx >> 2u);
    let shift = (byteIdx & 0x3u) * 8u;
    let packedByte = (lightGridWords[wordIdx] >> shift) & 0xFFu;
    return unpackLightByte(packedByte);
}

public float2 sampleLightGrid(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    int3 localCoord)
{
    return sampleLightGridAtBase(lightGridWords, lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION, localCoord);
}

// Coalesced 3-voxel X-row read returning (xCenter-1, xCenter, xCenter+1) from a pre-hoisted
// section base word offset using at most 1-2 uint32 SSBO loads.
public void sampleLightGridRow3XAtBase(
    StructuredBuffer<uint> lightGridWords,
    uint baseSectionWord,
    int xCenter,
    int y,
    int z,
    out float2 rowOut[3])
{
    let py = clamp(y + 1, 0, 17);
    let pz = clamp(z + 1, 0, 17);
    let rowBase = uint((py * 18 + pz) * 18);

    let px0 = uint(clamp(xCenter, 0, 17));
    let px1 = uint(clamp(xCenter + 1, 0, 17));
    let px2 = uint(clamp(xCenter + 2, 0, 17));

    let b0 = rowBase + px0;
    let b1 = rowBase + px1;
    let b2 = rowBase + px2;

    let wIdx0 = b0 >> 2u;
    let wIdx1 = b1 >> 2u;
    let wIdx2 = b2 >> 2u;

    let word0 = lightGridWords[baseSectionWord + wIdx0];
    let word2 = (wIdx2 == wIdx0) ? word0 : lightGridWords[baseSectionWord + wIdx2];
    let word1 = (wIdx1 == wIdx0) ? word0 : word2;

    rowOut[0] = unpackLightByte((word0 >> ((b0 & 0x3u) * 8u)) & 0xFFu);
    rowOut[1] = unpackLightByte((word1 >> ((b1 & 0x3u) * 8u)) & 0xFFu);
    rowOut[2] = unpackLightByte((word2 >> ((b2 & 0x3u) * 8u)) & 0xFFu);
}

// Coalesced 3-voxel X-row read returning (xCenter-1, xCenter, xCenter+1) using at most 1-2 uint32 SSBO loads.
public void sampleLightGridRow3X(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    int xCenter,
    int y,
    int z,
    out float2 rowOut[3])
{
    sampleLightGridRow3XAtBase(
        lightGridWords, lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION, xCenter, y, z, rowOut);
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
    if (neighborLight.x <= 0.0 && neighborLight.y <= 0.0)
    {
        return centerLight;
    }
    if (neighborLight.y <= 0.0)
    {
        return float2(neighborLight.x, centerLight.y);
    }
    return neighborLight;
}

// Exact match to MC 26.3 LightCoordsUtil.smoothBlend(l0, l1, l2, center):
// Only substitutes zero/sky-zero neighbors when center sky > 2 or block > 2;
// in dark indoor corners (sky <= 2 && block <= 2), solid/zero neighbors remain 0.
public float2 smoothBlendCorner(float2 c00, float2 c10, float2 c01, float2 c11)
{
    let s10Blocked = (c10.x <= 0.0 && c10.y <= 0.0);
    let s01Blocked = (c01.x <= 0.0 && c01.y <= 0.0);
    let diag = (s10Blocked && s01Blocked) ? float2(0.0, 0.0) : c11;
    if (c00.y > 2.0 || c00.x > 2.0)
    {
        let n10 = fixZeroLightNeighbor(c00, c10);
        let n01 = fixZeroLightNeighbor(c00, c01);
        let n11 = fixZeroLightNeighbor(c00, diag);
        return (c00 + n10 + n01 + n11) * 0.25;
    }
    return (c00 + c10 + c01 + diag) * 0.25;
}

// 1D uniform quadratic B-spline weights for cell-centered 3-tap stencil (-1, 0, +1) with t in [0, 1].
// Guarantees C1 continuity (matching value AND first derivative across every voxel border),
// exact linearity on multi-block gradients (zero stepping), and radially isotropic corners (zero 4-pointed stars).
public float3 quadBSplineWeights(float t)
{
    let omt = 1.0 - t;
    return float3(0.5 * omt * omt, 0.5 + t - t * t, 0.5 * t * t);
}

public float evalBSpline3x3Float(
    float v00, float v10, float v20,
    float v01, float v11, float v21,
    float v02, float v12, float v22,
    float2 t)
{
    let wx = quadBSplineWeights(t.x);
    let wy = quadBSplineWeights(t.y);
    let r0 = v00 * wx.x + v10 * wx.y + v20 * wx.z;
    let r1 = v01 * wx.x + v11 * wx.y + v21 * wx.z;
    let r2 = v02 * wx.x + v12 * wx.y + v22 * wx.z;
    return r0 * wy.x + r1 * wy.y + r2 * wy.z;
}

// Evaluates 3x3 Quadratic B-Spline light coordinates with seamless solid-diagonal fallback:
// - When max(cL) > 2: solid zero neighbors substitute smoothly, and solid diagonal cells inherit
//   from their adjacent non-solid edge neighbor instead of cL so shared borders converge to 0.5*(L_A+L_B).
// - When max(cL) <= 2 (dark caves): evaluates raw 3x3 B-Spline directly (C1-continuous, no seams).
public float2 evalBSpline3x3SeamlessLight(
    float2 cL,
    float2 nU0, float2 nU1,
    float2 nV0, float2 nV1,
    float2 n00, float2 n10, float2 n11, float2 n01,
    float selfEmit,
    float2 t)
{
    let emitFloor = float2(selfEmit, 0.0);
    let bU0 = (nU0.x <= 0.0 && nU0.y <= 0.0);
    let bU1 = (nU1.x <= 0.0 && nU1.y <= 0.0);
    let bV0 = (nV0.x <= 0.0 && nV0.y <= 0.0);
    let bV1 = (nV1.x <= 0.0 && nV1.y <= 0.0);
    let m00 = (bU0 && bV0) ? float2(0.0, 0.0) : n00;
    let m10 = (bU1 && bV0) ? float2(0.0, 0.0) : n10;
    let m11 = (bU1 && bV1) ? float2(0.0, 0.0) : n11;
    let m01 = (bU0 && bV1) ? float2(0.0, 0.0) : n01;
    if (cL.x <= 2.0 && cL.y <= 2.0)
    {
        let lC  = max(cL,  emitFloor);
        let lU0 = max(nU0, emitFloor);
        let lU1 = max(nU1, emitFloor);
        let lV0 = max(nV0, emitFloor);
        let lV1 = max(nV1, emitFloor);
        let l00 = max(m00, emitFloor);
        let l10 = max(m10, emitFloor);
        let l11 = max(m11, emitFloor);
        let l01 = max(m01, emitFloor);
        return float2(
            evalBSpline3x3Float(l00.x, lV0.x, l10.x, lU0.x, lC.x, lU1.x, l01.x, lV1.x, l11.x, t),
            evalBSpline3x3Float(l00.y, lV0.y, l10.y, lU0.y, lC.y, lU1.y, l01.y, lV1.y, l11.y, t));
    }

    let lC  = max(cL, emitFloor);
    let lU0 = max(fixZeroLightNeighbor(cL, nU0), emitFloor);
    let lU1 = max(fixZeroLightNeighbor(cL, nU1), emitFloor);
    let lV0 = max(fixZeroLightNeighbor(cL, nV0), emitFloor);
    let lV1 = max(fixZeroLightNeighbor(cL, nV1), emitFloor);

    let d00Fb = (!bU0 && bV0) ? lU0 : ((bU0 && !bV0) ? lV0 : lC);
    let d10Fb = (!bU1 && bV0) ? lU1 : ((bU1 && !bV0) ? lV0 : lC);
    let d11Fb = (!bU1 && bV1) ? lU1 : ((bU1 && !bV1) ? lV1 : lC);
    let d01Fb = (!bU0 && bV1) ? lU0 : ((bU0 && !bV1) ? lV1 : lC);
    let l00 = max(fixZeroLightNeighbor(d00Fb, m00), emitFloor);
    let l10 = max(fixZeroLightNeighbor(d10Fb, m10), emitFloor);
    let l11 = max(fixZeroLightNeighbor(d11Fb, m11), emitFloor);
    let l01 = max(fixZeroLightNeighbor(d01Fb, m01), emitFloor);

    return float2(
        evalBSpline3x3Float(l00.x, lV0.x, l10.x, lU0.x, lC.x, lU1.x, l01.x, lV1.x, l11.x, t),
        evalBSpline3x3Float(l00.y, lV0.y, l10.y, lU0.y, lC.y, lU1.y, l01.y, lV1.y, l11.y, t));
}

// Evaluates one outer row (V0 or V1) of the 3x3 seamless B-spline light stencil without keeping
// the opposite outer row live in registers.
public float2 evalBSpline3x3RowAccum(
    float2 row0,
    float2 row1,
    float2 row2,
    float2 cL,
    float2 lC,
    float2 lU0,
    float2 lU1,
    bool bU0,
    bool bU1,
    bool isDark,
    float2 emitFloor,
    float3 wx,
    float wy)
{
    let bV = (row1.x <= 0.0 && row1.y <= 0.0);
    let m0 = (bU0 && bV) ? float2(0.0, 0.0) : row0;
    let m2 = (bU1 && bV) ? float2(0.0, 0.0) : row2;
    if (isDark)
    {
        let lL = max(m0, emitFloor);
        let lV = max(row1, emitFloor);
        let lR = max(m2, emitFloor);
        return (lL * wx.x + lV * wx.y + lR * wx.z) * wy;
    }
    let lV = max(fixZeroLightNeighbor(cL, row1), emitFloor);
    let dLFb = (!bU0 && bV) ? lU0 : ((bU0 && !bV) ? lV : lC);
    let dRFb = (!bU1 && bV) ? lU1 : ((bU1 && !bV) ? lV : lC);
    let lL = max(fixZeroLightNeighbor(dLFb, m0), emitFloor);
    let lR = max(fixZeroLightNeighbor(dRFb, m2), emitFloor);
    return (lL * wx.x + lV * wx.y + lR * wx.z) * wy;
}

// Unified GPU 3x3 Quadratic B-Spline light sampler for Stream 1 surfaces (dirt_path, beds,
// slabs, stairs, fences). Steps +0.01 outward so flush outer faces (1.0) cross into pos+face
// while inset faces (dirt_path 0.9375, beds 0.5625, slabs 0.5) stay in their own lit cell;
// falls back to +0.08 outward if the inner cell is light-opaque (0, 0).
public float2 sampleSurfaceBSpline3x3Light(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    float3 sectionLocalPos,
    float3 normal,
    float minBlockEmit)
{
    let absN = abs(normal);
    var samplePos = sectionLocalPos + normal * 0.01;
    var baseCoord = int3(floor(samplePos));
    var cL = sampleLightGrid(lightGridWords, lightGridSlot, baseCoord);
    if (cL.x <= 0.0 && cL.y <= 0.0)
    {
        samplePos = sectionLocalPos + normal * 0.08;
        baseCoord = int3(floor(samplePos));
        cL = sampleLightGrid(lightGridWords, lightGridSlot, baseCoord);
    }
    if (cL.x <= 0.0 && cL.y <= 0.0)
    {
        samplePos = sectionLocalPos - normal * 0.08;
        baseCoord = int3(floor(samplePos));
        cL = sampleLightGrid(lightGridWords, lightGridSlot, baseCoord);
    }

    int3 iU;
    int3 iV;
    float2 fracUV;
    if (absN.y >= absN.x && absN.y >= absN.z)
    {
        iU = int3(1, 0, 0);
        iV = int3(0, 0, 1);
        fracUV = saturate(samplePos.xz - float2(baseCoord.xz));
    }
    else if (absN.x >= absN.z)
    {
        iU = int3(0, 0, 1);
        iV = int3(0, 1, 0);
        fracUV = saturate(samplePos.zy - float2(baseCoord.zy));
    }
    else
    {
        iU = int3(1, 0, 0);
        iV = int3(0, 1, 0);
        fracUV = saturate(samplePos.xy - float2(baseCoord.xy));
    }

    let wx = quadBSplineWeights(fracUV.x);
    let wy = quadBSplineWeights(fracUV.y);
    let isDark = (cL.x <= 2.0 && cL.y <= 2.0);
    let emitFloor = float2(minBlockEmit, 0.0);
    let lC = max(cL, emitFloor);
    float2 nU0, nU1;
    if (iU.x == 1)
    {
        float2 rowC[3];
        sampleLightGridRow3X(lightGridWords, lightGridSlot, baseCoord.x, baseCoord.y, baseCoord.z, rowC);
        nU0 = rowC[0];
        nU1 = rowC[2];
    }
    else
    {
        nU0 = sampleLightGrid(lightGridWords, lightGridSlot, baseCoord - iU);
        nU1 = sampleLightGrid(lightGridWords, lightGridSlot, baseCoord + iU);
    }
    let bU0 = (nU0.x <= 0.0 && nU0.y <= 0.0);
    let bU1 = (nU1.x <= 0.0 && nU1.y <= 0.0);
    let lU0 = isDark ? max(nU0, emitFloor) : max(fixZeroLightNeighbor(cL, nU0), emitFloor);
    let lU1 = isDark ? max(nU1, emitFloor) : max(fixZeroLightNeighbor(cL, nU1), emitFloor);
    var accum = (lU0 * wx.x + lC * wx.y + lU1 * wx.z) * wy.y;

    for (int side = -1; side <= 1; side += 2)
    {
        let cMid = baseCoord + iV * side;
        float2 r0, r1, r2;
        if (iU.x == 1)
        {
            float2 row[3];
            sampleLightGridRow3X(lightGridWords, lightGridSlot, cMid.x, cMid.y, cMid.z, row);
            r0 = row[0];
            r1 = row[1];
            r2 = row[2];
        }
        else
        {
            r0 = sampleLightGrid(lightGridWords, lightGridSlot, cMid - iU);
            r1 = sampleLightGrid(lightGridWords, lightGridSlot, cMid);
            r2 = sampleLightGrid(lightGridWords, lightGridSlot, cMid + iU);
        }
        accum += evalBSpline3x3RowAccum(
            r0, r1, r2, cL, lC, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, side < 0 ? wy.x : wy.z);
    }
    return accum;
}

// Unified smooth 4-corner AO interpolator shared by Stream 0 and Stream 1:
// 45% Hermite blend softens 4-pointed star creases while preserving Indigo's AO spread & depth.
public float evalSmoothAo4(float ao00, float ao10, float ao11, float ao01, float2 t)
{
    let h = t * t * (3.0 - 2.0 * t);
    let a = lerp(t, h, 0.45);
    return lerp(lerp(ao00, ao10, a.x), lerp(ao01, ao11, a.x), a.y);
}

void sampleFluidColumnRow3X(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    int xCenter,
    int y,
    int z,
    bool isBottom,
    out float2 rowOut[3])
{
    float2 selfRow[3];
    sampleLightGridRow3X(lightGridWords, lightGridSlot, xCenter, y, z, selfRow);
    if (isBottom)
    {
        rowOut[0] = selfRow[0];
        rowOut[1] = selfRow[1];
        rowOut[2] = selfRow[2];
        return;
    }
    float2 aboveRow[3];
    sampleLightGridRow3X(lightGridWords, lightGridSlot, xCenter, y + 1, z, aboveRow);
    rowOut[0] = max(selfRow[0], aboveRow[0]);
    rowOut[1] = max(selfRow[1], aboveRow[1]);
    rowOut[2] = max(selfRow[2], aboveRow[2]);
}

// 3x3 Uniform Quadratic B-Spline smooth fluid light sampling (C1-continuous in XZ with
// seamless solid-shoreline fallback, eliminating vanilla FluidRenderer's flat per-cell seams).
public float2 sampleGeneralQuadSmoothLight(
    StructuredBuffer<uint> lightGridWords,
    uint lightGridSlot,
    float3 localPos,
    float3 normal)
{
    let isBottom = normal.y < -0.5;
    let samplePos = isBottom
        ? (localPos + float3(0.0, -0.5, 0.0))
        : (localPos - normal * 0.05);
    let baseCoord = int3(floor(samplePos));
    let fracXZ = saturate(samplePos.xz - float2(baseCoord.xz));

    let wx = quadBSplineWeights(fracXZ.x);
    let wy = quadBSplineWeights(fracXZ.y);
    float2 rowC[3];
    sampleFluidColumnRow3X(lightGridWords, lightGridSlot, baseCoord.x, baseCoord.y, baseCoord.z, isBottom, rowC);
    let cL = rowC[1];
    let isDark = (cL.x <= 2.0 && cL.y <= 2.0);
    let emitFloor = float2(0.0, 0.0);
    let bU0 = (rowC[0].x <= 0.0 && rowC[0].y <= 0.0);
    let bU1 = (rowC[2].x <= 0.0 && rowC[2].y <= 0.0);
    let lU0 = isDark ? rowC[0] : fixZeroLightNeighbor(cL, rowC[0]);
    let lU1 = isDark ? rowC[2] : fixZeroLightNeighbor(cL, rowC[2]);
    var accum = (lU0 * wx.x + cL * wx.y + lU1 * wx.z) * wy.y;

    float2 rowOuter[3];
    sampleFluidColumnRow3X(lightGridWords, lightGridSlot, baseCoord.x, baseCoord.y, baseCoord.z - 1, isBottom, rowOuter);
    accum += evalBSpline3x3RowAccum(
        rowOuter[0], rowOuter[1], rowOuter[2], cL, cL, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, wy.x);
    sampleFluidColumnRow3X(lightGridWords, lightGridSlot, baseCoord.x, baseCoord.y, baseCoord.z + 1, isBottom, rowOuter);
    accum += evalBSpline3x3RowAccum(
        rowOuter[0], rowOuter[1], rowOuter[2], cL, cL, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, wy.z);
    return accum;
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

public float3 evalQuadTriFloat3(float3 c0, float3 c1, float3 c2, float3 c3, float2 t)
{
    if (t.x >= t.y)
    {
        return c0 * (1.0 - t.x) + c1 * (t.x - t.y) + c2 * t.y;
    }
    return c0 * (1.0 - t.y) + c2 * t.x + c3 * (t.y - t.x);
}

// Smooth C-infinity bilinear interpolation for corners c0=(0,0), c1=(1,0), c2=(1,1), c3=(0,1).
// Eliminates hardware 2-triangle diagonal AO creases while remaining C0-continuous on all 4 edges.
public float3 evalQuadBilinearFloat3(float3 c0, float3 c1, float3 c2, float3 c3, float2 t)
{
    let bottom = lerp(c0, c1, t.x);
    let top = lerp(c3, c2, t.x);
    return lerp(bottom, top, t.y);
}

public float evalBakedVertexShadeSmooth(uint packedVertexShade, float2 uv, bool isTriangle)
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
    return evalSmoothAo4(s0, s1, s2, s3, t);
}

// Per-vertex lightmap * AO evaluated at each corner and smoothly bilinearly interpolated across quads
// (triangles use exact barycentric weights), eliminating diagonal AO creases while staying seamless.
public float3 evalBakedVertexLitColor(
    uint packedVertexLight,
    uint packedVertexShade,
    float2 uv,
    bool isTriangle,
    Sampler2D<float4> lightmapSampler)
{
    let c0 = lightmapSampler.SampleLevel(
        lightCoordsToLightmapUv(unpackBakedVertexLight(packedVertexLight, 0u)), 0.0).rgb
        * unpackBakedVertexShade(packedVertexShade, 0u);
    let c1 = lightmapSampler.SampleLevel(
        lightCoordsToLightmapUv(unpackBakedVertexLight(packedVertexLight, 1u)), 0.0).rgb
        * unpackBakedVertexShade(packedVertexShade, 1u);
    let c2 = lightmapSampler.SampleLevel(
        lightCoordsToLightmapUv(unpackBakedVertexLight(packedVertexLight, 2u)), 0.0).rgb
        * unpackBakedVertexShade(packedVertexShade, 2u);
    let t = clamp(uv, 0.0, 1.0);
    if (isTriangle)
    {
        let w0 = max(0.0, 1.0 - t.x - t.y);
        return c0 * w0 + c1 * t.x + c2 * t.y;
    }
    let c3 = lightmapSampler.SampleLevel(
        lightCoordsToLightmapUv(unpackBakedVertexLight(packedVertexLight, 3u)), 0.0).rgb
        * unpackBakedVertexShade(packedVertexShade, 3u);
    return evalQuadBilinearFloat3(c0, c1, c2, c3, t);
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
