module shading_common;

// Facade re-exporting split shading, resolution, and lighting/fog modules so external
// Shader Pack consumers importing api/voxelc_api.slang remain 100% compatible.
__exported import common.lighting_fog;
__exported import common.general_quad_resolve;
__exported import common.general_shading;
