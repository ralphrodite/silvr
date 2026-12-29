// Film development: exposure -> halation -> grain -> spektrafilm LUT (film + print).
// With HALO_PREFILTER it instead writes the exposure image the halation blurs start from.
//
// Exposure is carried in the LUT's input domain: linear light scaled so the LUT's
// sRGB-encoded 1.0 is its brightest input. uLutScale converts back to the film frame,
// where 0.18 is middle grey.

in vec2 vUv;
out vec4 fragColor;

uniform float uGain;            // source linear -> LUT-domain linear (film exposure offset included)
uniform vec2 uScatter;          // 3x3 binomial tap spacing in output uv (0 = no scatter)

uniform mat3 uCamera;           // the preview's linear sRGB -> the develop's (CameraColor); identity for stills

vec3 sceneLinear(vec2 uv) {
    return max(uCamera * sourceLinear(uv), vec3(0.0));
}

vec3 exposure(vec2 uv) {
    if (uScatter.x > 0.0) {
        vec3 c = sceneLinear(uv) * 4.0;
        vec2 dx = vec2(uScatter.x, 0.0);
        vec2 dy = vec2(0.0, uScatter.y);
        c += 2.0 * (sceneLinear(uv + dx) + sceneLinear(uv - dx)
                  + sceneLinear(uv + dy) + sceneLinear(uv - dy));
        c += sceneLinear(uv + dx + dy) + sceneLinear(uv + dx - dy)
           + sceneLinear(uv - dx + dy) + sceneLinear(uv - dx - dy);
        return c * (uGain / 16.0);
    }
    return sceneLinear(uv) * uGain;
}

#ifdef HALO_PREFILTER

void main() {
    fragColor = vec4(exposure(vUv), 1.0);
}

#else

uniform highp sampler3D uLut;
uniform float uLutSize;
uniform float uLutScale;        // LUT-domain linear per film-frame linear

uniform float uHaloOn;
uniform sampler2D uHalo1;       // exposure blurred by sigma, sigma*sqrt(2), sigma*sqrt(3)
uniform sampler2D uHalo2;
uniform sampler2D uHalo3;
uniform vec3 uHaloW1;           // per-channel strength x bounce weight
uniform vec3 uHaloW2;
uniform vec3 uHaloW3;
uniform vec3 uHaloNorm;         // 1 / (1 + total strength) when spektrafilm renormalizes

uniform vec3 uGrainSigma;       // negative density std-dev at 50% development, per layer (0 = off)
uniform vec2 uGrainBlur;        // centre and neighbour weights of spektrafilm's grain blur
uniform float uGrainSeed;
uniform float uPositive;        // 1 = reversal slide stock (grain peaks in shadow dye density)
uniform float uBw;              // 1 = achromatic monochrome silver grain

uniform float uCompare;         // 1 = pass the source through untouched

const float NEG_DMAX = 2.2;     // typical colour-negative density range above base
const float NEG_GAMMA = 0.65;   // colour-negative contrast (density per log10 exposure)
const float SLIDE_DMAX = 3.2;   // reversal dye density ceiling
const float SLIDE_GAMMA = 1.6;  // reversal slide contrast

void main() {
    if (uCompare > 0.5) {
#if defined(CAMERA) && defined(HLG)
        fragColor = vec4(linearToSrgb(clamp(sourceLinear(vUv), 0.0, 1.0)), 1.0);
#else
        fragColor = vec4(sourceColor(vUv), 1.0);
#endif
        return;
    }

    vec3 e = exposure(vUv);

    if (uHaloOn > 0.5) {
        vec3 halo = uHaloW1 * texture(uHalo1, vUv).rgb
                  + uHaloW2 * texture(uHalo2, vUv).rgb
                  + uHaloW3 * texture(uHalo3, vUv).rgb;
        e = (e + halo) * uHaloNorm;
    }

    if (uGrainSigma.g > 0.0) {
        // Silver grain is binomial in the developed fraction of each layer, so its density noise
        // peaks in the mid-tones. Reversal films hold dye in shadows and clear in highlights.
        vec3 eFilm = max(e / uLutScale, vec3(1e-6));
        bool isPositive = uPositive > 0.5;
        float gamma = isPositive ? SLIDE_GAMMA : NEG_GAMMA;
        float dmax = isPositive ? SLIDE_DMAX : NEG_DMAX;
        vec3 logRel = log2(eFilm / 0.18) * 0.30103;
        vec3 density = isPositive
            ? (1.3 - gamma * logRel)
            : (0.9 + gamma * logRel);
        vec3 p = clamp(density / dmax, isPositive ? 0.005 : 0.02, 0.98);
        uvec3 s = uvec3(uvec2(gl_FragCoord.xy), uint(uGrainSeed));
        vec3 n;
        if (uBw > 0.5) {
            float g = uGrainBlur.x * gaussianG(s)
                    + uGrainBlur.y * (gaussianG(s + uvec3(1u, 0u, 0u)) + gaussianG(s - uvec3(1u, 0u, 0u))
                                    + gaussianG(s + uvec3(0u, 1u, 0u)) + gaussianG(s - uvec3(0u, 1u, 0u)));
            n = vec3(g);
        } else {
            n = uGrainBlur.x * gaussian3(s)
              + uGrainBlur.y * (gaussian3(s + uvec3(1u, 0u, 0u)) + gaussian3(s - uvec3(1u, 0u, 0u))
                              + gaussian3(s + uvec3(0u, 1u, 0u)) + gaussian3(s - uvec3(0u, 1u, 0u)));
        }
        vec3 dDensity = uGrainSigma * 2.0 * sqrt(p * (1.0 - p)) * n;
        e *= exp2(dDensity / gamma * 3.3219281);
    }

    vec3 coord = linearToSrgb(clamp(e, 0.0, 1.0));
    coord = coord * ((uLutSize - 1.0) / uLutSize) + 0.5 / uLutSize;
    fragColor = vec4(texture(uLut, coord).rgb, 1.0);
}

#endif
