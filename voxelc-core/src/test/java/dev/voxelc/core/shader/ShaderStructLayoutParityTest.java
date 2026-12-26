package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.RasterQuadLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.layout.TileMetaLayout;
import dev.voxelc.core.layout.TileWorkItemLayout;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract test verifying byte-for-byte field {@code Offset} and {@code ArrayStride} parity between
 * Slang GPU structs (via SPIR-V {@code OpMemberDecorate Offset}) and Java {@code *Layout} classes
 * across all 14 shared CPU/GPU structs.
 */
@Tag("contract")
final class ShaderStructLayoutParityTest {

    private static ShaderCompilerBackend compiler;
    private static Map<String, ShaderReflection.StructLayout> reflectedStructs;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
        reflectedStructs = new LinkedHashMap<>();

        for (ComputePassId pass :
                new ComputePassId[] {
                    ComputePassId.QUAD_SETUP,
                    ComputePassId.QUAD_SETUP_GENERAL,
                    ComputePassId.RASTER_LARRABEE_CUTOUT,
                    ComputePassId.TILE_PREFIX_SUM,
                    ComputePassId.BLIT_VOXEL,
                    ComputePassId.BLIT_GENERAL,
                    ComputePassId.ENV_SKY_CLOUDS
                }) {
            String mod =
                    pass.shaderPath().endsWith(".slang")
                            ? pass.shaderPath()
                                    .substring(0, pass.shaderPath().length() - ".slang".length())
                            : pass.shaderPath();
            CompiledArtifact artifact =
                    compiler.compile(
                            CompileRequest.classpath(
                                    mod,
                                    pass.entryPoint(),
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            collectStructs(SpirvInspector.inspect(artifact.bytecode()));
        }
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    private static void collectStructs(ShaderReflection reflection) {
        for (ShaderReflection.StructLayout layout : reflection.structs()) {
            reflectedStructs.putIfAbsent(layout.name(), layout);
        }
    }

    private static ShaderReflection.StructLayout findStruct(String baseName) {
        ShaderReflection.StructLayout exact = reflectedStructs.get(baseName);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, ShaderReflection.StructLayout> e : reflectedStructs.entrySet()) {
            if (e.getKey().startsWith(baseName + "_")) {
                return e.getValue();
            }
        }
        throw new AssertionError(
                "Missing SPIR-V StructLayout for '"
                        + baseName
                        + "' in "
                        + reflectedStructs.keySet());
    }

    private static void assertLayout(
            String slangName, int expectedStride, Map<String, Integer> expectedOffsets) {
        ShaderReflection.StructLayout actual = findStruct(slangName);
        assertEquals(expectedStride, actual.arrayStride(), slangName + " ArrayStride mismatch");

        Map<String, Integer> actualByName = new LinkedHashMap<>();
        for (ShaderReflection.StructField f : actual.fields()) {
            actualByName.put(f.name(), f.offset());
        }
        for (Map.Entry<String, Integer> expected : expectedOffsets.entrySet()) {
            Integer actualOffset = actualByName.get(expected.getKey());
            assertNotNull(
                    actualOffset,
                    slangName
                            + " missing field '"
                            + expected.getKey()
                            + "' in SPIR-V fields "
                            + actualByName.keySet());
            assertEquals(
                    expected.getValue(),
                    actualOffset,
                    slangName + "." + expected.getKey() + " offset mismatch");
        }
        assertEquals(
                expectedOffsets.size(),
                actual.fields().size(),
                slangName
                        + " field count mismatch: expected "
                        + expectedOffsets.keySet()
                        + " vs actual "
                        + actualByName.keySet());
        assertTrue(
                actual.paddingWasteRatio() <= 0.25,
                slangName + " padding waste too high: " + actual.paddingWasteRatio());
    }

    @Test
    void verifyAllFourteenSharedGpuStructsMatchJavaOffsetsAndStrides() {
        assertLayout(
                "QuadData",
                QuadData.BYTE_SIZE,
                Map.of(
                        "word0", QuadData.OFFSET_WORD0,
                        "word1", QuadData.OFFSET_WORD1));

        assertLayout(
                "TileWorkItem",
                TileWorkItemLayout.BYTE_SIZE,
                Map.of(
                        "tileId", TileWorkItemLayout.OFFSET_TILE_ID,
                        "quadOffset", TileWorkItemLayout.OFFSET_QUAD_OFFSET,
                        "quadCount", TileWorkItemLayout.OFFSET_QUAD_COUNT,
                        "flags", TileWorkItemLayout.OFFSET_FLAGS));

        assertLayout(
                "TileMeta",
                TileMetaLayout.BYTE_SIZE,
                Map.of(
                        "word0", TileMetaLayout.OFFSET_WORD0,
                        "word1", TileMetaLayout.OFFSET_WORD1,
                        "minRevZBits", TileMetaLayout.OFFSET_MIN_REV_Z_BITS,
                        "uniformPayloadLo32", TileMetaLayout.OFFSET_UNIFORM_PAYLOAD_LO32));

        assertLayout(
                "MaterialVariant",
                MaterialVariantLayout.BYTE_SIZE,
                Map.of(
                        "uvMin", MaterialVariantLayout.OFFSET_UV_MIN,
                        "uvMax", MaterialVariantLayout.OFFSET_UV_MAX,
                        "uvTransform", MaterialVariantLayout.OFFSET_UV_TRANSFORM,
                        "colorTexHandle", MaterialVariantLayout.OFFSET_COLOR_TEX_HANDLE));

        assertLayout(
                "MaterialEntry",
                MaterialEntryLayout.BYTE_SIZE,
                Map.of(
                        "variantOffset", MaterialEntryLayout.OFFSET_VARIANT_OFFSET,
                        "variantCount", MaterialEntryLayout.OFFSET_VARIANT_COUNT,
                        "tintType", MaterialEntryLayout.OFFSET_TINT_TYPE,
                        "flags", MaterialEntryLayout.OFFSET_FLAGS,
                        "overlayMatId", MaterialEntryLayout.OFFSET_OVERLAY_MAT_ID,
                        "colorTexHandle", MaterialEntryLayout.OFFSET_COLOR_TEX_HANDLE,
                        "alphaTexHandle", MaterialEntryLayout.OFFSET_ALPHA_TEX_HANDLE,
                        "animAndMacroId", MaterialEntryLayout.OFFSET_ANIM_AND_MACRO_ID));

        assertLayout(
                "DynamicAnimFrame",
                DynamicAnimFrameLayout.BYTE_SIZE,
                Map.of(
                        "uvOffsetA", DynamicAnimFrameLayout.OFFSET_UV_OFFSET_A,
                        "uvOffsetB", DynamicAnimFrameLayout.OFFSET_UV_OFFSET_B,
                        "uvSize", DynamicAnimFrameLayout.OFFSET_UV_SIZE,
                        "blendFactor", DynamicAnimFrameLayout.OFFSET_BLEND_FACTOR,
                        "flags", DynamicAnimFrameLayout.OFFSET_FLAGS));

        assertLayout(
                "SectionMeta",
                SectionMetaLayout.BYTE_SIZE,
                Map.ofEntries(
                        Map.entry("sectionCoord", SectionMetaLayout.OFFSET_SECTION_COORD),
                        Map.entry("voxelQuadOffset", SectionMetaLayout.OFFSET_VOXEL_QUAD_OFFSET),
                        Map.entry("voxelQuadCount", SectionMetaLayout.OFFSET_VOXEL_QUAD_COUNT),
                        Map.entry(
                                "generalQuadOffset", SectionMetaLayout.OFFSET_GENERAL_QUAD_OFFSET),
                        Map.entry("generalQuadCount", SectionMetaLayout.OFFSET_GENERAL_QUAD_COUNT),
                        Map.entry(
                                "packedModifyStamps",
                                SectionMetaLayout.OFFSET_PACKED_MODIFY_STAMPS),
                        Map.entry("lodAndFlags", SectionMetaLayout.OFFSET_LOD_AND_FLAGS),
                        Map.entry("lightGridSlot", SectionMetaLayout.OFFSET_LIGHT_GRID_SLOT),
                        Map.entry("reserved", SectionMetaLayout.OFFSET_RESERVED),
                        Map.entry("voxelDirEnd01", SectionMetaLayout.OFFSET_VOXEL_DIR_END_01),
                        Map.entry("voxelDirEnd23", SectionMetaLayout.OFFSET_VOXEL_DIR_END_23),
                        Map.entry("voxelDirEnd45", SectionMetaLayout.OFFSET_VOXEL_DIR_END_45),
                        Map.entry(
                                "uniformLightAndReserved",
                                SectionMetaLayout.OFFSET_UNIFORM_LIGHT_AND_RESERVED)));

        assertLayout(
                "MacroMaskHeader",
                MacroMaskHeaderLayout.BYTE_SIZE,
                Map.of(
                        "wordOffset", MacroMaskHeaderLayout.OFFSET_WORD_OFFSET,
                        "gridW", MacroMaskHeaderLayout.OFFSET_GRID_W,
                        "gridH", MacroMaskHeaderLayout.OFFSET_GRID_H,
                        "maxMipThreshold", MacroMaskHeaderLayout.OFFSET_MAX_MIP_THRESHOLD));

        assertLayout(
                "GeneralQuad",
                GeneralQuadLayout.BYTE_SIZE,
                Map.ofEntries(
                        Map.entry("origin", GeneralQuadLayout.OFFSET_ORIGIN),
                        Map.entry("packedMeta", GeneralQuadLayout.OFFSET_PACKED_META),
                        Map.entry("edgeU", GeneralQuadLayout.OFFSET_EDGE_U),
                        Map.entry("packedColor", GeneralQuadLayout.OFFSET_PACKED_COLOR),
                        Map.entry("edgeV", GeneralQuadLayout.OFFSET_EDGE_V),
                        Map.entry("packedLight", GeneralQuadLayout.OFFSET_PACKED_LIGHT),
                        Map.entry("uvOrigin", GeneralQuadLayout.OFFSET_UV_ORIGIN),
                        Map.entry("uvAxisU", GeneralQuadLayout.OFFSET_UV_AXIS_U),
                        Map.entry("uvAxisV", GeneralQuadLayout.OFFSET_UV_AXIS_V),
                        Map.entry("bakedShadeOrAux", GeneralQuadLayout.OFFSET_BAKED_SHADE_OR_AUX),
                        Map.entry("auxFlags", GeneralQuadLayout.OFFSET_AUX_FLAGS)));

        assertLayout(
                "ShadingUniforms",
                ShadingUniformsLayout.BYTE_SIZE,
                Map.of(
                        "fogColor", ShadingUniformsLayout.OFFSET_FOG_COLOR,
                        "fogDistances", ShadingUniformsLayout.OFFSET_FOG_DISTANCES,
                        "fogAndSky", ShadingUniformsLayout.OFFSET_FOG_AND_SKY,
                        "shadeXY", ShadingUniformsLayout.OFFSET_SHADE_XY,
                        "shadeZAndDepth", ShadingUniformsLayout.OFFSET_SHADE_Z_AND_DEPTH));

        assertLayout(
                "RasterQuad",
                RasterQuadLayout.BYTE_SIZE,
                Map.of(
                        "invH_row0", RasterQuadLayout.OFFSET_INV_H_ROW0,
                        "primId", RasterQuadLayout.OFFSET_PRIM_ID,
                        "invH_row1", RasterQuadLayout.OFFSET_INV_H_ROW1,
                        "rasterFlags", RasterQuadLayout.OFFSET_RASTER_FLAGS,
                        "invH_row2", RasterQuadLayout.OFFSET_INV_H_ROW2,
                        "maxNdcZ", RasterQuadLayout.OFFSET_MAX_NDC_Z,
                        "depthPlane", RasterQuadLayout.OFFSET_DEPTH_PLANE,
                        "edgeCornerBits", RasterQuadLayout.OFFSET_EDGE_CORNER_BITS));

        assertStd140Ubo("ShadingUniforms", ShadingUniformsLayout.BYTE_SIZE, null, null);

        assertLayout(
                "FrameUniforms",
                FrameUniformsLayout.BYTE_SIZE,
                Map.of(
                        "camRelViewProj", FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ,
                        "frustumPlanes", FrameUniformsLayout.OFFSET_FRUSTUM_PLANES,
                        "camSectionAndSlots", FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS,
                        "camFracAndMaxDist", FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST,
                        "viewportAndTiles", FrameUniformsLayout.OFFSET_VIEWPORT_AND_TILES,
                        "binAndDebug", FrameUniformsLayout.OFFSET_BIN_AND_DEBUG,
                        "timingAndClip", FrameUniformsLayout.OFFSET_TIMING_AND_CLIP,
                        "hiZParams", FrameUniformsLayout.OFFSET_HIZ_PARAMS,
                        "tuningParams", FrameUniformsLayout.OFFSET_TUNING_PARAMS,
                        "prevCamRelViewProj", FrameUniformsLayout.OFFSET_PREV_CAM_REL_VIEW_PROJ));
        // Slang compiles with column-major HLSL/JOML convention (row-vector mul), which lowers in
        // SPIR-V to OpMemberDecorate RowMajor + MatrixStride 16 (4 consecutive float4 columns).
        assertStd140Ubo(
                "FrameUniforms",
                FrameUniformsLayout.BYTE_SIZE,
                "camRelViewProj",
                ShaderReflection.MatrixOrder.ROW_MAJOR);
        assertStd140Ubo(
                "FrameUniforms",
                FrameUniformsLayout.BYTE_SIZE,
                "prevCamRelViewProj",
                ShaderReflection.MatrixOrder.ROW_MAJOR);

        assertLayout(
                "SkyAndCloudUniforms",
                SkyAndCloudUniformsLayout.BYTE_SIZE,
                Map.ofEntries(
                        Map.entry(
                                "invCamRelViewProj",
                                SkyAndCloudUniformsLayout.OFFSET_INV_CAM_REL_VIEW_PROJ),
                        Map.entry(
                                "skyColorAndMode",
                                SkyAndCloudUniformsLayout.OFFSET_SKY_COLOR_AND_MODE),
                        Map.entry("sunriseColor", SkyAndCloudUniformsLayout.OFFSET_SUNRISE_COLOR),
                        Map.entry(
                                "sunDirAndRain", SkyAndCloudUniformsLayout.OFFSET_SUN_DIR_AND_RAIN),
                        Map.entry(
                                "moonDirAndPhase",
                                SkyAndCloudUniformsLayout.OFFSET_MOON_DIR_AND_PHASE),
                        Map.entry(
                                "starRightAndBright",
                                SkyAndCloudUniformsLayout.OFFSET_STAR_RIGHT_AND_BRIGHT),
                        Map.entry(
                                "starUpAndHorizon",
                                SkyAndCloudUniformsLayout.OFFSET_STAR_UP_AND_HORIZON),
                        Map.entry(
                                "starFwdAndFlags",
                                SkyAndCloudUniformsLayout.OFFSET_STAR_FWD_AND_FLAGS),
                        Map.entry("cloudColor", SkyAndCloudUniformsLayout.OFFSET_CLOUD_COLOR),
                        Map.entry("cloudParams", SkyAndCloudUniformsLayout.OFFSET_CLOUD_PARAMS),
                        Map.entry(
                                "cloudGridAndDist",
                                SkyAndCloudUniformsLayout.OFFSET_CLOUD_GRID_AND_DIST),
                        Map.entry(
                                "endFlashDirAndSunAngle",
                                SkyAndCloudUniformsLayout.OFFSET_END_FLASH_AND_SUN_ANGLE),
                        Map.entry("sunUvRect", SkyAndCloudUniformsLayout.OFFSET_SUN_UV_RECT),
                        Map.entry("moonUvRect", SkyAndCloudUniformsLayout.OFFSET_MOON_UV_RECT),
                        Map.entry(
                                "endFlashUvRect",
                                SkyAndCloudUniformsLayout.OFFSET_END_FLASH_UV_RECT),
                        Map.entry("texSlots", SkyAndCloudUniformsLayout.OFFSET_TEX_SLOTS),
                        Map.entry(
                                "cloudGeomParams",
                                SkyAndCloudUniformsLayout.OFFSET_CLOUD_GEOM_PARAMS)));

        assertStd140Ubo(
                "SkyAndCloudUniforms",
                SkyAndCloudUniformsLayout.BYTE_SIZE,
                "invCamRelViewProj",
                ShaderReflection.MatrixOrder.ROW_MAJOR);
    }

    private static void assertStd140Ubo(
            String slangName,
            int expectedBytes,
            String matrixFieldName,
            ShaderReflection.MatrixOrder expectedMatrixOrder) {
        ShaderReflection.StructLayout actual = findStruct(slangName);
        assertEquals(
                expectedBytes,
                actual.arrayStride(),
                slangName + " total std140 byte size mismatch");
        assertEquals(
                0,
                actual.paddingBytes(),
                slangName
                        + " has implicit std140 padding holes (memberBytesSum="
                        + actual.memberBytesSum()
                        + ", stride="
                        + actual.arrayStride()
                        + ")");
        for (ShaderReflection.StructField f : actual.fields()) {
            assertEquals(
                    0,
                    f.offset() % 16,
                    slangName
                            + "."
                            + f.name()
                            + " offset "
                            + f.offset()
                            + " violates 16-byte std140 alignment");
        }
        if (matrixFieldName != null) {
            ShaderReflection.StructField matField =
                    actual.fields().stream()
                            .filter(f -> f.name().equals(matrixFieldName))
                            .findFirst()
                            .orElseThrow(() ->
                                    new AssertionError(
                                            slangName
                                                    + " missing matrix field "
                                                    + matrixFieldName));
            assertEquals(
                    16,
                    matField.matrixStride(),
                    slangName + "." + matrixFieldName + " MatrixStride must be 16");
            assertEquals(
                    expectedMatrixOrder,
                    matField.matrixOrder(),
                    slangName + "." + matrixFieldName + " MatrixOrder mismatch");
        }
    }
}
