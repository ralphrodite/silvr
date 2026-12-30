/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: API 31/33 guards and pre-allocated uniform buffers for zero-alloc 60fps draw.
 */
package app.silvr.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density

/**
 * Upper bound on shapes merged into one surface (one [GlassGroup]). The
 * shader's uniform arrays are fixed-size; members beyond this draw on their own.
 */
const val MAX_GLASS_SHAPES = 8

/**
 * AGSL shader rendering up to [MAX_GLASS_SHAPES] glass shapes in one pass:
 * smooth-union SDF -> beveled height field -> refracted backdrop with chromatic
 * aberration -> per-shape tint blending -> 45-degree directional Fresnel rim lighting.
 */
internal val GlassShaderSource = """
    uniform shader background;

    // Per-shape geometry (indices 0..count-1 are valid).
    uniform int count;
    uniform float2 centers[$MAX_GLASS_SHAPES];
    uniform float2 halfSizes[$MAX_GLASS_SHAPES];
    // Corner radii: x = top-left, y = top-right, z = bottom-right, w = bottom-left.
    uniform float4 cornerRadii[$MAX_GLASS_SHAPES];
    // rgb = tint color, a = tint strength (0 = clear glass).
    uniform float4 tints[$MAX_GLASS_SHAPES];
    // How far each shape reaches to blob with its neighbors (see sceneSDF).
    uniform float mergeRadii[$MAX_GLASS_SHAPES];

    // Shared appearance.
    uniform float extrusion;
    uniform float bevelWidth;
    uniform float strength;
    uniform float aberration;
    uniform float lightAngle;
    uniform float fresnelPower;
    uniform float rimSharpness;
    uniform float rimStrength;
    uniform float rimFloor;

    const int MAX_GLASS = $MAX_GLASS_SHAPES;
    const float eps = 2.0;

    float sdRoundedRect(float2 p, float2 halfSize, float4 radii) {
        float2 side = p.x > 0.0 ? radii.yz : radii.xw;
        float cornerRadius = p.y > 0.0 ? side.y : side.x;
        cornerRadius = clamp(cornerRadius, 0.0, min(halfSize.x, halfSize.y));
        float2 q = abs(p) - halfSize + cornerRadius;
        return -(length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cornerRadius);
    }

    float smoothUnion(float a, float b, float k) {
        if (k <= 0.0) {
            return max(a, b);
        }
        float h = clamp(0.5 + 0.5 * (a - b) / k, 0.0, 1.0);
        return mix(b, a, h) + k * h * (1.0 - h);
    }

    float sceneSDF(float2 point) {
        float d = -1.0e5;
        float nearest = -1.0e5;
        float nearestMerge = 0.0;
        for (int i = 0; i < MAX_GLASS; i++) {
            if (i >= count) break;
            float di = sdRoundedRect(point - centers[i], halfSizes[i], cornerRadii[i]);
            float merge = mergeRadii[i];
            d = smoothUnion(d, di, max(merge, nearestMerge));
            if (di > nearest) {
                nearest = di;
                nearestMerge = merge;
            }
        }
        return d;
    }

    float sceneSDFTint(float2 point, out float4 tint) {
        float d = -1.0e5;
        float nearest = -1.0e5;
        float nearestMerge = 0.0;
        tint = float4(0.0);
        for (int i = 0; i < MAX_GLASS; i++) {
            if (i >= count) break;
            float di = sdRoundedRect(point - centers[i], halfSizes[i], cornerRadii[i]);
            float merge = mergeRadii[i];
            float k = max(merge, nearestMerge);
            float h = k <= 0.0
                ? (d > di ? 1.0 : 0.0)
                : clamp(0.5 + 0.5 * (d - di) / k, 0.0, 1.0);
            tint = mix(tints[i], tint, h);
            d = smoothUnion(d, di, k);
            if (di > nearest) {
                nearest = di;
                nearestMerge = merge;
            }
        }
        return d;
    }

    float sceneHeight(float2 point) {
        float d = sceneSDF(point);
        float t = clamp(d / bevelWidth, 0.0, 1.0);
        return extrusion * sqrt(1.0 - (1.0 - t) * (1.0 - t));
    }

    float3 sceneNormal(float2 point) {
        float hL = sceneHeight(point - float2(eps, 0.0));
        float hR = sceneHeight(point + float2(eps, 0.0));
        float hD = sceneHeight(point - float2(0.0, eps));
        float hU = sceneHeight(point + float2(0.0, eps));
        return normalize(float3(hL - hR, hD - hU, 2.0 * eps));
    }

    half4 main(float2 point) {
        float4 tint;
        float d = sceneSDFTint(point, tint);
        float aa = 1.0;
        float mask = smoothstep(-aa, aa, d);
        if (mask <= 0.0) {
            return half4(0.0);
        }

        // Fast-path flat interior: skips four sceneNormal SDF evaluations.
        if (d > bevelWidth + eps) {
            half3 seen = background.eval(point).rgb;
            return half4(mix(seen, half3(tint.rgb), tint.a), 1.0);
        }

        float3 n = sceneNormal(point);

        float3 viewDir = float3(0.0, 0.0, 1.0);
        float eta = 1.0 / 1.5;
        float3 refracted = refract(viewDir, n, eta);

        float2 offset = refracted.xy * strength;
        float2 abOffset = refracted.xy * aberration;
        half r = background.eval(point + offset + abOffset).r;
        half g = background.eval(point + offset).g;
        half b = background.eval(point + offset - abOffset).b;
        half3 refracted_color = half3(r, g, b);

        half3 tinted_color = mix(refracted_color, half3(tint.rgb), tint.a);

        // Angled, mirrored Fresnel rim lighting.
        float fresnel = pow(1.0 - dot(n, viewDir), fresnelPower);
        float2 lightDir = float2(cos(lightAngle), sin(lightAngle));
        float2 rimDir = normalize(n.xy + float2(1e-5, 0.0));
        float axis = dot(rimDir, lightDir);
        float directional = pow(abs(axis), rimSharpness);
        float rim = fresnel * (rimFloor + (1.0 - rimFloor) * directional) * rimStrength;
        half3 lit = clamp(tinted_color + half3(rim), 0.0, 1.0);

        return mix(half4(0.0), half4(lit, 1.0), mask);
    }
""".trimIndent()

