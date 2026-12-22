in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uScene;       // content inside uFrame, bottom-left uv origin
uniform vec2 uScreen;
uniform vec4 uFrame;            // x0, y0, x1, y1
uniform float uHighlightWarn;   // > 0.5 draws subtle diagonal amber zebras on clipped highlights
uniform float uTime;
uniform float uFocusPeak;       // > 0.5 draws crisp edge-highlight peaking on sharp edges
uniform vec3 uFocusAccent;      // accent color matching active film theme

float focusEdge(vec2 sampleUv) {
    vec2 texel = 1.5 / vec2(max(textureSize(uScene, 0), ivec2(1)));
    float l = luma(texture(uScene, clamp(sampleUv - vec2(texel.x, 0.0), 0.0, 1.0)).rgb);
    float r = luma(texture(uScene, clamp(sampleUv + vec2(texel.x, 0.0), 0.0, 1.0)).rgb);
    float d = luma(texture(uScene, clamp(sampleUv - vec2(0.0, texel.y), 0.0, 1.0)).rgb);
    float u = luma(texture(uScene, clamp(sampleUv + vec2(0.0, texel.y), 0.0, 1.0)).rgb);
    float grad = length(vec2(r - l, u - d));
    return smoothstep(0.16, 0.42, grad);
}

void main() {
    vec2 p = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    vec2 inside = min(p - uFrame.xy, uFrame.zw - p);
    float coverage = clamp(min(inside.x, inside.y) + 0.5, 0.0, 1.0);
    float fw = max(uFrame.z - uFrame.x, 1.0);
    float fh = max(uFrame.w - uFrame.y, 1.0);
    vec2 uv = vec2((p.x - uFrame.x) / fw, 1.0 - (p.y - uFrame.y) / fh);
    vec3 c = coverage > 0.0 ? texture(uScene, clamp(uv, 0.0, 1.0)).rgb : vec3(0.0);

    if (coverage > 0.0 && uHighlightWarn > 0.5) {
        float pxLuma = luma(c);
        if (pxLuma >= 0.96) {
            float band = fract((p.x + p.y) / 14.0 - uTime * 0.9);
            float stripe = step(0.55, band);
            c = mix(c, vec3(0.95, 0.56, 0.21), 0.72 * stripe);
        }
    }

    if (coverage > 0.0 && uFocusPeak > 0.5) {
        float edge = focusEdge(clamp(uv, 0.0, 1.0));
        c = mix(c, uFocusAccent, 0.65 * edge);
    }

    fragColor = vec4(c * coverage, 1.0);
}
