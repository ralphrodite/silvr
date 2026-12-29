// Shared helpers. Prepended to every fragment shader after the version line and defines.

#if defined(CAMERA) && defined(HLG_YUV)
// Raw Y'CbCr of a 10-bit HLG camera buffer (GL_EXT_YUV_target), converted below.
uniform highp __samplerExternal2DY2YEXT uSrc;
#elif defined(CAMERA) && defined(HLG)
uniform highp samplerExternalOES uSrc;
#elif defined(CAMERA)
uniform mediump samplerExternalOES uSrc;
#elif defined(IMAGE)
uniform mediump sampler2D uSrc;
#endif

#if defined(CAMERA) || defined(IMAGE)
// Maps output uv (0..1, bottom-left origin) to source texture coordinates:
// crop, mirror, rotation and the producer's own transform folded into one matrix.
uniform mat4 uSrcMatrix;

vec3 sourceColor(vec2 uv) {
    return texture(uSrc, (uSrcMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
}
#endif

vec3 srgbToLinear(vec3 c) {
    c = max(c, vec3(0.0));
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c));
}

vec3 linearToSrgb(vec3 c) {
    c = max(c, vec3(0.0));
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}

#if defined(CAMERA) && defined(HLG)
// A 10-bit HLG camera source (the adb debug.silvr.preview_hdr test). Constants come from Hlg.kt.
uniform vec3 uHlg;              // BT.2100's a, b, c
uniform mat3 uHlgMatrix;        // linear BT.2020 -> linear sRGB
uniform float uHlgGain;         // puts HLG's reference white (75% signal) at 1.0
#ifdef HLG_YUV
uniform mat3 uYuvMatrix;        // BT.2020 Y'CbCr (chroma centred) -> R'G'B'
uniform vec3 uYuvOffset;        // limited-range black and chroma centre
uniform vec3 uYuvScale;         // limited-range spans
#endif

vec3 hlgInverseOetf(vec3 s) {
    vec3 low = s * s / 3.0;
    vec3 high = (exp((s - uHlg.z) / uHlg.x) + uHlg.y) / 12.0;
    return mix(low, high, step(0.5, s));
}

// The source as linear sRGB scene light.
vec3 sourceLinear(vec2 uv) {
    vec3 c = texture(uSrc, (uSrcMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
#ifdef HLG_YUV
    c = uYuvMatrix * ((c - uYuvOffset) * uYuvScale);
#endif
    return uHlgMatrix * hlgInverseOetf(clamp(c, 0.0, 1.0)) * uHlgGain;
}
#elif defined(CAMERA) || defined(IMAGE)
// The source as linear sRGB scene light.
vec3 sourceLinear(vec2 uv) {
    return srgbToLinear(sourceColor(uv));
}
#endif

float luma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// PCG 3D hash (Jarzynski & Olano 2020).
uvec3 pcg3d(uvec3 v) {
    v = v * 1664525u + 1013904223u;
    v.x += v.y * v.z; v.y += v.z * v.x; v.z += v.x * v.y;
    v ^= v >> 16u;
    v.x += v.y * v.z; v.y += v.z * v.x; v.z += v.x * v.y;
    return v;
}

vec3 hash3(uvec3 v) {
    return vec3(pcg3d(v)) * (1.0 / 4294967295.0);
}

// Three independent standard normal samples (Box-Muller).
vec3 gaussian3(uvec3 seed) {
    vec3 a = hash3(seed);
    vec3 b = hash3(seed ^ uvec3(0x9E3779B9u, 0x85EBCA6Bu, 0xC2B2AE35u));
    return sqrt(-2.0 * log(max(a, vec3(1e-7)))) * cos(6.2831853 * b);
}

// Single standard normal matching gaussian3(seed).g (1x log/sqrt/cos for monochrome grain).
float gaussianG(uvec3 seed) {
    float a = float(pcg3d(seed).y) * (1.0 / 4294967295.0);
    float b = float(pcg3d(seed ^ uvec3(0x9E3779B9u, 0x85EBCA6Bu, 0xC2B2AE35u)).y) * (1.0 / 4294967295.0);
    return sqrt(-2.0 * log(max(a, 1e-7))) * cos(6.2831853 * b);
}
