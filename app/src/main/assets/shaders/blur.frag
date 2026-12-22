// Separable Gaussian using bilinear taps: each pair weight covers two texels.

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex;
uniform vec2 uStep;             // one texel along the blur direction
uniform float uCenter;
uniform int uTaps;
uniform float uOffsets[8];
uniform float uWeights[8];

void main() {
    vec3 c = texture(uTex, vUv).rgb * uCenter;
    for (int i = 0; i < 8; i++) {
        if (i >= uTaps) break;
        vec2 o = uStep * uOffsets[i];
        c += (texture(uTex, vUv + o).rgb + texture(uTex, vUv - o).rgb) * uWeights[i];
    }
    fragColor = vec4(c, 1.0);
}
