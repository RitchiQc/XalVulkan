#version 450

// Terrain Sodium 0.8.x (CompactChunkVertex, stride 20) rendu en Vulkan natif.
layout(location = 0) in uvec2 a_Position;
layout(location = 1) in vec4 a_Color;
layout(location = 2) in uvec2 a_TexCoord;
layout(location = 3) in uvec4 a_LightAndData;

layout(location = 0) out vec4 v_Color;
layout(location = 1) out vec2 v_TexCoord;
layout(location = 2) out vec2 v_FragDistance;
layout(location = 3) flat out uint v_Material;

layout(set = 0, binding = 0, std140) uniform Globals {
    mat4 Projection;
    mat4 ModelView;
    vec4 FogColor;
    vec2 EnvironmentFog;
    vec2 RenderFog;
    vec2 TexCoordShrink;
    vec2 TexelSize;
    vec4 FogParams;
} u_Globals;

layout(set = 0, binding = 2) uniform sampler2D u_LightTex;

layout(push_constant) uniform Region {
    vec4 RegionOffset; // xyz = origine de region relative a la camera, w = cutout actif (0/1)
} u_Region;

const float POSITION_SCALE = 32.0 / 1048576.0;
const float POSITION_OFFSET = -8.0;

vec3 deinterleave(uvec2 data) {
    uvec3 hi = (uvec3(data.x) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    uvec3 lo = (uvec3(data.y) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    return (hi << 10u) | lo;
}

float texCoordOf(uint raw) {
    return float(raw & 0x7FFFu) / 32768.0;
}

float biasOf(uint raw) {
    return ((raw >> 15u) & 1u) == 1u ? 1.0 : -1.0;
}

void main() {
    vec3 local = vec3(deinterleave(a_Position)) * POSITION_SCALE + POSITION_OFFSET;
    uint section = a_LightAndData.w;
    uvec3 rel = (uvec3(section) >> uvec3(5u, 0u, 2u)) & uvec3(7u, 3u, 7u);
    vec3 position = local + u_Region.RegionOffset.xyz + vec3(rel) * 16.0;

    v_FragDistance = vec2(max(length(position.xz), abs(position.y)), length(position));
    gl_Position = u_Globals.Projection * u_Globals.ModelView * vec4(position, 1.0);

    vec2 tex = vec2(texCoordOf(a_TexCoord.x), texCoordOf(a_TexCoord.y));
    vec2 bias = vec2(biasOf(a_TexCoord.x), biasOf(a_TexCoord.y));
    v_TexCoord = bias * u_Globals.TexCoordShrink + tex;

    vec2 lightUV = vec2(a_LightAndData.xy) / 256.0;
    v_Color = a_Color * texture(u_LightTex, lightUV);
    v_Material = a_LightAndData.z;
}