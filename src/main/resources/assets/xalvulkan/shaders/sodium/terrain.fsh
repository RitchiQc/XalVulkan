#version 330 core

in vec4 vColor;
in vec2 vUV;
in float vFragDistance;
flat in float vCutoff;

out vec4 fragColor;

uniform Globals {
    mat4 Proj;
    mat4 ModelView;
    vec4 FogColor;
    vec4 FogRange;
    vec4 AtlasInfo;
    vec4 Misc;
};

uniform sampler2D u_BlockTex;

void main() {
    vec4 color = texture(u_BlockTex, vUV) * vColor;
    if (Misc.y > 0.5 && color.a < vCutoff) {
        discard;
    }
    float span = max(FogRange.w - FogRange.z, 0.0001);
    float fog = clamp((vFragDistance - FogRange.z) / span, 0.0, 1.0);
    fragColor = vec4(mix(color.rgb, FogColor.rgb, fog * FogColor.a), color.a);
}