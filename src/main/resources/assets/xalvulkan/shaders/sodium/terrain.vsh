#version 330 core

in uvec2 Position;
in vec4 Color;
in uvec2 TexCoord;
in vec4 LightData;

out vec4 vColor;
out vec2 vUV;
out float vFragDistance;
flat out float vCutoff;

uniform Globals {
    mat4 Proj;
    mat4 ModelView;
    vec4 FogColor;
    vec4 FogRange;
    vec4 AtlasInfo;
    vec4 Misc;
};

uniform Region {
    vec4 RegionOffset;
};

uniform sampler2D u_LightTex;

const float POSITION_SCALE = 32.0 / 1048576.0;
const float POSITION_OFFSET = -8.0;
const float CUTOFFS[4] = float[4](0.0, 0.01, 0.5, 1.0);

uvec3 deinterleave(uvec2 data) {
    uvec3 hi = (uvec3(data.x) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    uvec3 lo = (uvec3(data.y) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    return (hi << 10u) | lo;
}

vec2 texCoordOf(uint raw) {
    return vec2(float(raw & 0x7FFFu) / 32768.0);
}

float biasOf(uint raw) {
    return ((raw >> 15u) & 1u) == 1u ? 1.0 : -1.0;
}

void main() {
    vec3 local = vec3(deinterleave(Position)) * POSITION_SCALE + POSITION_OFFSET;
    uint section = uint(LightData.w * 255.0 + 0.5);
    uvec3 rel = (uvec3(section) >> uvec3(5u, 0u, 2u)) & uvec3(7u, 3u, 7u);
    vec3 world = local + RegionOffset.xyz + vec3(rel) * 16.0;

    vec4 view = ModelView * vec4(world, 1.0);
    gl_Position = Proj * view;
    vFragDistance = length(view.xyz);

    vec2 uv = texCoordOf(TexCoord.x) + biasOf(TexCoord.x) * AtlasInfo.z;
    uv.y = texCoordOf(TexCoord.y) + biasOf(TexCoord.y) * AtlasInfo.w;
    vUV = uv;

    vec2 lightUV = LightData.xy * (255.0 / 256.0);
    vColor = Color * texture(u_LightTex, lightUV);

    uint material = uint(LightData.z * 255.0 + 0.5);
    vCutoff = CUTOFFS[(material >> 1u) & 3u];
}