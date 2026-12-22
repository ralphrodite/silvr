package app.silvr.film

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * BT.2100's HLG curve and BT.2020 colour, for the viewfinder's 10-bit HLG source
 * (`debug.silvr.preview_hdr`, docs/plan-video-test.md). HLG's camera curve is scene-referred, so
 * its inverse gives light proportional to the scene. The viewfinder shader (common.glsl, `HLG`)
 * takes these constants as uniforms, so this file is their one source.
 */
object Hlg {
    /** BT.2100's a, b and c. */
    const val A = 0.17883277
    val B = 1.0 - 4.0 * A
    val C = 0.5 - A * ln(4.0 * A)

    /** Scene light (0–1) to HLG signal (0–1): BT.2100's OETF. */
    fun oetf(e: Double): Double = if (e <= 1.0 / 12.0) sqrt(3.0 * e) else A * ln(12.0 * e - B) + C

    /** HLG signal (0–1) to scene light (0–1). */
    fun inverseOetf(s: Double): Double = if (s <= 0.5) s * s / 3.0 else (exp((s - C) / A) + B) / 12.0

    /** BT.2408's reference (diffuse) white: 75% HLG signal. */
    const val REFERENCE_WHITE_SIGNAL = 0.75

    /** The gain that puts reference white at 1.0, where the sRGB preview has white: about 3.77. */
    val referenceWhiteGain: Double = 1.0 / inverseOetf(REFERENCE_WHITE_SIGNAL)

    /** Linear BT.2020 to linear sRGB (BT.709 primaries, same D65 white), row-major. */
    val BT2020_TO_SRGB = floatArrayOf(
        1.660491f, -0.587641f, -0.072850f,
        -0.124550f, 1.132900f, -0.008349f,
        -0.018151f, -0.100579f, 1.118730f,
    )

    private const val KR = 0.2627
    private const val KB = 0.0593
    private const val KG = 1.0 - KR - KB

    /** BT.2020 (non-constant luminance) Y′CbCr, with Cb and Cr centred on 0, to R′G′B′, row-major. */
    val YCBCR_TO_RGB = floatArrayOf(
        1f, 0f, (2.0 * (1.0 - KR)).toFloat(),
        1f, (-2.0 * KB * (1.0 - KB) / KG).toFloat(), (-2.0 * KR * (1.0 - KR) / KG).toFloat(),
        1f, (2.0 * (1.0 - KB)).toFloat(), 0f,
    )

    /** 10-bit limited range, in 0–1 code values: Y′ black at 64 and chroma's centre at 512, of 1023. */
    val YUV_OFFSET = floatArrayOf(64f / 1023f, 512f / 1023f, 512f / 1023f)

    /** 10-bit limited range: Y′ spans 876 codes and chroma 896, of 1023. */
    val YUV_SCALE = floatArrayOf(1023f / 876f, 1023f / 896f, 1023f / 896f)

    /** Limited-range Y′CbCr code values (0–1) to R′G′B′, as the shader's HLG_YUV path does it. */
    fun yuvToRgb(y: Float, cb: Float, cr: Float): FloatArray {
        val v = floatArrayOf(
            (y - YUV_OFFSET[0]) * YUV_SCALE[0],
            (cb - YUV_OFFSET[1]) * YUV_SCALE[1],
            (cr - YUV_OFFSET[2]) * YUV_SCALE[2],
        )
        return FloatArray(3) { r -> YCBCR_TO_RGB[3 * r] * v[0] + YCBCR_TO_RGB[3 * r + 1] * v[1] + YCBCR_TO_RGB[3 * r + 2] * v[2] }
    }
}
