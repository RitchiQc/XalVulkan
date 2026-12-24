#version 450

layout(location = 0) in vec4 v_Color;
layout(location = 1) in vec2 v_TexCoord;
layout(location = 2) in vec2 v_FragDistance;
layout(location = 3) flat in uint v_Material;

layout(location = 0) out vec4 fragColor;

layout(set = 0, binding = 0, std140) uniform Globals {
    mat4 Projection;
    mat4 ModelView;
    vec4 FogColor;
    vec2 EnvironmentFog;
    vec2 RenderFog;
    vec2 TexCoordShrink;
    vec2 TexelSize;
    vec4 FogParams; // x=envScale y=envBias z=renderScale w=renderBias
} u_Globals;

layout(set = 0, binding = 1) uniform sampler2D u_BlockTex;

layout(push_constant) uniform Region {
    vec4 RegionOffset; // w = cutout actif (0/1)
} u_Region;

const float CUTOFFS[4] = float[4](0.0, 0.01, 0.5, 1.0);

float linearFog(float distance, float start, float end) {
    return clamp((distance - start) / max(end - start, 0.0001), 0.0, 1.0);
}

void main() {
    vec4 color = texture(u_BlockTex, v_TexCoord) * v_Color;
    if (u_Region.RegionOffset.w > 0.5 && color.a < CUTOFFS[(v_Material >> 1u) & 3u]) {
        discard;
    }
    float envFog = clamp(v_FragDistance.y * u_Globals.FogParams.x + u_Globals.FogParams.y, 0.0, 1.0);
    float renderFog = clamp(v_FragDistance.x * u_Globals.FogParams.z + u_Globals.FogParams.w, 0.0, 1.0);
    fragColor = vec4(mix(color.rgb, u_Globals.FogColor.rgb, max(envFog, renderFog) * u_Globals.FogColor.a), color.a);
}