/** Pre-allocated uniform arrays reused across frames to avoid 60fps heap churn. */
internal class GlassUniformBuffers {
    var count: Int = -1
        private set
    val centers = FloatArray(MAX_GLASS_SHAPES * 2)
    val halfSizes = FloatArray(MAX_GLASS_SHAPES * 2)
    val radii = FloatArray(MAX_GLASS_SHAPES * 4)
    val tints = FloatArray(MAX_GLASS_SHAPES * 4)
    val merges = FloatArray(MAX_GLASS_SHAPES)

    /**
     * Populates the uniform arrays in place and returns `true` only when at least one active
     * shape uniform or the shape count changed since the previous call.
     */
    fun update(
        members: List<GlassMember>,
        groupMergePx: Float,
        origin: Offset,
    ): Boolean {
        val newCount = minOf(members.size, MAX_GLASS_SHAPES)
        var changed = newCount != count
        count = newCount
        for (i in 0 until newCount) {
            val b = members[i].bounds
            val merge = maxOf(b.mergeRadius, groupMergePx)
            if (merges[i] != merge) {
                merges[i] = merge
                changed = true
            }

            val cx = b.center.x - origin.x
            val cy = b.center.y - origin.y
            val i2 = i * 2
            if (centers[i2] != cx) {
                centers[i2] = cx
                changed = true
            }
            if (centers[i2 + 1] != cy) {
                centers[i2 + 1] = cy
                changed = true
            }

            val hw = b.halfSize.width
            val hh = b.halfSize.height
            if (halfSizes[i2] != hw) {
                halfSizes[i2] = hw
                changed = true
            }
            if (halfSizes[i2 + 1] != hh) {
                halfSizes[i2 + 1] = hh
                changed = true
            }

            val i4 = i * 4
            val tl = b.cornerRadii.topLeft
            val tr = b.cornerRadii.topRight
            val br = b.cornerRadii.bottomRight
            val bl = b.cornerRadii.bottomLeft
            if (radii[i4] != tl) {
                radii[i4] = tl
                changed = true
            }
            if (radii[i4 + 1] != tr) {
                radii[i4 + 1] = tr
                changed = true
            }
            if (radii[i4 + 2] != br) {
                radii[i4 + 2] = br
                changed = true
            }
            if (radii[i4 + 3] != bl) {
                radii[i4 + 3] = bl
                changed = true
            }

            val r = b.tint.red
            val g = b.tint.green
            val blColor = b.tint.blue
            val a = b.tint.alpha
            if (tints[i4] != r) {
                tints[i4] = r
                changed = true
            }
            if (tints[i4 + 1] != g) {
                tints[i4 + 1] = g
                changed = true
            }
            if (tints[i4 + 2] != blColor) {
                tints[i4 + 2] = blColor
                changed = true
            }
            if (tints[i4 + 3] != a) {
                tints[i4 + 3] = a
                changed = true
            }
        }
        return changed
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun RuntimeShader.setGlassAppearanceUniforms(
    density: Density,
    appearance: GlassAppearance,
) = with(density) {
    setFloatUniform("extrusion", appearance.extrusion.toPx())
    setFloatUniform("bevelWidth", appearance.bevelWidth.toPx())
    setFloatUniform("strength", appearance.strength)
    setFloatUniform("aberration", appearance.aberration)
    setFloatUniform("lightAngle", LIGHT_ANGLE_RAD)
    setFloatUniform("fresnelPower", 1f)
    setFloatUniform("rimSharpness", 4f)
    setFloatUniform("rimStrength", 0.55f)
    setFloatUniform("rimFloor", 0.14f)
}

private val LIGHT_ANGLE_RAD = Math.toRadians(45.0).toFloat()

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun RuntimeShader.uploadGlassGeometryUniforms(buffers: GlassUniformBuffers) {
    setIntUniform("count", buffers.count.coerceAtLeast(0))
    setFloatUniform("centers", buffers.centers)
    setFloatUniform("halfSizes", buffers.halfSizes)
    setFloatUniform("cornerRadii", buffers.radii)
    setFloatUniform("tints", buffers.tints)
    setFloatUniform("mergeRadii", buffers.merges)
}

internal fun glassSampleReach(
    appearance: GlassAppearance,
    mergeRadiusPx: Float,
    blurRadiusPx: Float,
): Float = mergeRadiusPx + appearance.strength + appearance.aberration + blurRadiusPx

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun glassShaderRenderEffect(
    shader: RuntimeShader,
    blurEffect: RenderEffect?,
): RenderEffect {
    val refraction = RenderEffect.createRuntimeShaderEffect(shader, "background")
    return if (blurEffect == null) refraction else RenderEffect.createChainEffect(refraction, blurEffect)
}

@RequiresApi(Build.VERSION_CODES.S)
internal fun glassBlurRenderEffect(blurRadiusPx: Float): RenderEffect =
    RenderEffect.createBlurEffect(blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP)
