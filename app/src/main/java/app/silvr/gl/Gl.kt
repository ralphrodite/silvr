package app.silvr.gl

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

private const val TAG = "SilvrGl"

/** A linked shader program with cached uniform locations. */
class Program(vertex: String, fragment: String, val name: String) {
    val id: Int = link(compile(GLES30.GL_VERTEX_SHADER, vertex), compile(GLES30.GL_FRAGMENT_SHADER, fragment))
    private val locations = HashMap<String, Int>()

    fun use() = GLES30.glUseProgram(id)
    fun loc(uniform: String): Int = locations.getOrPut(uniform) { GLES30.glGetUniformLocation(id, uniform) }

    fun set(uniform: String, x: Float) = GLES30.glUniform1f(loc(uniform), x)
    fun set(uniform: String, x: Float, y: Float) = GLES30.glUniform2f(loc(uniform), x, y)
    fun set(uniform: String, x: Float, y: Float, z: Float) = GLES30.glUniform3f(loc(uniform), x, y, z)
    fun set(uniform: String, x: Float, y: Float, z: Float, w: Float) = GLES30.glUniform4f(loc(uniform), x, y, z, w)
    /** A row-major 3×3 matrix (GLES 3 transposes it into GLSL's column-major mat3). */
    fun setMat3(uniform: String, m: FloatArray) = GLES30.glUniformMatrix3fv(loc(uniform), 1, true, m, 0)
    fun setInt(uniform: String, x: Int) = GLES30.glUniform1i(loc(uniform), x)
    fun setMat4(uniform: String, m: FloatArray) = GLES30.glUniformMatrix4fv(loc(uniform), 1, false, m, 0)
    fun set3(uniform: String, v: FloatArray) = GLES30.glUniform3fv(loc(uniform), 1, v, 0)
    fun set4v(uniform: String, v: FloatArray, count: Int) = GLES30.glUniform4fv(loc(uniform), count, v, 0)
    fun set1v(uniform: String, v: FloatArray, count: Int) = GLES30.glUniform1fv(loc(uniform), count, v, 0)

    fun texture(uniform: String, unit: Int, target: Int, texture: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(target, texture)
        setInt(uniform, unit)
    }

    fun texture(uniform: String, unit: Int, texture: Int) = texture(uniform, unit, GLES30.GL_TEXTURE_2D, texture)

    fun release() = GLES30.glDeleteProgram(id)

    private fun compile(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("$name: shader compile failed: $log")
        }
        return shader
    }

    private fun link(vs: Int, fs: Int): Int {
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("$name: link failed: ${GLES30.glGetProgramInfoLog(program)}")
        return program
    }
}

/** A color texture with a framebuffer attached, used as a render target. */
class RenderTarget(val width: Int, val height: Int, linear: Boolean = true, hdr: Boolean = false) {
    val texture: Int = newTexture2D(linear)
    val framebuffer: Int
    val isHdr: Boolean

    init {
        val fb = IntArray(1)
        GLES30.glGenFramebuffers(1, fb, 0)
        framebuffer = fb[0]

        val hdrOk = hdr && allocateAndAttach(GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
        if (!hdrOk) {
            check(allocateAndAttach(GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)) {
                "Framebuffer incomplete: ${GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)}"
            }
        }
        isHdr = hdrOk
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun allocateAndAttach(internalFormat: Int, format: Int, type: Int): Boolean {
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, type, null)
        if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0,
        )
        return GLES30.glGetError() == GLES30.GL_NO_ERROR &&
            GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
    }

    fun bind() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glViewport(0, 0, width, height)
    }

    fun release() {
        GLES30.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
        GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
    }
}

/** Keeps a target matching the requested size, recreating it when the size changes. */
class TargetSlot(private val linear: Boolean = true, private val hdr: Boolean = false) {
    var target: RenderTarget? = null
        private set

    fun get(width: Int, height: Int): RenderTarget {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val t = target
        if (t != null && t.width == w && t.height == h) return t
        t?.release()
        return RenderTarget(w, h, linear, hdr).also { target = it }
    }

    fun release() {
        target?.release()
        target = null
    }
}

fun newTexture2D(linear: Boolean = true): Int {
    val tex = IntArray(1)
    GLES30.glGenTextures(1, tex, 0)
    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
    val filter = if (linear) GLES30.GL_LINEAR else GLES30.GL_NEAREST
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    return tex[0]
}

fun newExternalTexture(): Int {
    val tex = IntArray(1)
    GLES30.glGenTextures(1, tex, 0)
    GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
    GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
    GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
    GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
    GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    return tex[0]
}

/** Uploads an RGB8 volume as a trilinear-filtered 3D texture. */
fun newLutTexture(volume: ByteBuffer, size: Int): Int {
    val tex = IntArray(1)
    GLES30.glGenTextures(1, tex, 0)
    GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex[0])
    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
    GLES30.glTexImage3D(
        GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8, size, size, size, 0,
        GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, volume.duplicate().apply { rewind() },
    )
    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
    for (p in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_LINEAR)
    }
    for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_TEXTURE_WRAP_R)) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_CLAMP_TO_EDGE)
    }
    return tex[0]
}

/** Replaces an existing [size]³ RGB8 3D LUT texture in place via `glTexSubImage3D`. */
fun updateLutTexture(texture: Int, volume: ByteBuffer, size: Int) {
    GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texture)
    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
    GLES30.glTexSubImage3D(
        GLES30.GL_TEXTURE_3D, 0, 0, 0, 0, size, size, size,
        GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, volume.duplicate().apply { rewind() },
    )
    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
}

fun deleteTexture(texture: Int) {
    if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
}

/** A full-screen triangle strip shared by every pass. Attribute 0 is clip-space position. */
class FullscreenQuad {
    private val vao: Int
    private val vbo: Int

    init {
        val data: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).also { it.flip() }
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0)
        vao = ids[0]
        GLES30.glGenBuffers(1, ids, 0)
        vbo = ids[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, data, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glBindVertexArray(0)
    }

    fun draw() {
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    fun release() {
        GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
        GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
    }
}

/** Loads GLSL from assets/shaders, prepending the version line, defines and common.glsl. */
class ShaderSource(private val context: Context) {
    private val cache = HashMap<String, String>()

    private fun read(name: String) = cache.getOrPut(name) {
        context.assets.open("shaders/$name").bufferedReader().use { it.readText() }
    }

    fun program(fragment: String, vararg defines: String): Program {
        val header = buildString {
            append("#version 300 es\n")
            // Extensions must precede every statement, so they go right after the version line.
            if ("CAMERA" in defines) append("#extension GL_OES_EGL_image_external_essl3 : require\n")
            if ("HLG_YUV" in defines) append("#extension GL_EXT_YUV_target : require\n")
            defines.forEach { append("#define ").append(it).append('\n') }
        }
        val vertex = header + read("fullscreen.vert")
        val frag = header + "precision highp float;\nprecision highp int;\nprecision highp sampler3D;\n" +
            read("common.glsl") + "\n" + read(fragment)
        return Program(vertex, frag, fragment + defines.joinToString("") { " $it" })
    }
}

fun checkGl(op: String) {
    val error = GLES30.glGetError()
    if (error != GLES30.GL_NO_ERROR) Log.w(TAG, "$op: GL error 0x${Integer.toHexString(error)}")
}
