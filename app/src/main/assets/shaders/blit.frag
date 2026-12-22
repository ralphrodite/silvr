// Draws uTex into the viewport, output uv mapped to texture uv by uUvMatrix (rotation for the
// video test's landscape frame shown upright in the viewfinder; identity into the encoder).

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex;
uniform mat4 uUvMatrix;

void main() {
    fragColor = vec4(texture(uTex, (uUvMatrix * vec4(vUv, 0.0, 1.0)).xy).rgb, 1.0);
}
